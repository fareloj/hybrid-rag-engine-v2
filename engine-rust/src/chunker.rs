use crate::models::ChunkDto;

pub const DEFAULT_CHUNK_SIZE: usize = 800;
pub const DEFAULT_CHUNK_OVERLAP: usize = 120;

struct CharOffsetsRing {
    buf: Vec<usize>,
    head: usize,
    len: usize,
}

impl CharOffsetsRing {
    fn with_capacity(cap: usize) -> Self {
        Self {
            buf: vec![0; cap],
            head: 0,
            len: 0,
        }
    }

    #[inline]
    fn len(&self) -> usize {
        self.len
    }

    #[inline]
    fn get(&self, idx: usize) -> usize {
        let mut i = self.head + idx;
        if i >= self.buf.len() {
            i -= self.buf.len();
        }
        self.buf[i]
    }

    #[inline]
    fn push_back(&mut self, value: usize) {
        let mut tail = self.head + self.len;
        if tail >= self.buf.len() {
            tail -= self.buf.len();
        }
        self.buf[tail] = value;
        self.len += 1;
    }

    #[inline]
    fn pop_front_n(&mut self, n: usize) {
        let mut head = self.head + n;
        if head >= self.buf.len() {
            head -= self.buf.len();
        }
        self.head = head;
        self.len -= n;
    }

