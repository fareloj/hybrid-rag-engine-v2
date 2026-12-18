use engine_rust::chunker::chunk_text;
use engine_rust::models::ChunkDto;

// Reference implementation mirroring the original chunker semantics exactly.
fn reference_chunk_text(
    doc_id: &str,
    text: &str,
    chunk_size: usize,
    chunk_overlap: usize,
) -> Vec<ChunkDto> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    let leading_trimmed_chars = text.chars().take_while(|c| c.is_whitespace()).count();

    let size = chunk_size.max(50);
    let overlap = chunk_overlap.min(size / 2);

    let char_offsets: Vec<usize> = trimmed.char_indices().map(|(b, _)| b).collect();
    let total_chars = char_offsets.len();

    let slice_chars = |start_c: usize, end_c: usize| -> &str {
        let start_b = char_offsets[start_c];
        let end_b = if end_c >= total_chars {
            trimmed.len()
        } else {
            char_offsets[end_c]
        };
        &trimmed[start_b..end_b]
    };

    let mut chunks = Vec::new();
    let mut start = 0usize;
    let mut index = 0usize;

    while start < total_chars {
        let hard_end = (start + size).min(total_chars);
        let mut end = hard_end;

        if hard_end < total_chars {
            let window = slice_chars(start, hard_end);
            if let Some(best_char_rel) = reference_find_preferred_break(window, (size / 3).max(overlap)) {
                end = start + best_char_rel;
            }
        }

        let raw_slice = slice_chars(start, end);
        let clean = raw_slice.trim();
        if !clean.is_empty() {
            let leading_ws = raw_slice.chars().take_while(|c| c.is_whitespace()).count();
            let trailing_ws = raw_slice
                .chars()
                .rev()
                .take_while(|c| c.is_whitespace())
                .count();
            let char_start = leading_trimmed_chars + start + leading_ws;
            let char_end = leading_trimmed_chars + end.saturating_sub(trailing_ws);

            chunks.push(ChunkDto {
                chunk_id: format!("{doc_id}#chunk-{index}"),
                index,
                text: clean.to_string(),
                char_start,
                char_end,
            });
            index += 1;
        }

        if end >= total_chars {
            break;
        }

        let next_start = end.saturating_sub(overlap);
        start = if next_start <= start { end } else { next_start };
    }

    chunks
}

fn reference_find_preferred_break(window: &str, min_chars: usize) -> Option<usize> {
    if let Some(byte_pos) = window.rfind("\n\n") {
        let count = window[..byte_pos + 2].chars().count();
        if count > min_chars {
            return Some(count);
        }
    }
    if let Some(byte_pos) = window.rfind('\n') {
        let count = window[..byte_pos + 1].chars().count();
        if count > min_chars {
            return Some(count);
        }
    }
    for delim in [". ", "! ", "? "] {
        if let Some(byte_pos) = window.rfind(delim) {
            let count = window[..byte_pos + delim.len()].chars().count();
            if count > min_chars {
                return Some(count);
            }
        }
    }
    if let Some(byte_pos) = window.rfind(' ') {
        let count = window[..byte_pos + 1].chars().count();
        if count > min_chars {
            return Some(count);
        }
    }
    None
}

fn gen_text(seed: u64, len_chars: usize) -> String {
    let alphabet: Vec<char> = "abcXYZ012 ,.!?\n\tçãéíóú中😀\u{0301}—".chars().collect();
    let mut state = seed | 1;
    let mut s = String::new();
    for _ in 0..len_chars {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        let ch = alphabet[(state as usize) % alphabet.len()];
        s.push(ch);
        if state % 97 == 0 {
            s.push_str("\n\n");
        }
    }
    s
}

