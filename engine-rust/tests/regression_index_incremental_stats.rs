use engine_rust::index::{HybridIndex, IndexError};
use engine_rust::models::{IndexChunkInput, SearchMode};
use std::fs;
use tempfile::tempdir;

fn chunk(id: &str, idx: usize, text: &str, vec: Vec<f32>) -> IndexChunkInput {
    IndexChunkInput {
        chunk_id: id.into(),
        index: idx,
        text: text.into(),
        vector: vec,
    }
}

fn hit_ids(idx: &HybridIndex, q: &str, mode: SearchMode, qv: Option<&[f32]>) -> Vec<(String, f64)> {
    idx.search(q, qv, 50, mode, None)
        .unwrap()
        .into_iter()
        .map(|h| (h.chunk_id, h.score))
        .collect()
}

fn assert_same_hits(a: &[(String, f64)], b: &[(String, f64)]) {
    assert_eq!(a.len(), b.len(), "hit count mismatch: {a:?} vs {b:?}");
    for ((aid, ascore), (bid, bscore)) in a.iter().zip(b.iter()) {
        assert_eq!(aid, bid, "hit ordering mismatch");
        assert!(
            (ascore - bscore).abs() < 1e-9,
            "score mismatch for {aid}: {ascore} vs {bscore}"
        );
    }
}

#[test]
fn incremental_stats_match_rebuild_after_upserts_replaces_and_deletes() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("index.json");
    let mut idx = HybridIndex::new(Some(path.clone())).unwrap();

    idx.upsert_document(
        "d1".into(),
        "a.md".into(),
        3,
        vec![
            chunk("a1", 0, "rust vector search engine", vec![1.0, 0.0, 0.0]),
            chunk("a2", 1, "rust hybrid ranking", vec![0.8, 0.2, 0.0]),
        ],
    )
    .unwrap();
    idx.upsert_document(
        "d2".into(),
        "b.md".into(),
        3,
        vec![chunk(
            "b1",
            0,
            "java gateway search service",
            vec![0.0, 1.0, 0.0],
        )],
    )
    .unwrap();
    idx.upsert_document(
        "d3".into(),
        "c.md".into(),
        3,
        vec![chunk("c1", 0, "python text tokenizer", vec![0.0, 0.0, 1.0])],
    )
    .unwrap();

    // Replace d1 with different chunks/terms, delete d2, add d4, delete missing.
    idx.upsert_document(
        "d1".into(),
        "a2.md".into(),
        3,
        vec![
            chunk("a1-new", 0, "rust persistence snapshot", vec![0.9, 0.1, 0.0]),
            chunk("a2-new", 1, "atomic file storage", vec![0.7, 0.3, 0.0]),
            chunk("a3-new", 2, "search index chunk", vec![0.6, 0.4, 0.0]),
        ],
    )
    .unwrap();
    assert_eq!(idx.delete_document("d2").unwrap(), 1);
    assert_eq!(idx.delete_document("missing").unwrap(), 0);
    idx.upsert_document(
        "d4".into(),
        "d.md".into(),
        3,
        vec![chunk("d1", 0, "search ranking chunk", vec![0.2, 0.8, 0.0])],
    )
    .unwrap();

    assert_eq!(idx.document_count(), 3);
    assert_eq!(idx.chunk_count(), 5);
    assert_eq!(idx.embedding_dim(), Some(3));
    let tmp_path = {
        let mut os = path.as_os_str().to_os_string();
        os.push(".tmp");
        std::path::PathBuf::from(os)
    };
    assert!(!tmp_path.exists(), "temporary snapshot file must be cleaned up");

    let qv = [0.6f32, 0.4, 0.0];
    let bm25_before = hit_ids(&idx, "search rust chunk snapshot", SearchMode::Bm25, None);
    let hybrid_before = hit_ids(
        &idx,
        "search chunk ranking",
        SearchMode::Hybrid,
        Some(&qv),
    );
    let vector_before = hit_ids(&idx, "", SearchMode::Vector, Some(&qv));
    assert!(bm25_before.iter().all(|(id, _)| id != "b1"));
    assert!(bm25_before.iter().any(|(id, _)| id == "a1-new"));

    let reloaded = HybridIndex::new(Some(path.clone())).unwrap();
    assert_eq!(reloaded.document_count(), idx.document_count());
    assert_eq!(reloaded.chunk_count(), idx.chunk_count());
    assert_eq!(reloaded.embedding_dim(), idx.embedding_dim());
    assert_same_hits(
        &bm25_before,
        &hit_ids(&reloaded, "search rust chunk snapshot", SearchMode::Bm25, None),
    );
    assert_same_hits(
        &hybrid_before,
        &hit_ids(
            &reloaded,
            "search chunk ranking",
            SearchMode::Hybrid,
            Some(&qv),
        ),
    );
    assert_same_hits(
        &vector_before,
        &hit_ids(&reloaded, "", SearchMode::Vector, Some(&qv)),
    );

    // Deleting every document resets dimension state and reloads as empty.
    assert_eq!(idx.delete_document("d1").unwrap(), 3);
    assert_eq!(idx.delete_document("d3").unwrap(), 1);
    assert_eq!(idx.delete_document("d4").unwrap(), 1);
    assert_eq!(idx.document_count(), 0);
    assert_eq!(idx.chunk_count(), 0);
    assert_eq!(idx.embedding_dim(), None);
    let raw = fs::read_to_string(&path).unwrap();
    assert_eq!(raw, r#"{"embedding_dim":null,"chunks":[]}"#);
    let empty_reloaded = HybridIndex::new(Some(path.clone())).unwrap();
    assert_eq!(empty_reloaded.chunk_count(), 0);
    assert_eq!(empty_reloaded.embedding_dim(), None);

    // With the index empty again, a document with a different dimension is valid.
    idx.upsert_document(
        "d5".into(),
        "e.md".into(),
        2,
        vec![chunk("e1", 0, "new dimension", vec![1.0, 0.0])],
    )
    .unwrap();
    assert_eq!(idx.embedding_dim(), Some(2));
    assert_eq!(HybridIndex::new(Some(path)).unwrap().embedding_dim(), Some(2));
}

