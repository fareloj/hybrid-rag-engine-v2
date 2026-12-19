use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use unicode_normalization::UnicodeNormalization;

use crate::models::{
    default_tenant, IndexChunkInput, IndexRequest, RerankMode, SearchHit, SearchMode, SearchRequest,
};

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
    #[serde(default = "default_tenant")]
    tenant_id: String,
    chunk_id: String,
    doc_id: String,
    filename: String,
    index: usize,
    text: String,
    vector: Vec<f32>,
    #[serde(default)]
    metadata: HashMap<String, String>,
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

#[derive(Debug, Default)]
struct TenantStats {
    doc_freqs: HashMap<String, usize>,
    avg_doc_len: f64,
    chunk_count: usize,
}

pub struct HybridIndex {
    chunks: Vec<StoredChunk>,
    embedding_dim: Option<usize>,
    tenant_stats: HashMap<String, TenantStats>,
    storage_path: Option<PathBuf>,
}

pub fn is_valid_tenant_id(tenant_id: &str) -> bool {
    // Pattern: ^[a-z0-9][a-z0-9._-]{0,31}$
    let mut chars = tenant_id.chars();
    match chars.next() {
        Some(c) if c.is_ascii_lowercase() || c.is_ascii_digit() => {}
        _ => return false,
    }
    tenant_id.len() <= 32
        && chars.all(|c| {
            c.is_ascii_lowercase() || c.is_ascii_digit() || c == '.' || c == '_' || c == '-'
        })
}

fn resolve_weights(request: &SearchRequest) -> Result<(f64, f64), IndexError> {
    let vector_weight = request.vector_weight.unwrap_or(1.0);
    let bm25_weight = request.bm25_weight.unwrap_or(1.0);
    if !vector_weight.is_finite()
        || !bm25_weight.is_finite()
        || !(0.0..=100.0).contains(&vector_weight)
        || !(0.0..=100.0).contains(&bm25_weight)
        || vector_weight + bm25_weight <= 0.0
    {
        return Err(IndexError::BadRequest(
            "vector_weight and bm25_weight must be between 0 and 100 with a positive sum.".into(),
        ));
    }
    Ok((vector_weight, bm25_weight))
}

fn resolve_rerank(request: &SearchRequest) -> Result<Option<f64>, IndexError> {
    let rerank = request.rerank;
    if matches!(rerank, Some(RerankMode::Mmr)) && matches!(request.mode, SearchMode::Bm25) {
        return Err(IndexError::BadRequest(
            "rerank=mmr requires vector or hybrid mode".into(),
        ));
    }
    if request.rerank_lambda.is_some() && !matches!(rerank, Some(RerankMode::Mmr)) {
        return Err(IndexError::BadRequest(
            "rerank_lambda requires rerank=mmr".into(),
        ));
    }
    match rerank {
        Some(RerankMode::Mmr) => {
            let lambda = request.rerank_lambda.unwrap_or(0.7);
            if !lambda.is_finite() || !(0.0..=1.0).contains(&lambda) {
                return Err(IndexError::BadRequest(
                    "rerank_lambda must be between 0 and 1.".into(),
                ));
            }
            Ok(Some(lambda))
        }
        _ => Ok(None),
    }
}

fn validate_tenant_id(tenant_id: &str) -> Result<(), IndexError> {
    if is_valid_tenant_id(tenant_id) {
        Ok(())
    } else {
        Err(IndexError::BadRequest("Invalid tenant_id.".into()))
    }
}

const MAX_METADATA_ENTRIES: usize = 32;
const MAX_METADATA_KEY_LEN: usize = 64;
const MAX_METADATA_VALUE_CHARS: usize = 256;
const MAX_METADATA_JSON_BYTES: usize = 4096;

