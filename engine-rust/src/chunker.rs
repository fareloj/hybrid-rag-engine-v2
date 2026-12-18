use crate::models::ChunkDto;

pub const DEFAULT_CHUNK_SIZE: usize = 800;
pub const DEFAULT_CHUNK_OVERLAP: usize = 120;

/// Unicode-safe sliding-window chunker that respects paragraph, sentence, and word boundaries.
pub fn chunk_text(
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
            if let Some(best_char_rel) = find_preferred_break(window, (size / 3).max(overlap)) {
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

fn find_preferred_break(window: &str, min_chars: usize) -> Option<usize> {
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handles_portuguese_unicode_without_panicking() {
        let text = "Atenção! Informação sobre coração, ação, programação e busca híbrida em Rust. "
            .repeat(12);
        let chunks = chunk_text("doc-pt", &text, 120, 30);
        assert!(chunks.len() >= 3);
        for (i, c) in chunks.iter().enumerate() {
            assert_eq!(c.index, i);
            assert_eq!(c.chunk_id, format!("doc-pt#chunk-{i}"));
            assert!(!c.text.is_empty());
            assert!(c.char_end > c.char_start);
        }
    }

    #[test]
    fn returns_empty_for_whitespace_input() {
        assert!(chunk_text("d1", "   \n\t  ", 200, 40).is_empty());
    }

    #[test]
    fn clamps_excessive_overlap_and_always_terminates() {
        let text = "alpha beta gamma delta epsilon ".repeat(20);
        let chunks = chunk_text("d2", &text, 80, 9999);
        assert!(!chunks.is_empty());
        assert!(chunks.len() < 100);
    }
}