#[test]
fn failed_persistence_on_delete_or_replace_leaves_chunks_and_stats_unchanged() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("index.json");
    let mut idx = HybridIndex::new(Some(path.clone())).unwrap();
    idx.upsert_document(
        "d1".into(),
        "a.md".into(),
        2,
        vec![
            chunk("c1", 0, "rust search engine", vec![1.0, 0.0]),
            chunk("c2", 1, "rust index search", vec![0.7, 0.3]),
        ],
    )
    .unwrap();
    idx.upsert_document(
        "d2".into(),
        "b.md".into(),
        2,
        vec![chunk("c3", 0, "java gateway service", vec![0.0, 1.0])],
    )
    .unwrap();

    let bm25_before = hit_ids(&idx, "rust search", SearchMode::Bm25, None);
    let qv = [0.5f32, 0.5];
    let hybrid_before = hit_ids(&idx, "rust search", SearchMode::Hybrid, Some(&qv));

    // Replace the snapshot file with a non-empty directory so the atomic rename
    // over it fails while the preceding temp write succeeds.
    fs::remove_file(&path).unwrap();
    fs::create_dir_all(&path).unwrap();
    fs::write(path.join("keep"), "x").unwrap();

    let del_err = idx.delete_document("d1");
    assert!(matches!(del_err, Err(IndexError::Persistence(_))));
    assert_eq!(idx.document_count(), 2);
    assert_eq!(idx.chunk_count(), 3);
    assert_same_hits(&bm25_before, &hit_ids(&idx, "rust search", SearchMode::Bm25, None));
    assert_same_hits(
        &hybrid_before,
        &hit_ids(&idx, "rust search", SearchMode::Hybrid, Some(&qv)),
    );

    let upsert_err = idx.upsert_document(
        "d1".into(),
        "a.md".into(),
        2,
        vec![chunk("c1-repl", 0, "replacement text", vec![1.0, 0.0])],
    );
    assert!(matches!(upsert_err, Err(IndexError::Persistence(_))));
    assert_eq!(idx.document_count(), 2);
    assert_eq!(idx.chunk_count(), 3);
    assert_same_hits(&bm25_before, &hit_ids(&idx, "rust search", SearchMode::Bm25, None));
    let tmp_path = {
        let mut os = path.as_os_str().to_os_string();
        os.push(".tmp");
        std::path::PathBuf::from(os)
    };
    assert!(!tmp_path.exists(), "failed rename must clean up temp file");
}
