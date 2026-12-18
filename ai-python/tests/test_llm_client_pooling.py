import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from app.config import Settings
from app.llm_client import ChunkInput, LlmClient

EMBED_BODY = json.dumps({
    "model": "gemini-embedding-2",
    "data": [{"index": 0, "embedding": [0.5, 0.25]}],
}).encode("utf-8")
CHAT_BODY = json.dumps({
    "model": "deepseek-v4.1-flash",
    "choices": [{"message": {"content": "Resposta [1]."}}],
}).encode("utf-8")


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        self.rfile.read(length)
        body = EMBED_BODY if self.path.endswith("/embeddings") else CHAT_BODY
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class _CountingServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.connection_count = 0

    def get_request(self):
        request, client_address = super().get_request()
        self.connection_count += 1
        return request, client_address


async def test_llm_client_reuses_pooled_http_connection_across_calls():
    server = _CountingServer(("127.0.0.1", 0), _Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    base_url = f"http://127.0.0.1:{port}"
    client = LlmClient(Settings(
        llm_api_key="sk-test-dummy",
        embedding_api_key="sk-test-dummy",
        chat_url=f"{base_url}/v1/chat/completions",
        embedding_url=f"{base_url}/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    ))
    try:
        for _ in range(4):
            result = await client.embed(["consulta"])
            assert result.vectors == [[0.5, 0.25]]
            assert result.dim == 2
        generated = await client.generate(
            "Pergunta?",
            [ChunkInput(citation_id=1, filename="doc.md", text="Contexto.")],
        )
        assert generated.answer == "Resposta [1]."
        assert server.connection_count == 1
    finally:
        await client.aclose()
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


async def test_llm_client_aclose_is_idempotent_and_reopens_on_next_call():
    server = _CountingServer(("127.0.0.1", 0), _Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    base_url = f"http://127.0.0.1:{port}"
    client = LlmClient(Settings(
        llm_api_key="sk-test-dummy",
        embedding_api_key="sk-test-dummy",
        chat_url=f"{base_url}/v1/chat/completions",
        embedding_url=f"{base_url}/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    ))
    try:
        assert (await client.embed(["a"])).vectors == [[0.5, 0.25]]
        await client.aclose()
        await client.aclose()
        assert (await client.embed(["b"])).vectors == [[0.5, 0.25]]
        assert server.connection_count == 2
    finally:
        await client.aclose()
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)
