use engine_rust::index::{tokenize, HybridIndex};
use engine_rust::models::{IndexChunkInput, IndexRequest, SearchMode, SearchRequest};
use unicode_normalization::UnicodeNormalization;

fn reference_tokenize(text: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    for ch in text.nfc() {
        if ch.is_alphanumeric() {
            for lc in ch.to_lowercase() {
                current.push(lc);
            }
        } else if !current.is_empty() {
            tokens.push(std::mem::take(&mut current));
        }
    }
    if !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

fn chunk(id: &str, idx: usize, text: &str, vector: Vec<f32>) -> IndexChunkInput {
    IndexChunkInput {
        chunk_id: id.into(),
        index: idx,
        text: text.into(),
        vector,
    }
}

#[test]
fn ascii_tokenizer_matches_reference_for_all_ascii_classes() {
    let cases = [
        "",
        "   \t\n\r\x0b\x0c  ",
        "Hello, WORLD! 123 rust-lang_engine v1.40",
        "ALLUPPER lower Mixed123 000",
        "a1b2c3d4 e5f6",
        "Cafe\u{20}123, abc-def_ghi",
    ];
    for text in cases {
        assert_eq!(tokenize(text), reference_tokenize(text), "text={:?}", text);
    }
    let mut big = String::new();
    for i in 0..200 {
        big.push_str(&format!(
            "Word{} UPPER_{} lower, digits123! ",
            i % 17,
            i % 29
        ));
    }
    assert_eq!(tokenize(&big), reference_tokenize(&big));
}

#[test]
fn unicode_tokenizer_still_matches_reference_across_nfc_and_nfd() {
    let cases = [
        "Café! Naïve résumé about façade, coöperation and hybrid search in Rust.",
        "cafe\u{301} nai\u{308}ve re\u{301}sume\u{301} CAFÉ Café",
        "日本語テキスト 123 𐐀𐐨 😀 emoji-boundary",
        "Straße STRASSE ﬁ ligature ǅungla",
        "Rust\u{0301}combining\u{0308}marks\tand\nnewlines",
    ];
    for text in cases {
        assert_eq!(tokenize(text), reference_tokenize(text), "text={:?}", text);
    }
}

#[test]
fn fused_term_freqs_preserve_token_len_and_counts_in_bm25() {
    let mut idx = HybridIndex::new(None).unwrap();
    idx.upsert_document(IndexRequest {
        doc_id: "d1".into(),
        filename: "a.md".into(),
        dim: 2,
        chunks: vec![
            chunk("c1", 0, "Rust RUST rust, rust!", vec![1.0, 0.0]),
            chunk("c2", 1, "rust", vec![0.9, 0.1]),
        ],
        ..Default::default()
    })
    .unwrap();
    idx.upsert_document(IndexRequest {
        doc_id: "d2".into(),
        filename: "b.md".into(),
        dim: 2,
        chunks: vec![
            chunk("c3", 0, "Café: CAFÉ café! Rust", vec![0.0, 1.0]),
            chunk("c4", 1, "other words only", vec![0.2, 0.8]),
        ],
        ..Default::default()
    })
    .unwrap();

    let hits = idx
        .search(&SearchRequest {
            query_text: ("rust café").to_string(),
            query_vector: None,
            top_k: Some(10),
            mode: SearchMode::Bm25,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap();
    assert!(!hits.is_empty());

    // Independent reference calculation over the 4 chunks.
    // Token lengths: c1=4, c2=1, c3=4 (café, café, café, rust), c4=3.
    let entries: [(&str, &[(&str, usize)], usize); 4] = [
        ("c1", &[("rust", 4)], 4),
        ("c2", &[("rust", 1)], 1),
        ("c3", &[("café", 3), ("rust", 1)], 4),
        ("c4", &[("other", 1), ("words", 1), ("only", 1)], 3),
    ];
    let total_docs = 4.0f64;
    let avg_dl = (4 + 1 + 4 + 3) as f64 / 4.0;
    let mut expected = Vec::new();
    for (id, terms, dl) in entries {
        let mut score = 0.0;
        for q in ["rust", "café"] {
            let Some(&(_, tf)) = terms.iter().find(|(t, _)| *t == q) else {
                continue;
            };
            if tf == 0 {
                continue;
            }
            let df = entries
                .iter()
                .filter(|(_, ts, _)| ts.iter().any(|(t, _)| *t == q))
                .count() as f64;
            let idf = ((total_docs - df + 0.5) / (df + 0.5) + 1.0).ln();
            let tf_f = tf as f64;
            let dl_f = dl as f64;
            let denom = tf_f + 1.5 * (1.0 - 0.75 + 0.75 * (dl_f / avg_dl));
            score += idf * ((tf_f * (1.5 + 1.0)) / denom);
        }
        if score > 0.0 {
            expected.push((id.to_string(), score));
        }
    }
    expected.sort_by(|a, b| b.1.total_cmp(&a.1));
    let mut got: Vec<(String, f64)> = hits
        .iter()
        .map(|h| (h.chunk_id.clone(), h.bm25_score))
        .collect();
    got.sort_by(|a, b| b.1.total_cmp(&a.1));
    assert_eq!(got.len(), expected.len());
    for ((gid, gs), (eid, es)) in got.iter().zip(expected.iter()) {
        assert!(
            (gs - es).abs() < 1e-12,
            "score mismatch {gid} vs {eid}: {gs} vs {es}"
        );
    }
}
