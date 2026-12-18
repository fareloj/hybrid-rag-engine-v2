use engine_rust::index::{HybridIndex, IndexError};
use std::fs;
use tempfile::tempdir;

#[test]
fn dimension_inconsistent_snapshot_is_rejected() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("index.json");
    let corrupt_snapshot = r#"{"embedding_dim":2,"chunks":[{"chunk_id":"c1","doc_id":"d1","filename":"a.txt","index":0,"text":"hello world","vector":[1.0,0.0,0.0]}]}"#;
    fs::write(&path, corrupt_snapshot).unwrap();

    match HybridIndex::new(Some(path)) {
        Err(IndexError::Persistence(_)) => {}
        Ok(idx) => panic!(
            "dimension-inconsistent snapshot was loaded (embedding_dim={:?}, chunks={})",
            idx.embedding_dim(),
            idx.chunk_count()
        ),
        Err(other) => panic!("unexpected error variant: {:?}", other),
    }
}
