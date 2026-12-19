use std::net::SocketAddr;
use std::path::PathBuf;

use engine_rust::build_app;
use tracing_subscriber::EnvFilter;

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .json()
        .with_env_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()))
        .init();

    let port: u16 = std::env::var("PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8002);

    let storage_path = std::env::var("INDEX_STORAGE_PATH")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from);

    let app = build_app(storage_path).expect("failed to initialize HybridIndex");
    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    tracing::info!("engine-rust listening on http://{addr}");

    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .expect("failed to bind TCP listener");
    axum::serve(listener, app)
        .await
        .expect("axum server terminated unexpectedly");
}
