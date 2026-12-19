use std::collections::HashMap;

use serde::{Deserialize, Serialize};

pub fn default_tenant() -> String {
    "default".to_string()
}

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

#[derive(Debug, Clone, Deserialize)]
pub struct IndexRequest {
    #[serde(default = "default_tenant")]
    pub tenant_id: String,
    pub doc_id: String,
    pub filename: String,
    pub dim: usize,
    pub chunks: Vec<IndexChunkInput>,
    #[serde(default)]
    pub metadata: HashMap<String, String>,
}

impl Default for IndexRequest {
    fn default() -> Self {
        Self {
            tenant_id: default_tenant(),
            doc_id: String::new(),
            filename: String::new(),
            dim: 0,
            chunks: Vec::new(),
            metadata: HashMap::new(),
        }
    }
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

#[derive(Debug, Clone, Copy, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum RerankMode {
    #[serde(rename = "none")]
    Off,
    Mmr,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SearchRequest {
    #[serde(default = "default_tenant")]
    pub tenant_id: String,
    pub query_text: String,
    pub query_vector: Option<Vec<f32>>,
    pub top_k: Option<usize>,
    #[serde(default)]
    pub mode: SearchMode,
    pub doc_ids: Option<Vec<String>>,
    #[serde(default)]
    pub metadata_filters: Option<HashMap<String, String>>,
    #[serde(default)]
    pub vector_weight: Option<f64>,
    #[serde(default)]
    pub bm25_weight: Option<f64>,
    #[serde(default)]
    pub rerank: Option<RerankMode>,
    #[serde(default)]
    pub rerank_lambda: Option<f64>,
}

impl Default for SearchRequest {
    fn default() -> Self {
        Self {
            tenant_id: default_tenant(),
            query_text: String::new(),
            query_vector: None,
            top_k: None,
            mode: SearchMode::Hybrid,
            doc_ids: None,
            metadata_filters: None,
            vector_weight: None,
            bm25_weight: None,
            rerank: None,
            rerank_lambda: None,
        }
    }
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
