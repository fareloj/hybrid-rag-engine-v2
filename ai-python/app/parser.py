from __future__ import annotations

import io
from dataclasses import dataclass
from pathlib import Path

from pypdf import PdfReader

SUPPORTED_EXTENSIONS = {".pdf", ".md", ".txt"}
IMAGE_MIME_TYPES = {
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".webp": "image/webp",
}


def get_image_mime_type(filename: str) -> str | None:
    ext = Path(filename or "").suffix.lower()
    return IMAGE_MIME_TYPES.get(ext)


def sanitize_filename(filename: str | None, default: str = "unnamed") -> str:
    raw = (filename or "").replace("\\", "/")
    name = raw.rsplit("/", 1)[-1]
    return name or default


class UnsupportedFileTypeError(Exception):
    pass


class ParseError(Exception):
    pass


@dataclass(frozen=True)
class ParsedDocument:
    filename: str
    text: str
    char_count: int
    page_count: int | None


def parse_document(filename: str, content: bytes) -> ParsedDocument:
    clean_name = sanitize_filename(filename)
    ext = Path(clean_name).suffix.lower()

    if ext not in SUPPORTED_EXTENSIONS:
        supported = ", ".join(sorted(SUPPORTED_EXTENSIONS))
        raise UnsupportedFileTypeError(
            f"Unsupported file type '{ext or '(none)'}'. Supported extensions: {supported}"
        )

    if not content:
        raise ParseError("Document is empty.")

    if ext == ".pdf":
        text, page_count = _parse_pdf(content)
    else:
        text = _parse_text(content)
        page_count = None

    normalized = _normalize_text(text)
    if not normalized:
        if ext == ".pdf":
            raise ParseError(
                "No extractable text found in PDF; scanned image-only PDFs are not supported in v1."
            )
        raise ParseError("Document text is empty after trimming whitespace.")

    return ParsedDocument(
        filename=clean_name,
        text=normalized,
        char_count=len(normalized),
        page_count=page_count,
    )


def _parse_text(content: bytes) -> str:
    try:
        return content.decode("utf-8")
    except UnicodeDecodeError:
        return content.decode("latin-1")


def _parse_pdf(content: bytes) -> tuple[str, int]:
    try:
        reader = PdfReader(io.BytesIO(content))
        pages: list[str] = []
        for page in reader.pages:
            extracted = page.extract_text() or ""
            if extracted.strip():
                pages.append(extracted.strip())
        return "\n\n".join(pages), len(reader.pages)
    except Exception as exc:
        raise ParseError(f"Failed to parse PDF: {exc}") from exc


def _normalize_text(text: str) -> str:
    return text.replace("\r\n", "\n").replace("\r", "\n").strip()
