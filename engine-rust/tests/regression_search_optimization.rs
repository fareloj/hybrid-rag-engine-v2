use engine_rust::index::{HybridIndex, IndexError};
use engine_rust::models::{IndexChunkInput, IndexRequest, SearchMode, SearchRequest};

fn chunk(id: &str, idx: usize, text: &str, vector: Vec<f32>) -> IndexChunkInput {
    IndexChunkInput {
        chunk_id: id.into(),
        index: idx,
        text: text.into(),
        vector,
    }
}

fn build_index() -> HybridIndex {
    let mut idx = HybridIndex::new(None).unwrap();
    idx.upsert_document(IndexRequest {
        doc_id: "d1".into(),
        filename: "a.md".into(),
        dim: 3,
        chunks: vec![
            chunk("a1", 0, "rust vector search engine", vec![1.0, 0.0, 0.0]),
            chunk("a2", 1, "java gateway http service", vec![0.0, 1.0, 0.0]),
        ],
        ..Default::default()
    })
    .unwrap();
    idx.upsert_document(IndexRequest {
        doc_id: "d2".into(),
        filename: "b.md".into(),
        dim: 3,
        chunks: vec![
            chunk("b1", 0, "hybrid bm25 search ranking", vec![0.8, 0.2, 0.0]),
            chunk(
                "b2",
                1,
                "vector search and rust tokens",
                vec![0.6, 0.0, 0.8],
            ),
            chunk("b3", 2, "unrelated cooking recipe", vec![0.0, 0.0, 1.0]),
        ],
        ..Default::default()
    })
    .unwrap();
    idx
}

