use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use unicode_normalization::UnicodeNormalization;

use crate::models::{IndexChunkInput, SearchHit, SearchMode};

const BM25_K1: f64 = 1.5;
const BM25_B: f64 = 0.75;
const RRF_K: f64 = 60.0;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum IndexError {
    BadRequest(String),
    DimensionMismatch { expected: usize, got: usize },
    Persistence(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct StoredChunk {
    chunk_id: String,
    doc_id: String,
    filename: String,
    index: usize,
    text: String,
    vector: Vec<f32>,
    #[serde(skip)]
    norm: f64,
    #[serde(skip)]
    term_freqs: HashMap<String, usize>,
    #[serde(skip)]
    token_len: usize,
}

#[derive(Debug, Serialize, Deserialize)]
struct PersistedSnapshot {
    embedding_dim: Option<usize>,
    chunks: Vec<StoredChunk>,
}

#[derive(Serialize)]
struct PersistedSnapshotRef<'a> {
    embedding_dim: Option<usize>,
    chunks: Vec<&'a StoredChunk>,
}

pub struct HybridIndex {
    chunks: Vec<StoredChunk>,
    embedding_dim: Option<usize>,
    doc_freqs: HashMap<String, usize>,
    avg_doc_len: f64,
    storage_path: Option<PathBuf>,
}

impl HybridIndex {
    pub fn new(storage_path: Option<PathBuf>) -> Result<Self, IndexError> {
        let mut idx = Self {
            chunks: Vec::new(),
            embedding_dim: None,
            doc_freqs: HashMap::new(),
            avg_doc_len: 0.0,
            storage_path,
        };
        idx.load_from_disk()?;
        Ok(idx)
    }

    pub fn document_count(&self) -> usize {
        self.chunks
            .iter()
            .map(|c| c.doc_id.as_str())
            .collect::<HashSet<_>>()
            .len()
    }

    pub fn chunk_count(&self) -> usize {
        self.chunks.len()
    }

    pub fn embedding_dim(&self) -> Option<usize> {
        self.embedding_dim
    }

    pub fn upsert_document(
        &mut self,
        doc_id: String,
        filename: String,
        dim: usize,
        inputs: Vec<IndexChunkInput>,
    ) -> Result<usize, IndexError> {
        if doc_id.trim().is_empty() {
            return Err(IndexError::BadRequest("doc_id must not be empty".into()));
        }
        if inputs.is_empty() {
            return Err(IndexError::BadRequest("chunks must not be empty".into()));
        }
        if dim == 0 {
            return Err(IndexError::BadRequest("dim must be greater than 0".into()));
        }

        // Check dimension consistency against remaining chunks (excluding same doc_id being replaced).
        let has_other_docs = self.chunks.iter().any(|c| c.doc_id != doc_id);
        if has_other_docs {
            if let Some(existing_dim) = self.embedding_dim {
                if existing_dim != dim {
                    return Err(IndexError::DimensionMismatch {
                        expected: existing_dim,
                        got: dim,
                    });
                }
            }
        }

        let mut prepared = Vec::with_capacity(inputs.len());
        for input in inputs {
            if input.vector.len() != dim {
                return Err(IndexError::BadRequest(format!(
                    "chunk '{}' vector length {} does not match declared dim {}",
                    input.chunk_id,
                    input.vector.len(),
                    dim
                )));
            }
            if input.vector.iter().any(|v| !v.is_finite()) {
                return Err(IndexError::BadRequest(format!(
                    "chunk '{}' vector contains NaN or infinite values",
                    input.chunk_id
                )));
            }
            prepared.push(build_stored_chunk(doc_id.clone(), filename.clone(), input));
        }

        let count = prepared.len();
        let next_dim = Some(dim);

        // Persist before mutating in-memory state so a persistence failure leaves
        // the index unchanged, without deep-cloning retained chunks or the
        // snapshot just to serialize it.
        self.persist_snapshot(
            next_dim,
            self.chunks
                .iter()
                .filter(|c| c.doc_id != doc_id)
                .chain(prepared.iter()),
        )?;

        for chunk in self.chunks.iter().filter(|c| c.doc_id == doc_id) {
            for term in chunk.term_freqs.keys() {
                let remove = if let Some(count) = self.doc_freqs.get_mut(term.as_str()) {
                    *count -= 1;
                    *count == 0
                } else {
                    false
                };
                if remove {
                    self.doc_freqs.remove(term.as_str());
                }
            }
        }
        for chunk in &prepared {
            for term in chunk.term_freqs.keys() {
                if let Some(count) = self.doc_freqs.get_mut(term.as_str()) {
                    *count += 1;
                } else {
                    self.doc_freqs.insert(term.clone(), 1);
                }
            }
        }

        self.chunks.retain(|c| c.doc_id != doc_id);
        self.chunks.extend(prepared);
        self.embedding_dim = next_dim;
        self.recompute_avg_doc_len();
        Ok(count)
    }

    pub fn delete_document(&mut self, doc_id: &str) -> Result<usize, IndexError> {
        let removed = self.chunks.iter().filter(|c| c.doc_id == doc_id).count();
        if removed == 0 {
            return Ok(0);
        }
        let next_dim = if removed == self.chunks.len() {
            None
        } else {
            self.embedding_dim
        };

        self.persist_snapshot(
            next_dim,
            self.chunks.iter().filter(|c| c.doc_id != doc_id),
        )?;

        for chunk in self.chunks.iter().filter(|c| c.doc_id == doc_id) {
            for term in chunk.term_freqs.keys() {
                let remove = if let Some(count) = self.doc_freqs.get_mut(term.as_str()) {
                    *count -= 1;
                    *count == 0
                } else {
                    false
                };
                if remove {
                    self.doc_freqs.remove(term.as_str());
                }
            }
        }

        self.chunks.retain(|c| c.doc_id != doc_id);
        self.embedding_dim = next_dim;
        self.recompute_avg_doc_len();
        Ok(removed)
    }

    pub fn search(
        &self,
        query_text: &str,
        query_vector: Option<&[f32]>,
        top_k: usize,
        mode: SearchMode,
        doc_ids: Option<&[String]>,
    ) -> Result<Vec<SearchHit>, IndexError> {
        let k = top_k.clamp(1, 50);
        if self.chunks.is_empty() {
            return Ok(Vec::new());
        }

        let needs_vector = matches!(mode, SearchMode::Vector | SearchMode::Hybrid);
        let query_vec_norm = if needs_vector {
            let qv = query_vector.ok_or_else(|| {
                IndexError::BadRequest(
                    "query_vector is required for vector and hybrid search modes".into(),
                )
            })?;
            if qv.iter().any(|v| !v.is_finite()) {
                return Err(IndexError::BadRequest(
                    "query_vector contains NaN or infinite values".into(),
                ));
            }
            if let Some(expected) = self.embedding_dim {
                if qv.len() != expected {
                    return Err(IndexError::DimensionMismatch {
                        expected,
                        got: qv.len(),
                    });
                }
            }
            Some((qv, l2_norm(qv)))
        } else {
            None
        };

        let filter: Option<HashSet<&str>> =
            doc_ids.map(|ids| ids.iter().map(|s| s.as_str()).collect());
        let candidates: Vec<usize> = match &filter {
            Some(set) => self
                .chunks
                .iter()
                .enumerate()
                .filter(|(_, c)| set.contains(c.doc_id.as_str()))
                .map(|(i, _)| i)
                .collect(),
            None => (0..self.chunks.len()).collect(),
        };

        if candidates.is_empty() {
            return Ok(Vec::new());
        }

        let n = candidates.len();
        let mut vector_scores = Vec::new();
        if let Some((qv, qnorm)) = query_vec_norm {
            vector_scores.reserve_exact(n);
            for &idx in &candidates {
                let c = &self.chunks[idx];
                vector_scores.push(cosine_similarity(qv, qnorm, &c.vector, c.norm));
            }
        }

        let mut bm25_scores = Vec::new();
        if matches!(mode, SearchMode::Bm25 | SearchMode::Hybrid) {
            let q_tokens = tokenize(query_text);
            // Deduplicate query terms once per search instead of once per candidate
            // chunk, and precompute each term's IDF (independent of the chunk).
            let mut seen = HashSet::with_capacity(q_tokens.len());
            let mut unique_terms: Vec<&str> = Vec::with_capacity(q_tokens.len());
            for token in &q_tokens {
                if seen.insert(token.as_str()) {
                    unique_terms.push(token.as_str());
                }
            }
            let total_docs = self.chunks.len() as f64;
            let query_terms: Vec<(&str, f64)> = unique_terms
                .into_iter()
                .map(|term| {
                    let df = *self.doc_freqs.get(term).unwrap_or(&0) as f64;
                    let idf = ((total_docs - df + 0.5) / (df + 0.5) + 1.0).ln();
                    (term, idf)
                })
                .collect();
            bm25_scores.reserve_exact(n);
            for &idx in &candidates {
                let c = &self.chunks[idx];
                bm25_scores.push(self.score_bm25(c, &query_terms));
            }
        }

        let mut ranked: Vec<(usize, f64, f64, f64)> = match mode {
            SearchMode::Vector => (0..n)
                .map(|pos| {
                    let vs = vector_scores[pos];
                    (pos, vs, vs, 0.0)
                })
                .collect(),
            SearchMode::Bm25 => (0..n)
                .filter_map(|pos| {
                    let bs = bm25_scores[pos];
                    if bs > 0.0 {
                        Some((pos, bs, 0.0, bs))
                    } else {
                        None
                    }
                })
                .collect(),
            SearchMode::Hybrid => {
                let mut vec_order: Vec<usize> = (0..n).collect();
                vec_order.sort_by(|&a, &b| vector_scores[b].total_cmp(&vector_scores[a]));
                let mut vec_rank = vec![0usize; n];
                for (pos, &cand_pos) in vec_order.iter().enumerate() {
                    vec_rank[cand_pos] = pos + 1;
                }

                let mut bm25_order: Vec<usize> = (0..n)
                    .filter(|&pos| bm25_scores[pos] > 0.0)
                    .collect();
                bm25_order.sort_by(|&a, &b| bm25_scores[b].total_cmp(&bm25_scores[a]));
                let mut bm25_rank = vec![0usize; n];
                for (pos, &cand_pos) in bm25_order.iter().enumerate() {
                    bm25_rank[cand_pos] = pos + 1;
                }

                (0..n)
                    .map(|pos| {
                        let mut rrf = 0.0;
                        if vec_rank[pos] != 0 {
                            rrf += 1.0 / (RRF_K + vec_rank[pos] as f64);
                        }
                        if bm25_rank[pos] != 0 {
                            rrf += 1.0 / (RRF_K + bm25_rank[pos] as f64);
                        }
                        (
                            pos,
                            rrf,
                            vector_scores[pos],
                            bm25_scores[pos],
                        )
                    })
                    .collect()
            }
        };

        ranked.sort_by(|a, b| b.1.total_cmp(&a.1));
        ranked.truncate(k);

        Ok(ranked
            .into_iter()
            .map(|(cand_pos, score, vector_score, bm25_score)| {
                let c = &self.chunks[candidates[cand_pos]];
                SearchHit {
                    chunk_id: c.chunk_id.clone(),
                    doc_id: c.doc_id.clone(),
                    filename: c.filename.clone(),
                    index: c.index,
                    text: c.text.clone(),
                    score,
                    vector_score,
                    bm25_score,
                }
            })
            .collect())
    }

    fn score_bm25(&self, chunk: &StoredChunk, query_terms: &[(&str, f64)]) -> f64 {
        if query_terms.is_empty() || chunk.token_len == 0 || self.avg_doc_len <= 0.0 {
            return 0.0;
        }
        let dl = chunk.token_len as f64;
        let mut score = 0.0;
        for &(term, idf) in query_terms {
            let tf = match chunk.term_freqs.get(term) {
                Some(&count) if count > 0 => count as f64,
                _ => continue,
            };
            let denom = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (dl / self.avg_doc_len));
            score += idf * ((tf * (BM25_K1 + 1.0)) / denom);
        }
        score
    }

    fn rebuild_bm25_stats(&mut self) {
        self.doc_freqs.clear();
        let mut total_len = 0usize;
        for chunk in &self.chunks {
            total_len += chunk.token_len;
            for term in chunk.term_freqs.keys() {
                *self.doc_freqs.entry(term.clone()).or_insert(0) += 1;
            }
        }
        self.avg_doc_len = if self.chunks.is_empty() {
            0.0
        } else {
            total_len as f64 / self.chunks.len() as f64
        };
    }

    fn recompute_avg_doc_len(&mut self) {
        let total_len: usize = self.chunks.iter().map(|c| c.token_len).sum();
        self.avg_doc_len = if self.chunks.is_empty() {
            0.0
        } else {
            total_len as f64 / self.chunks.len() as f64
        };
    }

    fn persist_snapshot<'a, I>(
        &self,
        embedding_dim: Option<usize>,
        chunks: I,
    ) -> Result<(), IndexError>
    where
        I: IntoIterator<Item = &'a StoredChunk>,
    {
        let Some(path) = &self.storage_path else {
            return Ok(());
        };
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent).map_err(|e| {
                    IndexError::Persistence(format!("Failed creating storage dir: {e}"))
                })?;
            }
        }
        let snapshot = PersistedSnapshotRef {
            embedding_dim,
            chunks: chunks.into_iter().collect(),
        };
        let tmp_path = temp_path_for(path);
        let file = fs::File::create(&tmp_path).map_err(|e| {
            IndexError::Persistence(format!("Failed writing temp snapshot: {e}"))
        })?;
        let mut writer = std::io::BufWriter::new(file);
        if let Err(e) = serde_json::to_writer(&mut writer, &snapshot) {
            let _ = fs::remove_file(&tmp_path);
            return Err(IndexError::Persistence(format!(
                "Failed serializing index: {e}"
            )));
        }
        if let Err(e) = std::io::Write::flush(&mut writer) {
            let _ = fs::remove_file(&tmp_path);
            return Err(IndexError::Persistence(format!(
                "Failed writing temp snapshot: {e}"
            )));
        }
        drop(writer);
        if let Err(e) = fs::rename(&tmp_path, path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(IndexError::Persistence(format!(
                "Failed replacing snapshot: {e}"
            )));
        }
        Ok(())
    }

    fn load_from_disk(&mut self) -> Result<(), IndexError> {
        let Some(path) = &self.storage_path else {
            return Ok(());
        };
        if !path.exists() {
            return Ok(());
        }
        let raw = fs::read_to_string(path)
            .map_err(|e| IndexError::Persistence(format!("Failed reading index snapshot: {e}")))?;
        let snapshot: PersistedSnapshot = serde_json::from_str(&raw)
            .map_err(|e| IndexError::Persistence(format!("Corrupt index snapshot: {e}")))?;
        if snapshot.chunks.is_empty() != snapshot.embedding_dim.is_none() {
            return Err(IndexError::Persistence(
                "Corrupt index snapshot: embedding_dim does not match chunks".into(),
            ));
        }
        if let Some(dim) = snapshot.embedding_dim {
            for chunk in &snapshot.chunks {
                if chunk.vector.len() != dim {
                    return Err(IndexError::Persistence(format!(
                        "Corrupt index snapshot: chunk '{}' vector length {} does not match embedding_dim {}",
                        chunk.chunk_id,
                        chunk.vector.len(),
                        dim
                    )));
                }
                if chunk.vector.iter().any(|v| !v.is_finite()) {
                    return Err(IndexError::Persistence(format!(
                        "Corrupt index snapshot: chunk '{}' vector contains NaN or infinite values",
                        chunk.chunk_id
                    )));
                }
            }
        }

        self.embedding_dim = snapshot.embedding_dim;
        self.chunks = snapshot
            .chunks
            .into_iter()
            .map(|mut c| {
                c.norm = l2_norm(&c.vector);
                let (tf, len) = compute_term_freqs(&c.text);
                c.term_freqs = tf;
                c.token_len = len;
                c
            })
            .collect();
        self.rebuild_bm25_stats();
        Ok(())
    }
}

