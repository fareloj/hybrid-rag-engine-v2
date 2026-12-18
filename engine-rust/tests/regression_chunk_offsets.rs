use engine_rust::chunker::chunk_text;

#[test]
fn chunk_offsets_are_relative_to_original_text() {
    let text = "   \n\t Olá, coração!  ";
    let chunks = chunk_text("doc", text, 100, 20);
    assert_eq!(chunks.len(), 1);
    let chunk = &chunks[0];

    let original_chars: Vec<char> = text.chars().collect();
    assert!(
        chunk.char_end <= original_chars.len(),
        "char_end {} is outside original text length {}",
        chunk.char_end,
        original_chars.len()
    );
    let sliced: String = original_chars[chunk.char_start..chunk.char_end]
        .iter()
        .collect();
    assert_eq!(
        sliced, chunk.text,
        "char_start/char_end ({}..{}) must index the original input text",
        chunk.char_start, chunk.char_end
    );
}
