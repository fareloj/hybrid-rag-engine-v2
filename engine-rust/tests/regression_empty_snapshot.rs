use engine_rust::index::{HybridIndex, IndexError};
use std::fs;
use tempfile::tempdir;

#[test]
fn empty_snapshot_file_is_reported_as_corrupt() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("index.json");
    fs::write(&path, "").unwrap();

    match HybridIndex::new(Some(path)) {
        Err(IndexError::Persistence(_)) => {}
        Ok(idx) => panic!(
            "empty existing snapshot was silently loaded as an empty index with {} chunks",
            idx.chunk_count()
        ),
        Err(other) => panic!("unexpected error variant: {:?}", other),
    }
}