#[test]
fn optimized_chunker_matches_reference_semantics_across_configs() {
    let mut cases = vec![
        String::new(),
        "   \n\t  ".to_string(),
        "a".to_string(),
        "  leading and trailing  ".to_string(),
        "word ".repeat(500),
        "Atenção! Informação sobre coração, ação, programação e busca híbrida em Rust. ".repeat(30),
        format!("{}\n{}", "a".repeat(40), "b".repeat(400)),
        "line one\n\nline two\nline three ".repeat(80),
        "😀é中".repeat(300),
        "no spaces at all ".repeat(1).replace(' ', ""),
    ];
    for seed in 1..=12u64 {
        cases.push(gen_text(seed, 3500));
    }

    let sizes = [0usize, 10, 49, 50, 51, 80, 100, 177, 800];
    let overlaps = [0usize, 1, 17, 50, 9999];

    for (ci, text) in cases.iter().enumerate() {
        for &size in &sizes {
            for &overlap in &overlaps {
                let doc_id = format!("doc-{ci}");
                let expected = reference_chunk_text(&doc_id, text, size, overlap);
                let actual = chunk_text(&doc_id, text, size, overlap);
                assert_eq!(
                    actual, expected,
                    "mismatch for case {ci}, size {size}, overlap {overlap}, len {}",
                    text.len()
                );
            }
        }
    }
}

#[test]
fn optimized_chunker_preserves_exact_offsets_on_large_unicode_document() {
    let text = format!(
        "  {}  ",
        "Informação sobre coração e ação em Rust. ".repeat(2500)
    );
    let chunks = chunk_text("big", &text, 800, 120);
    assert!(chunks.len() > 100);
    let chars: Vec<char> = text.chars().collect();
    for c in &chunks {
        assert!(c.char_start < c.char_end);
        assert!(c.char_end <= chars.len());
        let slice: String = chars[c.char_start..c.char_end].iter().collect();
        assert_eq!(slice, c.text);
    }
}

#[test]
fn optimized_chunker_handles_long_whitespace_runs_and_breaks() {
    let text = format!("start {} middle. {}", " ".repeat(900), "x".repeat(950));
    let chunks = chunk_text("ws", &text, 100, 20);
    let reference = reference_chunk_text("ws", &text, 100, 20);
    assert_eq!(chunks, reference);
    assert!(chunks.iter().all(|c| !c.text.is_empty()));
}

#[test]
fn extreme_and_large_chunk_sizes_match_reference_without_panicking() {
    let texts: [(&str, String); 4] = [
        ("uni-small", "Atenção, coração! 😀 ação\n\nfim".to_string()),
        ("ascii-small", "Hello world! This is a test.\n\nEnd".to_string()),
        (
            "uni-medium",
            "Informação sobre coração e ação em Rust. ".repeat(200),
        ),
        ("ascii-medium", "alpha beta gamma delta. ".repeat(400)),
    ];
    let sizes = [
        50usize,
        1_000,
        1_000_000,
        1usize << 62,
        isize::MAX as usize,
        usize::MAX,
    ];
    let overlaps = [0usize, 120, 9999, usize::MAX];

    for (name, text) in &texts {
        for &size in &sizes {
            for &overlap in &overlaps {
                let expected = reference_chunk_text(name, text, size, overlap);
                let actual = chunk_text(name, text, size, overlap);
                assert_eq!(
                    actual, expected,
                    "limit mismatch for {name} size={size} overlap={overlap}"
                );
            }
        }
    }

    // Extreme `chunk_size` on tiny Unicode and ASCII inputs must yield exactly
    // one chunk, like the baseline, without oversized allocation or panic.
    for text in ["é", "Atenção coração! ação", "ascii text"] {
        for size in [
            1_000_000usize,
            1usize << 62,
            isize::MAX as usize,
            usize::MAX,
        ] {
            let chunks = chunk_text("doc", text, size, usize::MAX);
            assert_eq!(chunks.len(), 1, "text={text:?} size={size}");
            assert_eq!(chunks[0].text, text.trim());
            assert_eq!(chunks[0].index, 0);
            assert_eq!(chunks[0].chunk_id, "doc#chunk-0");
            assert_eq!(chunks[0].char_start, 0);
            assert_eq!(chunks[0].char_end, text.trim().chars().count());
        }
    }
}