fn is_valid_metadata_key(key: &str) -> bool {
    let bytes = key.as_bytes();
    !bytes.is_empty()
        && bytes.len() <= MAX_METADATA_KEY_LEN
        && bytes
            .iter()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

fn validate_metadata_map(
    metadata: &HashMap<String, String>,
    label: &str,
) -> Result<(), IndexError> {
    if metadata.len() > MAX_METADATA_ENTRIES {
        return Err(IndexError::BadRequest(format!(
            "{label} must not contain more than {MAX_METADATA_ENTRIES} entries."
        )));
    }
    for (key, value) in metadata {
        if !is_valid_metadata_key(key) {
            return Err(IndexError::BadRequest(format!(
                "Invalid {label} key. Keys must match ^[A-Za-z0-9._-]{{1,64}}$."
            )));
        }
        if value.chars().count() > MAX_METADATA_VALUE_CHARS {
            return Err(IndexError::BadRequest(format!(
                "{label} values must be at most {MAX_METADATA_VALUE_CHARS} characters."
            )));
        }
        if value.chars().any(|c| c.is_control()) {
            return Err(IndexError::BadRequest(format!(
                "{label} values must not contain control characters."
            )));
        }
    }
    let serialized_len = serde_json::to_string(metadata)
        .map_err(|_| IndexError::BadRequest(format!("Invalid {label}.")))?
        .len();
    if serialized_len > MAX_METADATA_JSON_BYTES {
        return Err(IndexError::BadRequest(format!(
            "{label} exceeds maximum serialized size of {MAX_METADATA_JSON_BYTES} bytes."
        )));
    }
    Ok(())
}

impl HybridIndex {
    pub fn new(storage_path: Option<PathBuf>) -> Result<Self, IndexError> {
        let mut idx = Self {
            chunks: Vec::new(),
            embedding_dim: None,
            tenant_stats: HashMap::new(),
            storage_path,
        };
        idx.load_from_disk()?;
        Ok(idx)
    }

    pub fn document_count(&self) -> usize {
        self.chunks
            .iter()
            .map(|c| (c.tenant_id.as_str(), c.doc_id.as_str()))
            .collect::<HashSet<_>>()
            .len()
    }

    pub fn chunk_count(&self) -> usize {
        self.chunks.len()
    }

    pub fn embedding_dim(&self) -> Option<usize> {
        self.embedding_dim
    }

    pub fn upsert_document(&mut self, request: IndexRequest) -> Result<usize, IndexError> {
        validate_tenant_id(&request.tenant_id)?;
        validate_metadata_map(&request.metadata, "metadata")?;
        let tenant_id = request.tenant_id.clone();
        let doc_id = request.doc_id.clone();
        let filename = request.filename.clone();
        let dim = request.dim;
        let metadata = request.metadata;
        let inputs = request.chunks;
        if doc_id.trim().is_empty() {
            return Err(IndexError::BadRequest("doc_id must not be empty".into()));
        }
        if inputs.is_empty() {
            return Err(IndexError::BadRequest("chunks must not be empty".into()));
        }
        if dim == 0 {
            return Err(IndexError::BadRequest("dim must be greater than 0".into()));
        }

        // Embedding dimension is global across tenants; replacing this tenant's
        // document does not count as another document for the dimension check.
        let has_other_docs = self
            .chunks
            .iter()
            .any(|c| !(c.tenant_id == tenant_id && c.doc_id == doc_id));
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
            prepared.push(build_stored_chunk(
                tenant_id.clone(),
                doc_id.clone(),
                filename.clone(),
                metadata.clone(),
                input,
            ));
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
                .filter(|c| !(c.tenant_id == tenant_id && c.doc_id == doc_id))
                .chain(prepared.iter()),
        )?;

        self.chunks
            .retain(|c| !(c.tenant_id == tenant_id && c.doc_id == doc_id));
        self.chunks.extend(prepared);
        self.embedding_dim = next_dim;
        self.rebuild_bm25_stats();
        Ok(count)
    }

    pub fn delete_document(&mut self, tenant_id: &str, doc_id: &str) -> Result<usize, IndexError> {
        validate_tenant_id(tenant_id)?;
        let removed = self
            .chunks
            .iter()
            .filter(|c| c.tenant_id == tenant_id && c.doc_id == doc_id)
            .count();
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
            self.chunks
                .iter()
                .filter(|c| !(c.tenant_id == tenant_id && c.doc_id == doc_id)),
        )?;

        self.chunks
            .retain(|c| !(c.tenant_id == tenant_id && c.doc_id == doc_id));
        self.embedding_dim = next_dim;
        self.rebuild_bm25_stats();
        Ok(removed)
    }

    pub fn search(&self, request: &SearchRequest) -> Result<Vec<SearchHit>, IndexError> {
        validate_tenant_id(&request.tenant_id)?;
        if let Some(filters) = request.metadata_filters.as_ref() {
            validate_metadata_map(filters, "metadata_filters")?;
        }
        let (vector_weight, bm25_weight) = resolve_weights(request)?;
        let mmr_lambda = resolve_rerank(request)?;
        let tenant_id = request.tenant_id.as_str();
        let query_text = request.query_text.as_str();
        let query_vector = request.query_vector.as_deref();
        let top_k = request.top_k.unwrap_or(5);
        let mode = request.mode;
        let doc_ids = request.doc_ids.as_deref();
        let metadata_filters = request
            .metadata_filters
            .as_ref()
            .filter(|filters| !filters.is_empty());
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
        // Tenant is always the first filter; doc_ids only narrows within the tenant.
        let candidates: Vec<usize> = self
            .chunks
            .iter()
            .enumerate()
            .filter(|(_, c)| {
                c.tenant_id == tenant_id
                    && filter
                        .as_ref()
                        .is_none_or(|set| set.contains(c.doc_id.as_str()))
                    && metadata_filters.is_none_or(|filters| {
                        filters
                            .iter()
                            .all(|(key, value)| c.metadata.get(key) == Some(value))
                    })
            })
            .map(|(i, _)| i)
            .collect();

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
            let stats = self.tenant_stats.get(tenant_id);
            let total_docs = stats.map(|s| s.chunk_count).unwrap_or(0) as f64;
            let avg_doc_len = stats.map(|s| s.avg_doc_len).unwrap_or(0.0);
            let query_terms: Vec<(&str, f64)> = unique_terms
                .into_iter()
                .map(|term| {
                    let df = stats
                        .and_then(|s| s.doc_freqs.get(term))
                        .copied()
                        .unwrap_or(0) as f64;
                    let idf = ((total_docs - df + 0.5) / (df + 0.5) + 1.0).ln();
                    (term, idf)
                })
                .collect();
            bm25_scores.reserve_exact(n);
            for &idx in &candidates {
                let c = &self.chunks[idx];
                bm25_scores.push(score_bm25_for(c, &query_terms, avg_doc_len));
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

                let mut bm25_order: Vec<usize> =
                    (0..n).filter(|&pos| bm25_scores[pos] > 0.0).collect();
                bm25_order.sort_by(|&a, &b| bm25_scores[b].total_cmp(&bm25_scores[a]));
                let mut bm25_rank = vec![0usize; n];
                for (pos, &cand_pos) in bm25_order.iter().enumerate() {
                    bm25_rank[cand_pos] = pos + 1;
                }

                (0..n)
                    .map(|pos| {
                        let mut rrf = 0.0;
                        if vec_rank[pos] != 0 {
                            rrf += vector_weight / (RRF_K + vec_rank[pos] as f64);
                        }
                        if bm25_rank[pos] != 0 {
                            rrf += bm25_weight / (RRF_K + bm25_rank[pos] as f64);
                        }
                        (pos, rrf, vector_scores[pos], bm25_scores[pos])
                    })
                    .collect()
            }
        };

        ranked.sort_by(|a, b| b.1.total_cmp(&a.1));
        if let Some(lambda) = mmr_lambda {
            ranked.sort_by(|a, b| {
                b.1.total_cmp(&a.1).then_with(|| {
                    self.chunks[candidates[a.0]]
                        .chunk_id
                        .cmp(&self.chunks[candidates[b.0]].chunk_id)
                })
            });
            let pool_size = k.saturating_mul(4).max(k).min(50);
            ranked.truncate(pool_size);
            return Ok(mmr_rerank(&ranked, &self.chunks, &candidates, k, lambda));
        }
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

    fn rebuild_bm25_stats(&mut self) {
        self.tenant_stats.clear();
        for chunk in &self.chunks {
            let stats = self
                .tenant_stats
                .entry(chunk.tenant_id.clone())
                .or_default();
            stats.chunk_count += 1;
            stats.avg_doc_len += chunk.token_len as f64;
            for term in chunk.term_freqs.keys() {
                *stats.doc_freqs.entry(term.clone()).or_insert(0) += 1;
            }
        }
        for stats in self.tenant_stats.values_mut() {
            stats.avg_doc_len = if stats.chunk_count == 0 {
                0.0
            } else {
                stats.avg_doc_len / stats.chunk_count as f64
            };
        }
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
        let file = fs::File::create(&tmp_path)
            .map_err(|e| IndexError::Persistence(format!("Failed writing temp snapshot: {e}")))?;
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

fn mmr_rerank(
    pool: &[(usize, f64, f64, f64)],
    chunks: &[StoredChunk],
    candidates: &[usize],
    k: usize,
    lambda: f64,
) -> Vec<SearchHit> {
    if pool.is_empty() || k == 0 {
        return Vec::new();
    }
    let mut min_score = f64::INFINITY;
    let mut max_score = f64::NEG_INFINITY;
    for &(_, score, _, _) in pool {
        if score < min_score {
            min_score = score;
        }
        if score > max_score {
            max_score = score;
        }
    }
    let span = max_score - min_score;
    let relevance: Vec<f64> = pool
        .iter()
        .map(|&(_, score, _, _)| {
            if span == 0.0 {
                1.0
            } else {
                (score - min_score) / span
            }
        })
        .collect();

    let mut selected: Vec<usize> = Vec::with_capacity(k.min(pool.len()));
    let mut first_idx = 0usize;
    for idx in 1..pool.len() {
        if relevance[idx] > relevance[first_idx] {
            first_idx = idx;
        }
    }
    selected.push(first_idx);
    let mut remaining: Vec<usize> = (0..pool.len()).filter(|&idx| idx != first_idx).collect();

    while selected.len() < k && !remaining.is_empty() {
        let mut chosen: Option<usize> = None;
        let mut best_objective = f64::NEG_INFINITY;
        for &candidate_idx in &remaining {
            let candidate = &chunks[candidates[pool[candidate_idx].0]];
            let mut max_similarity = 0.0f64;
            for &selected_idx in &selected {
                let selected_chunk = &chunks[candidates[pool[selected_idx].0]];
                let similarity = cosine_similarity(
                    &candidate.vector,
                    candidate.norm,
                    &selected_chunk.vector,
                    selected_chunk.norm,
                )
                .clamp(0.0, 1.0);
                if similarity > max_similarity {
                    max_similarity = similarity;
                }
            }
            let objective = lambda * relevance[candidate_idx] - (1.0 - lambda) * max_similarity;
            if chosen.is_none() || objective > best_objective {
                best_objective = objective;
                chosen = Some(candidate_idx);
            }
        }
        let chosen = chosen.expect("remaining is non-empty");
        selected.push(chosen);
        remaining.retain(|&idx| idx != chosen);
    }

    selected
        .into_iter()
        .map(|pool_idx| {
            let (cand_pos, score, vector_score, bm25_score) = pool[pool_idx];
            let c = &chunks[candidates[cand_pos]];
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
        .collect()
}

fn temp_path_for(path: &Path) -> PathBuf {
    let mut os = path.as_os_str().to_os_string();
    os.push(".tmp");
    PathBuf::from(os)
}

fn score_bm25_for(chunk: &StoredChunk, query_terms: &[(&str, f64)], avg_doc_len: f64) -> f64 {
    if query_terms.is_empty() || chunk.token_len == 0 || avg_doc_len <= 0.0 {
        return 0.0;
    }
    let dl = chunk.token_len as f64;
    let mut score = 0.0;
    for &(term, idf) in query_terms {
        let tf = match chunk.term_freqs.get(term) {
            Some(&count) if count > 0 => count as f64,
            _ => continue,
        };
        let denom = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (dl / avg_doc_len));
        score += idf * ((tf * (BM25_K1 + 1.0)) / denom);
    }
    score
}

fn build_stored_chunk(
    tenant_id: String,
    doc_id: String,
    filename: String,
    metadata: HashMap<String, String>,
    input: IndexChunkInput,
) -> StoredChunk {
    let norm = l2_norm(&input.vector);
    let (term_freqs, token_len) = compute_term_freqs(&input.text);
    StoredChunk {
        tenant_id,
        chunk_id: input.chunk_id,
        doc_id,
        filename,
        index: input.index,
        text: input.text,
        vector: input.vector,
        metadata,
        norm,
        term_freqs,
        token_len,
    }
}

fn l2_norm(v: &[f32]) -> f64 {
    v.iter()
        .map(|&x| (x as f64) * (x as f64))
        .sum::<f64>()
        .sqrt()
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
    use crate::models::{IndexRequest, RerankMode, SearchMode, SearchRequest};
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
        idx.upsert_document(IndexRequest {
            doc_id: "d1".into(),
            filename: "rust.md".into(),
            dim: 2,
            chunks: vec![
                sample_chunk(
                    "c1",
                    0,
                    "Rust builds fast vector search with BM25",
                    vec![1.0, 0.0],
                ),
                sample_chunk(
                    "c2",
                    1,
                    "Java orchestrates REST APIs and metadata",
                    vec![0.0, 1.0],
                ),
            ],
            ..Default::default()
        })
        .unwrap();

        let vec_hits = idx
            .search(&SearchRequest {
                query_text: "vector".into(),
                query_vector: Some(vec![0.95, 0.05]),
                top_k: Some(2),
                mode: SearchMode::Vector,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(vec_hits[0].chunk_id, "c1");
        assert!(vec_hits[0].vector_score > 0.99);

        let bm25_hits = idx
            .search(&SearchRequest {
                query_text: "Java metadata".into(),
                top_k: Some(2),
                mode: SearchMode::Bm25,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(bm25_hits.len(), 1);
        assert_eq!(bm25_hits[0].chunk_id, "c2");

        let hybrid_hits = idx
            .search(&SearchRequest {
                query_text: "Rust BM25".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(2),
                mode: SearchMode::Hybrid,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(hybrid_hits[0].chunk_id, "c1");
    }

    #[test]
    fn zero_vector_returns_zero_without_nan_and_mismatch_returns_error() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "d1".into(),
            filename: "a.txt".into(),
            dim: 2,
            chunks: vec![sample_chunk("c1", 0, "hello world", vec![0.0, 0.0])],
            ..Default::default()
        })
        .unwrap();

        let hits = idx
            .search(&SearchRequest {
                query_text: "hello".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(5),
                mode: SearchMode::Vector,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(hits[0].vector_score, 0.0);
        assert!(!hits[0].score.is_nan());

        let mismatch = idx.upsert_document(IndexRequest {
            doc_id: "d2".into(),
            filename: "b.txt".into(),
            dim: 3,
            chunks: vec![sample_chunk("c2", 0, "other", vec![1.0, 0.0, 0.0])],
            ..Default::default()
        });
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
            idx.upsert_document(IndexRequest {
                doc_id: "d1".into(),
                filename: "persisted.md".into(),
                dim: 2,
                chunks: vec![sample_chunk(
                    "c1",
                    0,
                    "Persistence to disk in Rust",
                    vec![0.6, 0.8],
                )],
                ..Default::default()
            })
            .unwrap();
        }

        let reloaded = HybridIndex::new(Some(path)).unwrap();
        assert_eq!(reloaded.document_count(), 1);
        assert_eq!(reloaded.chunk_count(), 1);
        assert_eq!(reloaded.embedding_dim(), Some(2));

        let hits = reloaded
            .search(&SearchRequest {
                query_text: "persistence".into(),
                top_k: Some(3),
                mode: SearchMode::Bm25,
                ..Default::default()
            })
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
            tenant_stats: HashMap::new(),
            storage_path: Some(blocking_dir),
        };

        let res = idx.upsert_document(IndexRequest {
            doc_id: "d1".into(),
            filename: "fail.md".into(),
            dim: 2,
            chunks: vec![sample_chunk(
                "c1",
                0,
                "Should not remain in memory",
                vec![1.0, 0.0],
            )],
            ..Default::default()
        });
        assert!(matches!(res, Err(IndexError::Persistence(_))));
        assert_eq!(idx.chunk_count(), 0);
        assert_eq!(idx.embedding_dim(), None);
    }

    #[test]
    fn same_doc_id_in_different_tenants_is_isolated() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            tenant_id: "default".into(),
            doc_id: "dup".into(),
            filename: "default.md".into(),
            dim: 2,
            chunks: vec![sample_chunk(
                "dc",
                0,
                "default tenant apples",
                vec![1.0, 0.0],
            )],
            ..Default::default()
        })
        .unwrap();
        idx.upsert_document(IndexRequest {
            tenant_id: "tenant-a".into(),
            doc_id: "dup".into(),
            filename: "a.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("ac", 0, "tenant a oranges", vec![0.0, 1.0])],
            ..Default::default()
        })
        .unwrap();

        assert_eq!(idx.document_count(), 2);
        assert_eq!(idx.chunk_count(), 2);

        let default_hits = idx
            .search(&SearchRequest {
                tenant_id: "default".into(),
                query_text: "apples oranges".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(5),
                mode: SearchMode::Hybrid,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(default_hits.len(), 1);
        assert_eq!(default_hits[0].chunk_id, "dc");

        let a_hits = idx
            .search(&SearchRequest {
                tenant_id: "tenant-a".into(),
                query_text: "apples oranges".into(),
                query_vector: Some(vec![0.0, 1.0]),
                top_k: Some(5),
                mode: SearchMode::Hybrid,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(a_hits.len(), 1);
        assert_eq!(a_hits[0].chunk_id, "ac");

        // Empty tenant sees nothing.
        let b_hits = idx
            .search(&SearchRequest {
                tenant_id: "tenant-b".into(),
                query_text: "apples".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(5),
                mode: SearchMode::Hybrid,
                ..Default::default()
            })
            .unwrap();
        assert!(b_hits.is_empty());

        // Delete in tenant-a leaves default intact.
        assert_eq!(idx.delete_document("tenant-a", "dup").unwrap(), 1);
        assert_eq!(idx.document_count(), 1);
        assert_eq!(idx.chunk_count(), 1);
        let after = idx
            .search(&SearchRequest {
                tenant_id: "default".into(),
                query_text: "apples".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(5),
                mode: SearchMode::Hybrid,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(after.len(), 1);
        assert_eq!(after[0].chunk_id, "dc");

        assert_eq!(idx.delete_document("default", "dup").unwrap(), 1);
        assert_eq!(idx.document_count(), 0);
    }

    #[test]
    fn legacy_snapshot_without_tenant_id_loads_as_default() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("index.json");
        fs::write(
            &path,
            r#"{"embedding_dim":2,"chunks":[{"chunk_id":"c1","doc_id":"old","filename":"old.md","index":0,"text":"legacy rug textile","vector":[1.0,0.0]}]}"#,
        )
        .unwrap();

        let idx = HybridIndex::new(Some(path)).unwrap();
        assert_eq!(idx.document_count(), 1);
        let hits = idx
            .search(&SearchRequest {
                query_text: "legacy textile".into(),
                top_k: Some(3),
                mode: SearchMode::Bm25,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].doc_id, "old");

        let a_hits = idx
            .search(&SearchRequest {
                tenant_id: "tenant-a".into(),
                query_text: "legacy textile".into(),
                top_k: Some(3),
                mode: SearchMode::Bm25,
                ..Default::default()
            })
            .unwrap();
        assert!(a_hits.is_empty());
    }

    #[test]
    fn bm25_stats_are_per_tenant() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            tenant_id: "tenant-b".into(),
            doc_id: "shared".into(),
            filename: "b.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("bc", 0, "alpha beta gamma", vec![1.0, 0.0])],
            ..Default::default()
        })
        .unwrap();
        let before = idx
            .search(&SearchRequest {
                tenant_id: "tenant-b".into(),
                query_text: "alpha".into(),
                top_k: Some(5),
                mode: SearchMode::Bm25,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(before.len(), 1);
        let score_before = before[0].bm25_score;
        assert!(score_before > 0.0);

        // Flood tenant-a with documents containing alpha; tenant-b scores must not move.
        for i in 0..8 {
            idx.upsert_document(IndexRequest {
                tenant_id: "tenant-a".into(),
                doc_id: format!("a{i}"),
                filename: "a.md".into(),
                dim: 2,
                chunks: vec![sample_chunk(
                    &format!("ac{i}"),
                    0,
                    "alpha alpha alpha delta epsilon zeta eta theta",
                    vec![0.0, 1.0],
                )],
                ..Default::default()
            })
            .unwrap();
        }

        let after = idx
            .search(&SearchRequest {
                tenant_id: "tenant-b".into(),
                query_text: "alpha".into(),
                top_k: Some(5),
                mode: SearchMode::Bm25,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(after.len(), 1);
        assert_eq!(after[0].chunk_id, "bc");
        assert!(
            (after[0].bm25_score - score_before).abs() < 1e-12,
            "tenant-b BM25 score changed due to tenant-a documents: {} vs {score_before}",
            after[0].bm25_score
        );
    }

    #[test]
    fn invalid_tenant_id_is_rejected_on_index_search_and_delete() {
        let mut idx = HybridIndex::new(None).unwrap();
        for bad in ["Bad Tenant", "-leading", "UPPER", "", "a b"] {
            let upsert = idx.upsert_document(IndexRequest {
                tenant_id: bad.into(),
                doc_id: "d1".into(),
                filename: "a.md".into(),
                dim: 2,
                chunks: vec![sample_chunk("c1", 0, "text", vec![1.0, 0.0])],
                ..Default::default()
            });
            assert_eq!(
                upsert,
                Err(IndexError::BadRequest("Invalid tenant_id.".into())),
                "upsert tenant={bad:?}"
            );

            let search = idx.search(&SearchRequest {
                tenant_id: bad.into(),
                query_text: "x".into(),
                mode: SearchMode::Bm25,
                ..Default::default()
            });
            assert!(
                matches!(search, Err(IndexError::BadRequest(ref m)) if m == "Invalid tenant_id."),
                "search tenant={bad:?}"
            );

            assert_eq!(
                idx.delete_document(bad, "d1"),
                Err(IndexError::BadRequest("Invalid tenant_id.".into())),
                "delete tenant={bad:?}"
            );
        }
        assert_eq!(idx.chunk_count(), 0);
    }

    #[test]
    fn dimension_mismatch_across_tenants_still_conflicts() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            tenant_id: "tenant-a".into(),
            doc_id: "d1".into(),
            filename: "a.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("c1", 0, "text", vec![1.0, 0.0])],
            ..Default::default()
        })
        .unwrap();
        let err = idx.upsert_document(IndexRequest {
            tenant_id: "tenant-b".into(),
            doc_id: "d2".into(),
            filename: "b.md".into(),
            dim: 3,
            chunks: vec![sample_chunk("c2", 0, "other", vec![1.0, 0.0, 0.0])],
            ..Default::default()
        });
        assert_eq!(
            err,
            Err(IndexError::DimensionMismatch {
                expected: 2,
                got: 3
            })
        );
    }

    fn search_vector_with_filters(
        idx: &HybridIndex,
        tenant_id: &str,
        filters: Option<HashMap<String, String>>,
    ) -> Vec<SearchHit> {
        idx.search(&SearchRequest {
            tenant_id: tenant_id.into(),
            query_text: "alpha".into(),
            query_vector: Some(vec![1.0, 0.0]),
            top_k: Some(10),
            mode: SearchMode::Vector,
            metadata_filters: filters,
            ..Default::default()
        })
        .unwrap()
    }

    fn metadata_map(pairs: &[(&str, &str)]) -> HashMap<String, String> {
        pairs
            .iter()
            .map(|(key, value)| (key.to_string(), value.to_string()))
            .collect()
    }

    #[test]
    fn metadata_persists_across_snapshot_reload_for_every_chunk() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("index.json");
        {
            let mut idx = HybridIndex::new(Some(path.clone())).unwrap();
            idx.upsert_document(IndexRequest {
                doc_id: "meta-doc".into(),
                filename: "meta.md".into(),
                dim: 2,
                chunks: vec![
                    sample_chunk("c1", 0, "alpha one", vec![1.0, 0.0]),
                    sample_chunk("c2", 1, "alpha two", vec![0.0, 1.0]),
                ],
                metadata: metadata_map(&[("source", "faq"), ("tag", "warranty")]),
                ..Default::default()
            })
            .unwrap();
        }

        let reloaded = HybridIndex::new(Some(path)).unwrap();
        let hits = search_vector_with_filters(
            &reloaded,
            "default",
            Some(metadata_map(&[("source", "faq")])),
        );
        assert_eq!(hits.len(), 2);
        assert!(hits.iter().any(|hit| hit.chunk_id == "c1"));
        assert!(hits.iter().any(|hit| hit.chunk_id == "c2"));

        let and_hits = search_vector_with_filters(
            &reloaded,
            "default",
            Some(metadata_map(&[("source", "faq"), ("tag", "warranty")])),
        );
        assert_eq!(and_hits.len(), 2);
    }

    #[test]
    fn legacy_snapshot_without_metadata_loads_as_empty_metadata() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("index.json");
        fs::write(
            &path,
            r#"{"embedding_dim":2,"chunks":[{"chunk_id":"c1","doc_id":"old","filename":"old.md","index":0,"text":"legacy metadata","vector":[1.0,0.0]}]}"#,
        )
        .unwrap();

        let idx = HybridIndex::new(Some(path)).unwrap();
        assert_eq!(search_vector_with_filters(&idx, "default", None).len(), 1);
        assert_eq!(
            search_vector_with_filters(&idx, "default", Some(HashMap::new())).len(),
            1
        );
        assert!(search_vector_with_filters(
            &idx,
            "default",
            Some(metadata_map(&[("source", "faq")]))
        )
        .is_empty());
    }

    #[test]
    fn metadata_filters_require_all_keys_and_exclude_missing_or_mismatched_metadata() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "doc-legal-gold".into(),
            filename: "a.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("c1", 0, "alpha one", vec![1.0, 0.0])],
            metadata: metadata_map(&[("dept", "legal"), ("tier", "gold")]),
            ..Default::default()
        })
        .unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "doc-legal".into(),
            filename: "b.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("c2", 0, "alpha two", vec![1.0, 0.0])],
            metadata: metadata_map(&[("dept", "legal")]),
            ..Default::default()
        })
        .unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "doc-plain".into(),
            filename: "c.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("c3", 0, "alpha three", vec![1.0, 0.0])],
            ..Default::default()
        })
        .unwrap();

        let all_none: Vec<String> = search_vector_with_filters(&idx, "default", None)
            .into_iter()
            .map(|hit| hit.chunk_id)
            .collect();
        let all_empty: Vec<String> =
            search_vector_with_filters(&idx, "default", Some(HashMap::new()))
                .into_iter()
                .map(|hit| hit.chunk_id)
                .collect();
        assert_eq!(all_none.len(), 3);
        assert_eq!(all_none, all_empty);

        let legal: Vec<String> =
            search_vector_with_filters(&idx, "default", Some(metadata_map(&[("dept", "legal")])))
                .into_iter()
                .map(|hit| hit.chunk_id)
                .collect();
        assert_eq!(legal.len(), 2);
        assert!(legal.contains(&"c1".to_string()));
        assert!(legal.contains(&"c2".to_string()));
        assert!(!legal.contains(&"c3".to_string()));

        let legal_gold = search_vector_with_filters(
            &idx,
            "default",
            Some(metadata_map(&[("dept", "legal"), ("tier", "gold")])),
        );
        assert_eq!(legal_gold.len(), 1);
        assert_eq!(legal_gold[0].chunk_id, "c1");

        assert!(search_vector_with_filters(
            &idx,
            "default",
            Some(metadata_map(&[("dept", "legal"), ("tier", "silver")])),
        )
        .is_empty());
        assert!(search_vector_with_filters(
            &idx,
            "default",
            Some(metadata_map(&[("missing", "x")])),
        )
        .is_empty());
        assert!(search_vector_with_filters(
            &idx,
            "default",
            Some(metadata_map(&[("dept", "LEGAL")])),
        )
        .is_empty());
    }

    #[test]
    fn metadata_filters_isolate_same_doc_id_across_tenants_and_follow_replace() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            tenant_id: "tenant-a".into(),
            doc_id: "same".into(),
            filename: "a.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("ca", 0, "alpha a", vec![1.0, 0.0])],
            metadata: metadata_map(&[("source", "a")]),
            ..Default::default()
        })
        .unwrap();
        idx.upsert_document(IndexRequest {
            tenant_id: "tenant-b".into(),
            doc_id: "same".into(),
            filename: "b.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("cb", 0, "alpha b", vec![1.0, 0.0])],
            metadata: metadata_map(&[("source", "b")]),
            ..Default::default()
        })
        .unwrap();

        let a_source_a =
            search_vector_with_filters(&idx, "tenant-a", Some(metadata_map(&[("source", "a")])));
        assert_eq!(a_source_a.len(), 1);
        assert_eq!(a_source_a[0].chunk_id, "ca");
        assert!(search_vector_with_filters(
            &idx,
            "tenant-a",
            Some(metadata_map(&[("source", "b")])),
        )
        .is_empty());

        let b_source_b =
            search_vector_with_filters(&idx, "tenant-b", Some(metadata_map(&[("source", "b")])));
        assert_eq!(b_source_b.len(), 1);
        assert_eq!(b_source_b[0].chunk_id, "cb");
        assert!(search_vector_with_filters(
            &idx,
            "tenant-b",
            Some(metadata_map(&[("source", "a")])),
        )
        .is_empty());

        idx.upsert_document(IndexRequest {
            tenant_id: "tenant-a".into(),
            doc_id: "same".into(),
            filename: "a.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("ca2", 0, "alpha replaced", vec![1.0, 0.0])],
            metadata: metadata_map(&[("source", "new")]),
            ..Default::default()
        })
        .unwrap();
        assert!(search_vector_with_filters(
            &idx,
            "tenant-a",
            Some(metadata_map(&[("source", "a")])),
        )
        .is_empty());
        let replaced =
            search_vector_with_filters(&idx, "tenant-a", Some(metadata_map(&[("source", "new")])));
        assert_eq!(replaced.len(), 1);
        assert_eq!(replaced[0].chunk_id, "ca2");
        let b_still =
            search_vector_with_filters(&idx, "tenant-b", Some(metadata_map(&[("source", "b")])));
        assert_eq!(b_still.len(), 1);
        assert_eq!(b_still[0].chunk_id, "cb");
    }

    fn metadata_at_serialized_size(target_bytes: usize) -> HashMap<String, String> {
        let mut metadata = HashMap::new();
        let key_len = 3;
        let entry_count = 16;
        let base = 2 + (entry_count - 1) + entry_count * (key_len + 5);
        let other_value_len = 247;
        let last_value_len = target_bytes - base - (entry_count - 1) * other_value_len;
        for i in 0..(entry_count - 1) {
            metadata.insert(format!("k{i:02}"), "a".repeat(other_value_len));
        }
        metadata.insert(
            format!("k{:02}", entry_count - 1),
            "a".repeat(last_value_len),
        );
        metadata
    }

    #[test]
    fn metadata_fields_have_serde_defaults_and_validate_limits() {
        let req: IndexRequest =
            serde_json::from_str(r#"{"doc_id":"d","filename":"f","dim":2,"chunks":[]}"#).unwrap();
        assert!(req.metadata.is_empty());
        let req: SearchRequest = serde_json::from_str(r#"{"query_text":"q"}"#).unwrap();
        assert_eq!(req.metadata_filters, None);
        let req: SearchRequest =
            serde_json::from_str(r#"{"query_text":"q","metadata_filters":null}"#).unwrap();
        assert_eq!(req.metadata_filters, None);
        let req: SearchRequest =
            serde_json::from_str(r#"{"query_text":"q","metadata_filters":{"a":"b"}}"#).unwrap();
        assert_eq!(
            req.metadata_filters
                .as_ref()
                .and_then(|filters| filters.get("a"))
                .map(String::as_str),
            Some("b")
        );
        assert!(IndexRequest::default().metadata.is_empty());
        assert!(SearchRequest::default().metadata_filters.is_none());

        let mut idx = HybridIndex::new(None).unwrap();
        let mut too_many = HashMap::new();
        for i in 0..33 {
            too_many.insert(format!("k{i}"), "v".to_string());
        }
        let long_value = "a".repeat(257);
        let mut invalid_metadata = vec![
            too_many,
            metadata_map(&[("bad key", "v")]),
            metadata_map(&[("k", long_value.as_str())]),
            metadata_map(&[("k", "a\u{0001}b")]),
            metadata_at_serialized_size(4097),
        ];
        for metadata in invalid_metadata.drain(..) {
            let result = idx.upsert_document(IndexRequest {
                doc_id: "d".into(),
                filename: "f.md".into(),
                dim: 2,
                chunks: vec![sample_chunk("c1", 0, "alpha", vec![1.0, 0.0])],
                metadata,
                ..Default::default()
            });
            assert!(
                matches!(result, Err(IndexError::BadRequest(_))),
                "expected BadRequest, got {result:?}"
            );
        }
        assert_eq!(idx.chunk_count(), 0);

        let at_limit = metadata_at_serialized_size(4096);
        assert_eq!(serde_json::to_string(&at_limit).unwrap().len(), 4096);
        idx.upsert_document(IndexRequest {
            doc_id: "d".into(),
            filename: "f.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("c1", 0, "alpha", vec![1.0, 0.0])],
            metadata: at_limit.clone(),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(
            search_vector_with_filters(&idx, "default", Some(at_limit)).len(),
            1
        );

        let invalid_filter = idx.search(&SearchRequest {
            query_text: "alpha".into(),
            mode: SearchMode::Bm25,
            metadata_filters: Some(metadata_map(&[("bad key", "v")])),
            ..Default::default()
        });
        assert!(matches!(invalid_filter, Err(IndexError::BadRequest(_))));
    }

    fn ranking_fixture() -> HybridIndex {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "vec".into(),
            filename: "vec.md".into(),
            dim: 2,
            chunks: vec![sample_chunk("c_vec", 0, "zeta omega", vec![1.0, 0.0])],
            ..Default::default()
        })
        .unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "lex".into(),
            filename: "lex.md".into(),
            dim: 2,
            chunks: vec![sample_chunk(
                "c_lex",
                0,
                "alpha alpha alpha",
                vec![0.0, 1.0],
            )],
            ..Default::default()
        })
        .unwrap();
        idx
    }

    fn hybrid_hits(
        idx: &HybridIndex,
        query_text: &str,
        query_vector: Vec<f32>,
        vector_weight: Option<f64>,
        bm25_weight: Option<f64>,
    ) -> Vec<SearchHit> {
        idx.search(&SearchRequest {
            query_text: query_text.into(),
            query_vector: Some(query_vector),
            top_k: Some(10),
            mode: SearchMode::Hybrid,
            vector_weight,
            bm25_weight,
            ..Default::default()
        })
        .unwrap()
    }

    fn assert_same_ranking(a: &[SearchHit], b: &[SearchHit]) {
        assert_eq!(a.len(), b.len());
        for (left, right) in a.iter().zip(b.iter()) {
            assert_eq!(left.chunk_id, right.chunk_id);
            assert_eq!(left.score.to_bits(), right.score.to_bits());
        }
    }

    #[test]
    fn default_hybrid_weights_match_explicit_one_one_and_keep_ranking() {
        let idx = ranking_fixture();
        let default_hits = hybrid_hits(&idx, "alpha", vec![1.0, 0.0], None, None);
        let explicit_hits = hybrid_hits(&idx, "alpha", vec![1.0, 0.0], Some(1.0), Some(1.0));
        assert_eq!(default_hits.len(), 2);
        assert_eq!(default_hits[0].chunk_id, "c_lex");
        assert_same_ranking(&default_hits, &explicit_hits);
        let expected_lex = 1.0 / (RRF_K + 2.0) + 1.0 / (RRF_K + 1.0);
        assert!((default_hits[0].score - expected_lex).abs() < 1e-12);
    }

    #[test]
    fn weighted_hybrid_rrf_moves_preferred_ranker_above_other() {
        let idx = ranking_fixture();
        let default_hits = hybrid_hits(&idx, "alpha", vec![1.0, 0.0], None, None);
        assert_eq!(default_hits[0].chunk_id, "c_lex");

        let vector_heavy = hybrid_hits(&idx, "alpha", vec![1.0, 0.0], Some(100.0), Some(1.0));
        assert_eq!(vector_heavy[0].chunk_id, "c_vec");
        assert!((vector_heavy[0].score - 100.0 / (RRF_K + 1.0)).abs() < 1e-12);

        let bm25_heavy = hybrid_hits(&idx, "alpha", vec![1.0, 0.0], Some(1.0), Some(100.0));
        assert_eq!(bm25_heavy[0].chunk_id, "c_lex");
        let expected_lex = 1.0 / (RRF_K + 2.0) + 100.0 / (RRF_K + 1.0);
        assert!((bm25_heavy[0].score - expected_lex).abs() < 1e-12);
    }

    #[test]
    fn zero_vector_weight_uses_only_bm25_rrf_contribution_in_hybrid_union() {
        let mut idx = HybridIndex::new(None).unwrap();
        for (doc_id, chunk_id, text, vector) in [
            ("a", "c_a", "alpha alpha", vec![1.0, 0.0]),
            ("b", "c_b", "alpha beta", vec![0.0, 1.0]),
            ("z", "c_z", "zzz", vec![0.5, 0.5]),
        ] {
            idx.upsert_document(IndexRequest {
                doc_id: doc_id.into(),
                filename: format!("{doc_id}.md"),
                dim: 2,
                chunks: vec![sample_chunk(chunk_id, 0, text, vector)],
                ..Default::default()
            })
            .unwrap();
        }

        let hits = hybrid_hits(&idx, "alpha", vec![1.0, 0.0], Some(0.0), Some(2.5));
        assert_eq!(hits.len(), 3);
        let c_a = hits.iter().find(|h| h.chunk_id == "c_a").unwrap();
        let c_b = hits.iter().find(|h| h.chunk_id == "c_b").unwrap();
        let c_z = hits.iter().find(|h| h.chunk_id == "c_z").unwrap();
        assert_eq!(hits[0].chunk_id, "c_a");
        assert!((c_a.score - 2.5 / (RRF_K + 1.0)).abs() < 1e-12);
        assert!((c_b.score - 2.5 / (RRF_K + 2.0)).abs() < 1e-12);
        assert_eq!(c_z.score, 0.0);
    }

    #[test]
    fn weights_are_ignored_in_vector_and_bm25_modes() {
        let idx = ranking_fixture();
        let vector_default = idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(10),
                mode: SearchMode::Vector,
                ..Default::default()
            })
            .unwrap();
        let vector_weighted = idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(10),
                mode: SearchMode::Vector,
                vector_weight: Some(100.0),
                bm25_weight: Some(0.0),
                ..Default::default()
            })
            .unwrap();
        assert_same_ranking(&vector_default, &vector_weighted);

        let bm25_default = idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                top_k: Some(10),
                mode: SearchMode::Bm25,
                ..Default::default()
            })
            .unwrap();
        let bm25_weighted = idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                top_k: Some(10),
                mode: SearchMode::Bm25,
                vector_weight: Some(0.0),
                bm25_weight: Some(100.0),
                ..Default::default()
            })
            .unwrap();
        assert_same_ranking(&bm25_default, &bm25_weighted);
    }

    #[test]
    fn invalid_weights_are_rejected_and_boundaries_are_accepted() {
        let idx = ranking_fixture();
        let invalid = [
            (Some(-0.1), None),
            (None, Some(-0.1)),
            (Some(100.01), None),
            (None, Some(100.01)),
            (Some(0.0), Some(0.0)),
            (Some(f64::NAN), None),
            (Some(f64::INFINITY), None),
            (None, Some(f64::NEG_INFINITY)),
        ];
        for (vector_weight, bm25_weight) in invalid {
            let result = idx.search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(5),
                mode: SearchMode::Hybrid,
                vector_weight,
                bm25_weight,
                ..Default::default()
            });
            assert!(
                matches!(result, Err(IndexError::BadRequest(ref m)) if m.contains("vector_weight")),
                "weights ({vector_weight:?}, {bm25_weight:?}) should be rejected, got {result:?}"
            );
        }
        for (vector_weight, bm25_weight) in [
            (Some(0.0), None),
            (Some(0.0), Some(100.0)),
            (Some(100.0), Some(100.0)),
            (Some(100.0), None),
        ] {
            let result = idx.search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(5),
                mode: SearchMode::Hybrid,
                vector_weight,
                bm25_weight,
                ..Default::default()
            });
            assert!(
                result.is_ok(),
                "weights ({vector_weight:?}, {bm25_weight:?}) should be accepted"
            );
        }
    }

    #[test]
    fn weight_fields_have_serde_defaults_for_missing_and_null() {
        let req: SearchRequest = serde_json::from_str(r#"{"query_text":"q"}"#).unwrap();
        assert_eq!(req.vector_weight, None);
        assert_eq!(req.bm25_weight, None);
        let req: SearchRequest =
            serde_json::from_str(r#"{"query_text":"q","vector_weight":null,"bm25_weight":1.5}"#)
                .unwrap();
        assert_eq!(req.vector_weight, None);
        assert_eq!(req.bm25_weight, Some(1.5));
        let req: SearchRequest =
            serde_json::from_str(r#"{"query_text":"q","vector_weight":0,"bm25_weight":0}"#)
                .unwrap();
        assert_eq!(req.vector_weight, Some(0.0));
        assert_eq!(req.bm25_weight, Some(0.0));
        let defaults = SearchRequest::default();
        assert_eq!(defaults.vector_weight, None);
        assert_eq!(defaults.bm25_weight, None);
    }

    #[test]
    fn rerank_off_variants_match_existing_stable_ranking_and_scores() {
        let idx = ranking_fixture();
        let base = SearchRequest {
            query_text: "alpha".into(),
            query_vector: Some(vec![1.0, 0.0]),
            top_k: Some(10),
            mode: SearchMode::Hybrid,
            ..Default::default()
        };
        let default_hits = idx.search(&base).unwrap();
        let explicit_off = idx
            .search(&SearchRequest {
                rerank: Some(RerankMode::Off),
                ..base.clone()
            })
            .unwrap();
        assert_eq!(default_hits[0].chunk_id, "c_lex");
        assert_same_ranking(&default_hits, &explicit_off);
    }

    #[test]
    fn rerank_off_keeps_candidate_order_for_score_ties_while_mmr_sorts_by_chunk_id() {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "ties".into(),
            filename: "ties.md".into(),
            dim: 2,
            chunks: vec![
                sample_chunk("c_b", 0, "same", vec![1.0, 0.0]),
                sample_chunk("c_a", 1, "same", vec![1.0, 0.0]),
            ],
            ..Default::default()
        })
        .unwrap();
        let base = SearchRequest {
            query_text: "same".into(),
            query_vector: Some(vec![1.0, 0.0]),
            top_k: Some(2),
            mode: SearchMode::Vector,
            ..Default::default()
        };

        let off_none: Vec<String> = idx
            .search(&base)
            .unwrap()
            .into_iter()
            .map(|hit| hit.chunk_id)
            .collect();
        assert_eq!(off_none, vec!["c_b", "c_a"]);

        let off_some: Vec<String> = idx
            .search(&SearchRequest {
                rerank: Some(RerankMode::Off),
                ..base.clone()
            })
            .unwrap()
            .into_iter()
            .map(|hit| hit.chunk_id)
            .collect();
        assert_eq!(off_some, vec!["c_b", "c_a"]);

        let mmr_hits = idx
            .search(&SearchRequest {
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(1.0),
                ..base
            })
            .unwrap();
        let mmr_ids: Vec<String> = mmr_hits.into_iter().map(|hit| hit.chunk_id).collect();
        assert_eq!(mmr_ids, vec!["c_a", "c_b"]);
    }

    #[test]
    fn mmr_lambda_one_is_pure_relevance_and_preserves_original_score_fields() {
        let idx = ranking_fixture();
        let base = SearchRequest {
            query_text: "alpha".into(),
            query_vector: Some(vec![1.0, 0.0]),
            top_k: Some(2),
            mode: SearchMode::Hybrid,
            ..Default::default()
        };
        let off_hits = idx.search(&base).unwrap();
        let mmr_hits = idx
            .search(&SearchRequest {
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(1.0),
                ..base
            })
            .unwrap();
        let mmr_ids: Vec<&str> = mmr_hits.iter().map(|hit| hit.chunk_id.as_str()).collect();
        assert_eq!(mmr_ids, vec!["c_lex", "c_vec"]);
        for off in &off_hits {
            let mmr = mmr_hits
                .iter()
                .find(|hit| hit.chunk_id == off.chunk_id)
                .unwrap();
            assert_eq!(mmr.score.to_bits(), off.score.to_bits());
            assert_eq!(mmr.vector_score.to_bits(), off.vector_score.to_bits());
            assert_eq!(mmr.bm25_score.to_bits(), off.bm25_score.to_bits());
            assert_eq!(mmr.doc_id, off.doc_id);
            assert_eq!(mmr.filename, off.filename);
            assert_eq!(mmr.index, off.index);
            assert_eq!(mmr.text, off.text);
        }
    }

    fn diverse_fixture() -> HybridIndex {
        let mut idx = HybridIndex::new(None).unwrap();
        idx.upsert_document(IndexRequest {
            doc_id: "diverse".into(),
            filename: "diverse.md".into(),
            dim: 3,
            chunks: vec![
                sample_chunk("c1", 0, "one", vec![0.8, 0.6, 0.0]),
                sample_chunk("c2", 1, "two", vec![0.8, 0.6, 0.01]),
                sample_chunk("c3", 2, "three", vec![0.7, 0.0, 0.714]),
                sample_chunk("c4", 3, "four", vec![0.0, 0.0, 1.0]),
            ],
            ..Default::default()
        })
        .unwrap();
        idx
    }

    #[test]
    fn mmr_promotes_diverse_chunk_for_lambda_07_and_00() {
        let idx = diverse_fixture();
        let base = SearchRequest {
            query_text: "one".into(),
            query_vector: Some(vec![1.0, 0.0, 0.0]),
            top_k: Some(4),
            mode: SearchMode::Vector,
            ..Default::default()
        };
        let off_ids: Vec<String> = idx
            .search(&base)
            .unwrap()
            .into_iter()
            .map(|hit| hit.chunk_id)
            .collect();
        assert_eq!(off_ids, vec!["c1", "c2", "c3", "c4"]);

        let mmr_07: Vec<String> = idx
            .search(&SearchRequest {
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(0.7),
                ..base.clone()
            })
            .unwrap()
            .into_iter()
            .map(|hit| hit.chunk_id)
            .collect();
        assert_eq!(mmr_07, vec!["c1", "c3", "c2", "c4"]);

        let mmr_00: Vec<String> = idx
            .search(&SearchRequest {
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(0.0),
                ..base.clone()
            })
            .unwrap()
            .into_iter()
            .map(|hit| hit.chunk_id)
            .collect();
        assert_eq!(mmr_00, vec!["c1", "c4", "c3", "c2"]);

        let mmr_default_lambda: Vec<String> = idx
            .search(&SearchRequest {
                rerank: Some(RerankMode::Mmr),
                ..base
            })
            .unwrap()
            .into_iter()
            .map(|hit| hit.chunk_id)
            .collect();
        assert_eq!(mmr_default_lambda, mmr_07);
    }

    #[test]
    fn mmr_pool_is_capped_at_50_and_top_k_has_distinct_hits() {
        let mut idx = HybridIndex::new(None).unwrap();
        let chunks: Vec<IndexChunkInput> = (0..60)
            .rev()
            .map(|i| {
                let vector = if i < 50 {
                    vec![1.0, 0.0]
                } else {
                    vec![0.0, 1.0]
                };
                sample_chunk(&format!("c{i:02}"), i, "alpha", vector)
            })
            .collect();
        idx.upsert_document(IndexRequest {
            doc_id: "many".into(),
            filename: "many.md".into(),
            dim: 2,
            chunks,
            ..Default::default()
        })
        .unwrap();

        let hits = idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(13),
                mode: SearchMode::Vector,
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(0.0),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(hits.len(), 13);
        let ids: Vec<&str> = hits.iter().map(|hit| hit.chunk_id.as_str()).collect();
        let expected: Vec<String> = (0..13).map(|i| format!("c{i:02}")).collect();
        assert_eq!(ids, expected.iter().map(String::as_str).collect::<Vec<_>>());
        let unique: HashSet<&str> = ids.iter().copied().collect();
        assert_eq!(unique.len(), 13);
        for hit in &hits {
            assert!(hit.score == 1.0);
        }
    }

    #[test]
    fn mmr_handles_empty_single_zero_vectors_and_negative_cosine_safely() {
        let empty_idx = HybridIndex::new(None).unwrap();
        let empty = empty_idx
            .search(&SearchRequest {
                query_text: "x".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(3),
                mode: SearchMode::Hybrid,
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(0.7),
                ..Default::default()
            })
            .unwrap();
        assert!(empty.is_empty());

        let mut single_idx = HybridIndex::new(None).unwrap();
        single_idx
            .upsert_document(IndexRequest {
                doc_id: "single".into(),
                filename: "single.md".into(),
                dim: 2,
                chunks: vec![sample_chunk("only", 0, "alpha", vec![0.5, 0.5])],
                ..Default::default()
            })
            .unwrap();
        let single_off = single_idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(3),
                mode: SearchMode::Vector,
                ..Default::default()
            })
            .unwrap();
        let single_mmr = single_idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(3),
                mode: SearchMode::Vector,
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(0.0),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(single_mmr.len(), 1);
        assert_eq!(single_mmr[0].chunk_id, "only");
        assert_eq!(single_mmr[0].score.to_bits(), single_off[0].score.to_bits());

        let mut zero_idx = HybridIndex::new(None).unwrap();
        zero_idx
            .upsert_document(IndexRequest {
                doc_id: "zero".into(),
                filename: "zero.md".into(),
                dim: 2,
                chunks: vec![
                    sample_chunk("z", 0, "alpha", vec![0.0, 0.0]),
                    sample_chunk("a", 1, "alpha", vec![0.0, 0.0]),
                ],
                ..Default::default()
            })
            .unwrap();
        let zero_hits = zero_idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(2),
                mode: SearchMode::Vector,
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(0.0),
                ..Default::default()
            })
            .unwrap();
        let zero_ids: Vec<&str> = zero_hits.iter().map(|hit| hit.chunk_id.as_str()).collect();
        assert_eq!(zero_ids, vec!["a", "z"]);
        for hit in &zero_hits {
            assert!(hit.score.is_finite());
            assert_eq!(hit.score, 0.0);
        }

        let mut neg_idx = HybridIndex::new(None).unwrap();
        neg_idx
            .upsert_document(IndexRequest {
                doc_id: "neg".into(),
                filename: "neg.md".into(),
                dim: 2,
                chunks: vec![
                    sample_chunk("pos", 0, "alpha", vec![1.0, 0.0]),
                    sample_chunk("zero", 1, "alpha", vec![0.0, 1.0]),
                    sample_chunk("neg", 2, "alpha", vec![-1.0, 0.0]),
                ],
                ..Default::default()
            })
            .unwrap();
        let neg_hits = neg_idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(3),
                mode: SearchMode::Vector,
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: Some(0.0),
                ..Default::default()
            })
            .unwrap();
        let neg_ids: Vec<&str> = neg_hits.iter().map(|hit| hit.chunk_id.as_str()).collect();
        assert_eq!(neg_ids, vec!["pos", "zero", "neg"]);
        assert_eq!(neg_hits[0].score, 1.0);
        assert_eq!(neg_hits[1].score, 0.0);
        assert_eq!(neg_hits[2].score, -1.0);
        for hit in &neg_hits {
            assert!(hit.score.is_finite());
        }
    }

    #[test]
    fn rerank_validation_rejects_invalid_combinations_and_accepts_valid() {
        let idx = ranking_fixture();
        let vector_request = |rerank: Option<RerankMode>, lambda: Option<f64>| SearchRequest {
            query_text: "alpha".into(),
            query_vector: Some(vec![1.0, 0.0]),
            top_k: Some(2),
            mode: SearchMode::Vector,
            rerank,
            rerank_lambda: lambda,
            ..Default::default()
        };

        let cases = [
            (None, Some(0.5), "rerank_lambda requires rerank=mmr"),
            (
                Some(RerankMode::Off),
                Some(0.5),
                "rerank_lambda requires rerank=mmr",
            ),
        ];
        for (rerank, lambda, expected) in cases {
            let err = idx.search(&vector_request(rerank, lambda)).unwrap_err();
            assert_eq!(err, IndexError::BadRequest(expected.into()));
        }

        for lambda in [None, Some(0.5)] {
            let err = idx
                .search(&SearchRequest {
                    query_text: "alpha".into(),
                    top_k: Some(2),
                    mode: SearchMode::Bm25,
                    rerank: Some(RerankMode::Mmr),
                    rerank_lambda: lambda,
                    ..Default::default()
                })
                .unwrap_err();
            assert_eq!(
                err,
                IndexError::BadRequest("rerank=mmr requires vector or hybrid mode".into())
            );
        }

        for bad_lambda in [-0.1, 1.1, f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
            let err = idx
                .search(&vector_request(Some(RerankMode::Mmr), Some(bad_lambda)))
                .unwrap_err();
            assert!(
                matches!(err, IndexError::BadRequest(ref m) if m.contains("rerank_lambda")),
                "lambda {bad_lambda} should be rejected, got {err:?}"
            );
        }

        assert!(idx
            .search(&vector_request(Some(RerankMode::Mmr), None))
            .is_ok());
        assert!(idx
            .search(&vector_request(Some(RerankMode::Mmr), Some(0.0)))
            .is_ok());
        assert!(idx
            .search(&vector_request(Some(RerankMode::Mmr), Some(1.0)))
            .is_ok());
        assert!(idx
            .search(&vector_request(Some(RerankMode::Off), None))
            .is_ok());
        assert!(idx.search(&vector_request(None, None)).is_ok());
        assert!(idx
            .search(&SearchRequest {
                query_text: "alpha".into(),
                query_vector: Some(vec![1.0, 0.0]),
                top_k: Some(2),
                mode: SearchMode::Hybrid,
                rerank: Some(RerankMode::Mmr),
                rerank_lambda: None,
                ..Default::default()
            })
            .is_ok());
    }

    #[test]
    fn rerank_fields_default_and_deserialize_null_none_and_mmr() {
        let missing: SearchRequest = serde_json::from_str(
            r#"{"query_text":"alpha","query_vector":[1.0,0.0],"top_k":2,"mode":"hybrid"}"#,
        )
        .unwrap();
        assert_eq!(missing.rerank, None);
        assert_eq!(missing.rerank_lambda, None);
        let null_rerank: SearchRequest = serde_json::from_str(
            r#"{"query_text":"alpha","query_vector":[1.0,0.0],"top_k":2,"mode":"hybrid","rerank":null}"#,
        )
        .unwrap();
        assert_eq!(null_rerank.rerank, None);
        assert_eq!(null_rerank.rerank_lambda, None);
        let explicit_none: SearchRequest = serde_json::from_str(
            r#"{"query_text":"alpha","query_vector":[1.0,0.0],"top_k":2,"mode":"hybrid","rerank":"none"}"#,
        )
        .unwrap();
        assert_eq!(explicit_none.rerank, Some(RerankMode::Off));
        let mmr: SearchRequest = serde_json::from_str(
            r#"{"query_text":"alpha","query_vector":[1.0,0.0],"top_k":2,"mode":"hybrid","rerank":"mmr","rerank_lambda":0.5}"#,
        )
        .unwrap();
        assert_eq!(mmr.rerank, Some(RerankMode::Mmr));
        assert_eq!(mmr.rerank_lambda, Some(0.5));
        assert!(
            serde_json::from_str::<SearchRequest>(r#"{"query_text":"q","rerank":"bogus"}"#)
                .is_err()
        );

        let defaults = SearchRequest::default();
        assert_eq!(defaults.rerank, None);
        assert_eq!(defaults.rerank_lambda, None);

        let idx = ranking_fixture();
        let base_hits = idx.search(&missing).unwrap();
        let null_hits = idx.search(&null_rerank).unwrap();
        let none_hits = idx.search(&explicit_none).unwrap();
        assert_same_ranking(&base_hits, &null_hits);
        assert_same_ranking(&base_hits, &none_hits);
    }
}