#[test]
fn bm25_scores_ignore_duplicate_query_terms_and_match_formula() {
    let idx = build_index();
    let single = idx
        .search(&SearchRequest {
            query_text: ("rust search").to_string(),
            query_vector: None,
            top_k: Some(10),
            mode: SearchMode::Bm25,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap();
    let repeated = idx
        .search(&SearchRequest {
            query_text: ("rust rust search SEARCH search").to_string(),
            query_vector: None,
            top_k: Some(10),
            mode: SearchMode::Bm25,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap();
    assert_eq!(single.len(), repeated.len());
    for (a, b) in single.iter().zip(repeated.iter()) {
        assert_eq!(a.chunk_id, b.chunk_id);
        assert!((a.score - b.score).abs() < 1e-12);
        assert!((a.bm25_score - b.bm25_score).abs() < 1e-12);
    }

    // Independent BM25 reference over the 5 chunks of this small corpus.
    let chunks: [(&str, &[&str]); 5] = [
        ("a1", &["rust", "vector", "search", "engine"]),
        ("a2", &["java", "gateway", "http", "service"]),
        ("b1", &["hybrid", "bm25", "search", "ranking"]),
        ("b2", &["vector", "search", "and", "rust", "tokens"]),
        ("b3", &["unrelated", "cooking", "recipe"]),
    ];
    let total_docs = chunks.len() as f64;
    let avg_dl = chunks.iter().map(|(_, t)| t.len()).sum::<usize>() as f64 / total_docs;
    let mut expected: Vec<(String, f64)> = Vec::new();
    for (id, tokens) in chunks {
        let mut score = 0.0;
        for term in ["rust", "search"] {
            let tf = tokens.iter().filter(|&&t| t == term).count() as f64;
            if tf == 0.0 {
                continue;
            }
            let df = chunks
                .iter()
                .filter(|(_, toks)| toks.contains(&term))
                .count() as f64;
            let idf = ((total_docs - df + 0.5) / (df + 0.5) + 1.0).ln();
            let dl = tokens.len() as f64;
            let denom = tf + 1.5 * (1.0 - 0.75 + 0.75 * (dl / avg_dl));
            score += idf * ((tf * (1.5 + 1.0)) / denom);
        }
        if score > 0.0 {
            expected.push((id.to_string(), score));
        }
    }
    let mut got: Vec<(String, f64)> = single
        .iter()
        .map(|h| (h.chunk_id.clone(), h.bm25_score))
        .collect();
    // BM25 ties can be broken by bucket iteration order; compare order among
    // distinct scores and each score value.
    expected.sort_by(|a, b| b.1.total_cmp(&a.1));
    got.sort_by(|a, b| b.1.total_cmp(&a.1));
    assert_eq!(got.len(), expected.len());
    for ((gid, gscore), (eid, escore)) in got.iter().zip(expected.iter()) {
        assert!(
            (gscore - escore).abs() < 1e-12,
            "score mismatch for {gid} vs {eid}"
        );
    }
    for pair in got.windows(2) {
        assert!(pair[0].1 >= pair[1].1);
    }
    // Ranking returned by search must be non-increasing in score.
    for pair in single.windows(2) {
        assert!(pair[0].score >= pair[1].score);
    }
}

#[test]
fn hybrid_rrf_matches_vector_and_bm25_rank_positions() {
    let idx = build_index();
    let qv = [0.7f32, 0.3, 0.5];
    let vec_hits = idx
        .search(&SearchRequest {
            query_text: ("").to_string(),
            query_vector: Some(&qv).map(|v| v.to_vec()),
            top_k: Some(50),
            mode: SearchMode::Vector,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap();
    let bm25_hits = idx
        .search(&SearchRequest {
            query_text: ("rust search vector").to_string(),
            query_vector: None,
            top_k: Some(50),
            mode: SearchMode::Bm25,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap();
    let hybrid_hits = idx
        .search(&SearchRequest {
            query_text: ("rust search vector").to_string(),
            query_vector: Some(&qv).map(|v| v.to_vec()),
            top_k: Some(50),
            mode: SearchMode::Hybrid,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap();
    assert_eq!(hybrid_hits.len(), 5);

    let mut expected_score = std::collections::HashMap::new();
    let mut expected_vs = std::collections::HashMap::new();
    let mut expected_bs = std::collections::HashMap::new();
    for (pos, hit) in vec_hits.iter().enumerate() {
        *expected_score.entry(hit.chunk_id.clone()).or_insert(0.0) +=
            1.0 / (60.0 + (pos + 1) as f64);
        expected_vs.insert(hit.chunk_id.clone(), hit.vector_score);
    }
    for (pos, hit) in bm25_hits.iter().enumerate() {
        *expected_score.entry(hit.chunk_id.clone()).or_insert(0.0) +=
            1.0 / (60.0 + (pos + 1) as f64);
        expected_bs.insert(hit.chunk_id.clone(), hit.bm25_score);
    }
    for hit in &hybrid_hits {
        let exp = expected_score.get(&hit.chunk_id).copied().unwrap();
        assert!(
            (hit.score - exp).abs() < 1e-12,
            "rrf mismatch for {}",
            hit.chunk_id
        );
        assert!((hit.vector_score - *expected_vs.get(&hit.chunk_id).unwrap()).abs() < 1e-12);
        let exp_bs = expected_bs.get(&hit.chunk_id).copied().unwrap_or(0.0);
        assert!((hit.bm25_score - exp_bs).abs() < 1e-12);
    }
    for pair in hybrid_hits.windows(2) {
        assert!(pair[0].score >= pair[1].score);
    }
}

#[test]
fn filtered_search_respects_doc_subset_and_empty_filter() {
    let idx = build_index();
    let only_d2 = vec!["d2".to_string()];
    let hits = idx
        .search(&SearchRequest {
            query_text: ("rust search").to_string(),
            query_vector: Some(&[1.0, 0.0, 0.0]).map(|v| v.to_vec()),
            top_k: Some(10),
            mode: SearchMode::Hybrid,
            doc_ids: Some(&only_d2).map(|v| v.to_vec()),
            ..Default::default()
        })
        .unwrap();
    assert!(!hits.is_empty());
    assert!(hits.iter().all(|h| h.doc_id == "d2"));

    let only_missing = vec!["missing".to_string()];
    assert!(idx
        .search(&SearchRequest {
            query_text: ("rust").to_string(),
            query_vector: Some(&[1.0, 0.0, 0.0]).map(|v| v.to_vec()),
            top_k: Some(10),
            mode: SearchMode::Hybrid,
            doc_ids: Some(&only_missing).map(|v| v.to_vec()),
            ..Default::default()
        })
        .unwrap()
        .is_empty());

    let empty_filter: Vec<String> = Vec::new();
    assert!(idx
        .search(&SearchRequest {
            query_text: ("rust").to_string(),
            query_vector: Some(&[1.0, 0.0, 0.0]).map(|v| v.to_vec()),
            top_k: Some(10),
            mode: SearchMode::Hybrid,
            doc_ids: Some(&empty_filter).map(|v| v.to_vec()),
            ..Default::default()
        })
        .unwrap()
        .is_empty());
}

#[test]
fn vector_ties_keep_candidate_order_and_errors_are_preserved() {
    let mut idx = HybridIndex::new(None).unwrap();
    idx.upsert_document(IndexRequest {
        doc_id: "d".into(),
        filename: "t.md".into(),
        dim: 2,
        chunks: vec![
            chunk("c1", 0, "one", vec![1.0, 0.0]),
            chunk("c2", 1, "two", vec![1.0, 0.0]),
            chunk("c3", 2, "three", vec![1.0, 0.0]),
        ],
        ..Default::default()
    })
    .unwrap();
    let hits = idx
        .search(&SearchRequest {
            query_text: ("").to_string(),
            query_vector: Some(&[1.0, 0.0]).map(|v| v.to_vec()),
            top_k: Some(2),
            mode: SearchMode::Vector,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap();
    assert_eq!(hits.len(), 2);
    assert_eq!(hits[0].chunk_id, "c1");
    assert_eq!(hits[1].chunk_id, "c2");

    assert!(matches!(
        idx.search(&SearchRequest {
            query_text: ("x").to_string(),
            query_vector: None,
            top_k: Some(5),
            mode: SearchMode::Hybrid,
            doc_ids: None,
            ..Default::default()
        }),
        Err(IndexError::BadRequest(_))
    ));
    assert!(matches!(
        idx.search(&SearchRequest {
            query_text: ("x").to_string(),
            query_vector: Some(&[1.0]).map(|v| v.to_vec()),
            top_k: Some(5),
            mode: SearchMode::Vector,
            doc_ids: None,
            ..Default::default()
        }),
        Err(IndexError::DimensionMismatch {
            expected: 2,
            got: 1
        })
    ));
    assert!(matches!(
        idx.search(&SearchRequest {
            query_text: ("x").to_string(),
            query_vector: Some(&[f32::NAN, 0.0]).map(|v| v.to_vec()),
            top_k: Some(5),
            mode: SearchMode::Hybrid,
            doc_ids: None,
            ..Default::default()
        }),
        Err(IndexError::BadRequest(_))
    ));

    let empty = HybridIndex::new(None).unwrap();
    assert!(empty
        .search(&SearchRequest {
            query_text: ("x").to_string(),
            query_vector: Some(&[f32::NAN]).map(|v| v.to_vec()),
            top_k: Some(5),
            mode: SearchMode::Hybrid,
            doc_ids: None,
            ..Default::default()
        })
        .unwrap()
        .is_empty());
}
