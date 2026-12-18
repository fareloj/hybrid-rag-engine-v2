use engine_rust::chunker::chunk_text;

#[test]
fn requested_overlap_is_preserved_when_break_falls_inside_overlap_window() {
    let text = format!("{}\n{}", "a".repeat(40), "b".repeat(200));
    let chunks = chunk_text("doc", &text, 100, 50);
    assert!(chunks.len() >= 2);
    let first = &chunks[0];
    let second = &chunks[1];

    assert!(
        second.char_start < first.char_end,
        "consecutive chunks must overlap when chunk_overlap=50 is requested (first {}..{}, second {}..{})",
        first.char_start,
        first.char_end,
        second.char_start,
        second.char_end
    );

    let overlap = first.char_end - second.char_start;
    let first_chars: Vec<char> = first.text.chars().collect();
    let second_chars: Vec<char> = second.text.chars().collect();
    assert!(
        overlap <= first_chars.len() && overlap <= second_chars.len(),
        "computed overlap {} exceeds chunk lengths",
        overlap
    );
    assert_eq!(
        &first_chars[first_chars.len() - overlap..],
        &second_chars[..overlap],
        "the overlaid characters must match at the chunk boundary"
    );
}
