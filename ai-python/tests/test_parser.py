import pytest

from app.parser import ParseError, UnsupportedFileTypeError, parse_document


def _build_minimal_pdf(text: str) -> bytes:
    """Build a valid single-page PDF containing the given ASCII text."""
    escaped = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    stream = f"BT /F1 12 Tf 72 720 Td ({escaped}) Tj ET".encode("latin-1")
    objects = [
        b"1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n",
        b"2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n",
        b"3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>\nendobj\n",
        b"4 0 obj\n<< /Length " + str(len(stream)).encode("ascii") + b" >>\nstream\n" + stream + b"\nendstream\nendobj\n",
        b"5 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n",
    ]
    out = bytearray(b"%PDF-1.4\n")
    offsets = [0]
    for obj in objects:
        offsets.append(len(out))
        out.extend(obj)
    xref_start = len(out)
    out.extend(f"xref\n0 {len(offsets)}\n0000000000 65535 f \n".encode("ascii"))
    for off in offsets[1:]:
        out.extend(f"{off:010d} 00000 n \n".encode("ascii"))
    out.extend(
        f"trailer\n<< /Size {len(offsets)} /Root 1 0 R >>\nstartxref\n{xref_start}\n%%EOF\n".encode("ascii")
    )
    return bytes(out)


def test_parse_markdown_preserves_utf8():
    raw = "# Hybrid Architecture\n\nJava, Python, and Rust working together with UTF-8 accents: café, naïve, résumé.".encode("utf-8")
    parsed = parse_document("architecture.md", raw)
    assert parsed.filename == "architecture.md"
    assert "résumé" in parsed.text
    assert parsed.char_count == len(parsed.text)
    assert parsed.page_count is None


def test_parse_txt_rejects_empty_whitespace():
    with pytest.raises(ParseError, match="empty"):
        parse_document("empty.txt", b"   \n\t  ")


def test_parse_pdf_extracts_text_and_page_count():
    pdf_bytes = _build_minimal_pdf("Hybrid RAG with Java Python and Rust")
    parsed = parse_document("notes.pdf", pdf_bytes)
    assert "Hybrid RAG with Java Python and Rust" in parsed.text
    assert parsed.page_count == 1
    assert parsed.char_count > 0


def test_parse_rejects_unsupported_extension():
    with pytest.raises(UnsupportedFileTypeError):
        parse_document("sheet.xlsx", b"binary")


def test_parse_rejects_corrupted_pdf():
    with pytest.raises(ParseError):
        parse_document("broken.pdf", b"not a valid pdf")
