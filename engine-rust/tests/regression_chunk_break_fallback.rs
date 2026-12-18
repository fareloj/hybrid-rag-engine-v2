use engine_rust::chunker::chunk_text;

#[test]
fn preferred_break_falls_back_to_later_boundary_when_early_newline_is_rejected() {
    // Early newline at char 3 (below the size/3 threshold), then an x-run,
    // a clear sentence boundary " done. ", and a final y-run.
    let mut text = String::from("abc\ndefgh ");
    while text.chars().count() < 80 {
        text.push('x');
    }
    text.push_str(" done. ");
    while text.chars().count() < 140 {
        text.push('y');
    }

    let chunks = chunk_text("doc", &text, 100, 20);
    assert!(chunks.len() >= 2);
    let first = &chunks[0];
    assert!(
        first.text.ends_with("done."),
        "expected a natural sentence break at ' done. ', but chunk was hard-cut in the middle of the y-run: tail={:?}",
        {
            let chars: Vec<char> = first.text.chars().collect();
            chars[chars.len().saturating_sub(24)..].iter().collect::<String>()
        }
    );
}
