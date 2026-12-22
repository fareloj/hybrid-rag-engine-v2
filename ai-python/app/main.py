from __future__ import annotations

from contextlib import asynccontextmanager
import json
from typing import Any

from fastapi import FastAPI, File, HTTPException, Response, UploadFile
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from app.config import Settings, load_settings
from app.demo_mode import DEMO_EMBEDDING_MODEL, DEMO_TEXT_MODEL
from app.logging_config import RequestContextMiddleware, configure_logging
from app.metrics import MetricsMiddleware, observe_stream_request, render_metrics
from app.llm_client import (
    ChunkInput,
    DemoModeUnsupportedError,
    LlmClient,
    MissingApiKeyError,
    UpstreamApiError,
)
from app.parser import (
    ParseError,
    UnsupportedFileTypeError,
    get_image_mime_type,
    parse_document,
    sanitize_filename,
)


class EmbedRequest(BaseModel):
    texts: list[str] = Field(..., min_length=1)


class EmbedResponse(BaseModel):
    vectors: list[list[float]]
    model: str
    dim: int
    usage: dict[str, int] | None = None


class GenerateChunkDto(BaseModel):
    citation_id: int
    filename: str
    text: str


class GenerateRequest(BaseModel):
    question: str = Field(..., min_length=1)
    chunks: list[GenerateChunkDto] = Field(..., min_length=1)


class GenerateResponse(BaseModel):
    answer: str
    model: str
    usage: dict[str, Any] | None = None


MAX_UPLOAD_BYTES = 20 * 1024 * 1024


def create_app(settings: Settings | None = None) -> FastAPI:
    configure_logging()
    cfg = settings or load_settings()
    client = LlmClient(cfg)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        yield
        await client.aclose()

    app = FastAPI(title="Hybrid RAG Engine v2 — Python AI Service", version="0.3.0", lifespan=lifespan)
    app.add_middleware(MetricsMiddleware)
    app.add_middleware(RequestContextMiddleware)

    @app.get("/metrics")
    async def metrics_endpoint() -> Response:
        body, content_type = render_metrics()
        return Response(content=body, media_type=content_type)

    @app.get("/health")
    async def health() -> dict[str, Any]:
        embedding_mode = cfg.embedding_mode
        generation_mode = cfg.generation_mode
        effective_embedding_model = (
            DEMO_EMBEDDING_MODEL
            if embedding_mode == "demo"
            else cfg.ollama_embedding_model
            if embedding_mode == "ollama"
            else cfg.embedding_model
        )
        effective_text_model = DEMO_TEXT_MODEL if generation_mode == "demo" else cfg.text_model
        return {
            "status": "ok",
            "api_key_configured": cfg.api_key_configured,
            "llm_api_key_configured": cfg.llm_api_key_configured,
            "embedding_api_key_configured": cfg.embedding_api_key_configured,
            "mode": cfg.effective_mode,
            "embedding_model": cfg.embedding_model,
            "text_model": cfg.text_model,
            "effective_embedding_model": effective_embedding_model,
            "effective_text_model": effective_text_model,
            "embedding_url": cfg.embedding_url,
            "chat_url": cfg.chat_url,
            "embedding_mode": embedding_mode,
            "generation_mode": generation_mode,
        }

    @app.post("/parse")
    async def parse_endpoint(file: UploadFile = File(...)) -> dict[str, Any]:
        raw = await file.read(MAX_UPLOAD_BYTES + 1)
        if len(raw) > MAX_UPLOAD_BYTES:
            raise HTTPException(
                status_code=413,
                detail=f"File exceeds maximum allowed size of {MAX_UPLOAD_BYTES} bytes.",
            )
        filename = file.filename or "unnamed"
        image_mime = get_image_mime_type(filename)

        if image_mime is not None:
            clean_name = sanitize_filename(filename)
            if not raw:
                raise HTTPException(status_code=422, detail="Image file is empty.")
            try:
                description = await client.describe_image(clean_name, raw, image_mime)
            except DemoModeUnsupportedError as exc:
                raise HTTPException(status_code=501, detail=exc.message) from exc
            except MissingApiKeyError as exc:
                raise HTTPException(status_code=503, detail=str(exc)) from exc
            except UpstreamApiError as exc:
                raise HTTPException(status_code=exc.status_code, detail=exc.message) from exc

            return {
                "filename": clean_name,
                "text": description,
                "char_count": len(description),
                "page_count": None,
            }

        try:
            parsed = parse_document(filename, raw)
        except UnsupportedFileTypeError as exc:
            raise HTTPException(status_code=415, detail=str(exc)) from exc
        except ParseError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc

        return {
            "filename": parsed.filename,
            "text": parsed.text,
            "char_count": parsed.char_count,
            "page_count": parsed.page_count,
        }

    @app.post("/embed", response_model=EmbedResponse)
    async def embed_endpoint(req: EmbedRequest) -> EmbedResponse:
        try:
            res = await client.embed(req.texts)
        except MissingApiKeyError as exc:
            raise HTTPException(status_code=503, detail=str(exc)) from exc
        except UpstreamApiError as exc:
            raise HTTPException(status_code=exc.status_code, detail=exc.message) from exc
        return EmbedResponse(vectors=res.vectors, model=res.model, dim=res.dim, usage=res.usage)

    @app.post("/generate", response_model=GenerateResponse)
    async def generate_endpoint(req: GenerateRequest) -> GenerateResponse:
        chunks = [
            ChunkInput(citation_id=c.citation_id, filename=c.filename, text=c.text)
            for c in req.chunks
        ]
        try:
            res = await client.generate(req.question, chunks)
        except MissingApiKeyError as exc:
            raise HTTPException(status_code=503, detail=str(exc)) from exc
        except UpstreamApiError as exc:
            raise HTTPException(status_code=exc.status_code, detail=exc.message) from exc
        return GenerateResponse(answer=res.answer, model=res.model, usage=res.usage)

    @app.post("/generate/stream")
    async def generate_stream_endpoint(req: GenerateRequest) -> StreamingResponse:
        chunks = [
            ChunkInput(citation_id=c.citation_id, filename=c.filename, text=c.text)
            for c in req.chunks
        ]
        try:
            client.check_generate_ready()
        except MissingApiKeyError as exc:
            raise HTTPException(status_code=503, detail=str(exc)) from exc

        observe_stream_request()

        async def event_stream():
            async for event in client.generate_stream(req.question, chunks):
                if event.kind == "delta":
                    payload: dict[str, Any] = {"type": "delta", "text": event.text}
                elif event.kind == "done":
                    payload = {"type": "done", "model": event.model, "usage": event.usage}
                else:
                    payload = {
                        "type": "error",
                        "status": event.status,
                        "message": event.message,
                    }
                yield (
                    "data: "
                    + json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
                    + "\n\n"
                )

        return StreamingResponse(
            event_stream(),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    return app


app = create_app()
