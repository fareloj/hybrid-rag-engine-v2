use serde::{Deserialize, Serialize};

#[derive(Debug, Serialize, Deserialize)]
pub struct HealthResponse {
    pub status: String,
    pub document_count: usize,
    pub chunk_count: usize,
    pub embedding_dim: Option<usize>,
}

#[derive(Debug, Deserialize)]
pub struct ChunkRequest {
    pub doc_id: String,
    pub text: String,
    pub chunk_size: Option<usize>,
    pub chunk_overlap: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ChunkDto {
    pub chunk_id: String,
    pub index: usize,
    pub text: String,
    pub char_start: usize,
    pub char_end: usize,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct ChunkResponse {
    pub chunks: Vec<ChunkDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IndexChunkInput {
    pub chunk_id: String,
    pub index: usize,
    pub text: String,
    pub vector: Vec<f32>,
}

#[derive(Debug, Deserialize)]
pub struct IndexRequest {
    pub doc_id: String,
    pub filename: String,
    pub dim: usize,
    pub chunks: Vec<IndexChunkInput>,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct IndexResponse {
    pub doc_id: String,
    pub indexed_chunks: usize,
    pub total_chunks: usize,
    pub dim: usize,
}

#[derive(Debug, Clone, Copy, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum SearchMode {
    Hybrid,
    Vector,
    Bm25,
}

impl Default for SearchMode {
    fn default() -> Self {
        SearchMode::Hybrid
    }
}

#[derive(Debug, Deserialize)]
pub struct SearchRequest {
    pub query_text: String,
    pub query_vector: Option<Vec<f32>>,
    pub top_k: Option<usize>,
    #[serde(default)]
    pub mode: SearchMode,
    pub doc_ids: Option<Vec<String>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SearchHit {
    pub chunk_id: String,
    pub doc_id: String,
    pub filename: String,
    pub index: usize,
    pub text: String,
    pub score: f64,
    pub vector_score: f64,
    pub bm25_score: f64,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct SearchResponse {
    pub results: Vec<SearchHit>,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct DeleteResponse {
    pub doc_id: String,
    pub removed_chunks: usize,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct ErrorResponse {
    pub detail: String,
}