fn temp_path_for(path: &Path) -> PathBuf {
    let mut os = path.as_os_str().to_os_string();
    os.push(".tmp");
    PathBuf::from(os)
}

fn build_stored_chunk(doc_id: String, filename: String, input: IndexChunkInput) -> StoredChunk {
    let norm = l2_norm(&input.vector);
    let (term_freqs, token_len) = compute_term_freqs(&input.text);
    StoredChunk {
        chunk_id: input.chunk_id,
        doc_id,
        filename,
        index: input.index,
        text: input.text,
        vector: input.vector,
        norm,
        term_freqs,
        token_len,
    }
}

fn l2_norm(v: &[f32]) -> f64 {
    v.iter().map(|&x| (x as f64) * (x as f64)).sum::<f64>().sqrt()
}

fn cosine_similarity(a: &[f32], a_norm: f64, b: &[f32], b_norm: f64) -> f64 {
    if a_norm <= 1e-12 || b_norm <= 1e-12 {
        return 0.0;
    }
    let dot: f64 = a
        .iter()
        .zip(b.iter())
        .map(|(&x, &y)| (x as f64) * (y as f64))
        .sum();
    dot / (a_norm * b_norm)
}

pub fn tokenize(text: &str) -> Vec<String> {
    if text.is_ascii() {
        return tokenize_ascii(text);
    }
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

fn tokenize_ascii(text: &str) -> Vec<String> {
    let bytes = text.as_bytes();
    let mut tokens = Vec::new();
    let mut i = 0usize;
    while i < bytes.len() {
        while i < bytes.len() && !bytes[i].is_ascii_alphanumeric() {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        let start = i;
        while i < bytes.len() && bytes[i].is_ascii_alphanumeric() {
            i += 1;
        }
        tokens.push(text[start..i].to_ascii_lowercase());
    }
    tokens
}

#[inline]
fn record_token(tf: &mut HashMap<String, usize>, scratch: &mut String) {
    if let Some(count) = tf.get_mut(scratch.as_str()) {
        *count += 1;
    } else {
        tf.insert(scratch.clone(), 1);
    }
    scratch.clear();
}

fn compute_term_freqs(text: &str) -> (HashMap<String, usize>, usize) {
    if text.is_ascii() {
        return compute_term_freqs_ascii(text);
    }
    let mut tf = HashMap::new();
    let mut len = 0usize;
    let mut scratch = String::new();
    for ch in text.nfc() {
        if ch.is_alphanumeric() {
            for lc in ch.to_lowercase() {
                scratch.push(lc);
            }
        } else if !scratch.is_empty() {
            len += 1;
            record_token(&mut tf, &mut scratch);
        }
    }
    if !scratch.is_empty() {
        len += 1;
        record_token(&mut tf, &mut scratch);
    }
    (tf, len)
}

fn compute_term_freqs_ascii(text: &str) -> (HashMap<String, usize>, usize) {
    let bytes = text.as_bytes();
    let mut tf = HashMap::new();
    let mut len = 0usize;
    let mut scratch = String::new();
    let mut i = 0usize;
    while i < bytes.len() {
        while i < bytes.len() && !bytes[i].is_ascii_alphanumeric() {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        let start = i;
        while i < bytes.len() && bytes[i].is_ascii_alphanumeric() {
            i += 1;
        }
        scratch.clear();
        for &b in &bytes[start..i] {
            scratch.push(b.to_ascii_lowercase() as char);
        }
        len += 1;
        record_token(&mut tf, &mut scratch);
    }
    (tf, len)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn sample_chunk(id: &str, idx: usize, text: &str, vec: Vec<f32>) -> IndexChunkInput {
        IndexChunkInput {
            chunk_id: id.into(),
            index: idx,
            text: text.into(),
            vector: vec,
        }
    }

    #[test]
    fn hybrid_vector_and_bm25_search_rank_expected_chunk_first() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(
            "d1".into(),
            "rust.md".into(),
            2,
            vec![
                sample_chunk("c1", 0, "Rust builds fast vector search with BM25", vec![1.0, 0.0]),
                sample_chunk("c2", 1, "Java orchestrates REST APIs and metadata", vec![0.0, 1.0]),
            ],
        )
        .unwrap();

        let vec_hits = idx
            .search("vector", Some(&[0.95, 0.05]), 2, SearchMode::Vector, None)
            .unwrap();
        assert_eq!(vec_hits[0].chunk_id, "c1");
        assert!(vec_hits[0].vector_score > 0.99);

        let bm25_hits = idx
            .search("Java metadata", None, 2, SearchMode::Bm25, None)
            .unwrap();
        assert_eq!(bm25_hits.len(), 1);
        assert_eq!(bm25_hits[0].chunk_id, "c2");

        let hybrid_hits = idx
            .search("Rust BM25", Some(&[1.0, 0.0]), 2, SearchMode::Hybrid, None)
            .unwrap();
        assert_eq!(hybrid_hits[0].chunk_id, "c1");
    }

    #[test]
    fn zero_vector_returns_zero_without_nan_and_mismatch_returns_error() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(
            "d1".into(),
            "a.txt".into(),
            2,
            vec![sample_chunk("c1", 0, "hello world", vec![0.0, 0.0])],
        )
        .unwrap();

        let hits = idx
            .search("hello", Some(&[1.0, 0.0]), 5, SearchMode::Vector, None)
            .unwrap();
        assert_eq!(hits[0].vector_score, 0.0);
        assert!(!hits[0].score.is_nan());

        let mismatch = idx.upsert_document(
            "d2".into(),
            "b.txt".into(),
            3,
            vec![sample_chunk("c2", 0, "other", vec![1.0, 0.0, 0.0])],
        );
        assert_eq!(
            mismatch,
            Err(IndexError::DimensionMismatch {
                expected: 2,
                got: 3
            })
        );
    }

    #[test]
    fn persists_and_reloads_atomically_across_restarts() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("index.json");

        {
            let mut idx = HybridIndex::new(Some(path.clone())).unwrap();
            idx.upsert_document(
                "d1".into(),
                "persisted.md".into(),
                2,
                vec![sample_chunk("c1", 0, "Persistência em disco no Rust", vec![0.6, 0.8])],
            )
            .unwrap();
        }

        let reloaded = HybridIndex::new(Some(path)).unwrap();
        assert_eq!(reloaded.document_count(), 1);
        assert_eq!(reloaded.chunk_count(), 1);
        assert_eq!(reloaded.embedding_dim(), Some(2));

        let hits = reloaded
            .search("persistência", None, 3, SearchMode::Bm25, None)
            .unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].filename, "persisted.md");
    }

    #[test]
    fn failed_persistence_leaves_in_memory_index_unchanged() {
        let dir = tempdir().unwrap();
        // Point storage_path at a non-empty directory so renaming the temp file over it fails.
        let blocking_dir = dir.path().join("cannot_overwrite_dir");
        fs::create_dir_all(&blocking_dir).unwrap();
        fs::write(blocking_dir.join("keep"), "x").unwrap();

        let mut idx = HybridIndex {
            chunks: Vec::new(),
            embedding_dim: None,
            doc_freqs: HashMap::new(),
            avg_doc_len: 0.0,
            storage_path: Some(blocking_dir),
        };

        let res = idx.upsert_document(
            "d1".into(),
            "fail.md".into(),
            2,
            vec![sample_chunk("c1", 0, "Should not remain in memory", vec![1.0, 0.0])],
        );
        assert!(matches!(res, Err(IndexError::Persistence(_))));
        assert_eq!(idx.chunk_count(), 0);
        assert_eq!(idx.embedding_dim(), None);
    }
}
