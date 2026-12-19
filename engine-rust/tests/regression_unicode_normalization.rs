use engine_rust::index::{tokenize, HybridIndex};
use engine_rust::models::{IndexChunkInput, SearchMode};

#[test]
fn bm25_matches_canonically_equivalent_unicode_across_nfc_and_nfd() {
    let nfc = "café naïve";
    let nfd = "cafe\u{301} nai\u{308}ve";
    assert_eq!(tokenize(nfc), tokenize(nfd));

    let mut idx = HybridIndex::new(None).unwrap();
    idx.upsert_document(
        "d1".into(),
        "unicode.txt".into(),
        2,
        vec![IndexChunkInput {
            chunk_id: "c1".into(),
            index: 0,
            text: nfd.into(),
            vector: vec![1.0, 0.0],
        }],
    )
    .unwrap();

    let hits = idx.search(nfc, None, 5, SearchMode::Bm25, None).unwrap();
    assert_eq!(
        hits.len(),
        1,
        "BM25 must find NFD-indexed accented text with an NFC query"
    );
    assert_eq!(hits[0].chunk_id, "c1");
}