    /// Number of stored (sorted, strictly increasing) offsets below `target`.
    #[inline]
    fn count_less_than(&self, target: usize) -> usize {
        let mut lo = 0usize;
        let mut hi = self.len;
        while lo < hi {
            let mid = (lo + hi) / 2;
            if self.get(mid) < target {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo
    }

    /// Extends the ring with consecutive char byte offsets until it holds
    /// `size + 1` offsets or the end of `bytes` is reached.
    #[inline]
    fn extend_to_size_plus_one(
        &mut self,
        bytes: &[u8],
        total_bytes: usize,
        size: usize,
        reached_end: &mut bool,
    ) {
        let cap = self.buf.len();
        let mut len = self.len;
        if len > size || *reached_end {
            return;
        }
        let mut tail = self.head + len;
        if tail >= cap {
            tail -= cap;
        }
        let mut last_idx = self.head + len - 1;
        if last_idx >= cap {
            last_idx -= cap;
        }
        let mut cur = self.buf[last_idx];
        let buf = self.buf.as_mut_ptr();
        let bytes_ptr = bytes.as_ptr();
        // SAFETY: `cur` is always a char start offset below `total_bytes`, and
        // `tail` is always a valid index below `cap`.
        while len <= size {
            let b = unsafe { *bytes_ptr.add(cur) };
            let w = if b < 0x80 {
                1
            } else if b < 0xE0 {
                2
            } else if b < 0xF0 {
                3
            } else {
                4
            };
            let next = cur + w;
            if next >= total_bytes {
                *reached_end = true;
                break;
            }
            unsafe {
                *buf.add(tail) = next;
            }
            tail += 1;
            if tail == cap {
                tail = 0;
            }
            len += 1;
            cur = next;
        }
        self.len = len;
    }
}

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
    let min_break_chars = (size / 3).max(overlap);
    let bytes = trimmed.as_bytes();
    let total_bytes = trimmed.len();
    if total_bytes <= size {
        // The whole document fits in a single window regardless of UTF-8 length
        // (char count <= byte count <= size): avoid allocating an O(chunk_size)
        // ring for very large `chunk_size`, matching the baseline single chunk.
        let total_chars = if trimmed.is_ascii() {
            total_bytes
        } else {
            trimmed.chars().count()
        };
        return vec![ChunkDto {
            chunk_id: format!("{doc_id}#chunk-0"),
            index: 0,
            text: trimmed.to_string(),
            char_start: leading_trimmed_chars,
            char_end: leading_trimmed_chars + total_chars,
        }];
    }
    if trimmed.is_ascii() {
        return chunk_text_ascii(
            doc_id,
            trimmed,
            leading_trimmed_chars,
            size,
            overlap,
            min_break_chars,
        );
    }

    let mut chunks = Vec::new();
    let ring_capacity = size.saturating_add(1).min(total_bytes);
    let mut ring = CharOffsetsRing::with_capacity(ring_capacity);
    ring.push_back(0);
    let mut reached_end = false;
    let mut start_char = 0usize;
    let mut index = 0usize;

    loop {
        // Keep byte offsets for the chars in [start, start + size] (one extra
        // char provides the exclusive window end byte offset).
        ring.extend_to_size_plus_one(bytes, total_bytes, size, &mut reached_end);

        let start_byte = ring.get(0);
        let full_window = ring.len() > size;
        let (end_rel_byte, end_char_rel) = if full_window {
            let window_end_byte = ring.get(size);
            let window = &trimmed[start_byte..window_end_byte];
            let min_rel_byte = ring.get(min_break_chars) - start_byte;
            match find_preferred_break(window, min_rel_byte) {
                Some(break_rel) => {
                    let rel_chars = ring.count_less_than(start_byte + break_rel);
                    (break_rel, rel_chars)
                }
                None => (window_end_byte - start_byte, size),
            }
        } else {
            (total_bytes - start_byte, ring.len())
        };

        let raw_slice = &trimmed[start_byte..start_byte + end_rel_byte];
        let clean = raw_slice.trim();
        if !clean.is_empty() {
            let lead = raw_slice.trim_start();
            let leading_ws = raw_slice[..raw_slice.len() - lead.len()]
                .chars()
                .count();
            let trailing_ws = lead[clean.len()..].chars().count();
            let char_start = leading_trimmed_chars + start_char + leading_ws;
            let char_end = leading_trimmed_chars + start_char + end_char_rel - trailing_ws;

            chunks.push(ChunkDto {
                chunk_id: format!("{doc_id}#chunk-{index}"),
                index,
                text: clean.to_string(),
                char_start,
                char_end,
            });
            index += 1;
        }

        if !full_window {
            break;
        }

        let advance = if end_char_rel <= overlap || overlap == 0 {
            end_char_rel
        } else {
            end_char_rel - overlap
        };
        start_char += advance;
        ring.pop_front_n(advance);
    }

    chunks
}

/// Byte-offset fast path for ASCII-only trimmed input, where byte offsets and
/// char offsets are identical and no UTF-8 decoding or offset mapping is needed.
fn chunk_text_ascii(
    doc_id: &str,
    trimmed: &str,
    leading_trimmed_chars: usize,
    size: usize,
    overlap: usize,
    min_break_chars: usize,
) -> Vec<ChunkDto> {
    let total = trimmed.len();
    let mut chunks = Vec::new();
    let mut start = 0usize;
    let mut index = 0usize;

    while start < total {
        let hard_end = (start + size).min(total);
        let mut end = hard_end;
        if hard_end < total {
            let window = &trimmed[start..hard_end];
            if let Some(best_rel) = find_preferred_break(window, min_break_chars) {
                end = start + best_rel;
            }
        }

        let raw_slice = &trimmed[start..end];
        let clean = raw_slice.trim();
        if !clean.is_empty() {
            let lead = raw_slice.trim_start();
            let leading_ws = raw_slice.len() - lead.len();
            let trailing_ws = lead.len() - clean.len();
            chunks.push(ChunkDto {
                chunk_id: format!("{doc_id}#chunk-{index}"),
                index,
                text: clean.to_string(),
                char_start: leading_trimmed_chars + start + leading_ws,
                char_end: leading_trimmed_chars + end - trailing_ws,
            });
            index += 1;
        }

        if end >= total {
            break;
        }
        let next_start = end.saturating_sub(overlap);
        start = if next_start <= start { end } else { next_start };
    }

    chunks
}

/// Finds the byte offset (relative to `window`) right after the preferred break
/// delimiter ending strictly after `min_byte` (the byte offset of the char at the
/// minimum accepted break position). The prefix before `min_byte` cannot hold a
/// qualifying occurrence except a two-char delimiter starting at `min_byte - 1`.
fn find_preferred_break(window: &str, min_byte: usize) -> Option<usize> {
    let prefix = &window[..min_byte];
    let tail = &window[min_byte..];
    if let Some(pos) = tail.rfind("\n\n") {
        return Some(min_byte + pos + 2);
    }
    if prefix.ends_with('\n') && tail.starts_with('\n') {
        return Some(min_byte + 1);
    }
    if let Some(pos) = tail.rfind('\n') {
        return Some(min_byte + pos + 1);
    }
    for delim in [". ", "! ", "? "] {
        if let Some(pos) = tail.rfind(delim) {
            return Some(min_byte + pos + delim.len());
        }
        let first = delim.as_bytes()[0] as char;
        if prefix.ends_with(first) && tail.starts_with(' ') {
            return Some(min_byte + 1);
        }
    }
    if let Some(pos) = tail.rfind(' ') {
        return Some(min_byte + pos + 1);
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
