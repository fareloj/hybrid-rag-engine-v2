(function (root) {
  "use strict";

  function resolveKeyFlag(explicitFlag, legacyFlag) {
    if (typeof explicitFlag === "boolean") return explicitFlag;
    return legacyFlag === true;
  }

  function aiStatusLabel(health) {
    const info = health && typeof health === "object" ? health : {};
    if (info.status !== "ok") {
      return { label: "offline", className: "pill-err" };
    }

    const embeddingMode =
      typeof info.embedding_mode === "string" ? info.embedding_mode : "";
    const generationMode =
      typeof info.generation_mode === "string" ? info.generation_mode : "";
    const legacyKey = info.api_key_configured === true;
    const llmKey = resolveKeyFlag(info.llm_api_key_configured, legacyKey);
    const embeddingKey = resolveKeyFlag(
      info.embedding_api_key_configured,
      legacyKey
    );

    if (embeddingMode === "demo" && generationMode === "demo") {
      return { label: "DEMO (extractive)", className: "pill-warn" };
    }
    if (embeddingMode === "ollama" && generationMode === "demo") {
      return { label: "Local embeddings · DEMO", className: "pill-ok" };
    }
    if (embeddingMode === "ollama" && generationMode === "cloud") {
      return {
        label: "Local embeddings · Cloud generation",
        className: llmKey ? "pill-ok" : "pill-warn",
      };
    }
    if (embeddingMode === "cloud" && generationMode === "demo") {
      return {
        label: "Cloud embeddings · Demo generation",
        className: embeddingKey ? "pill-ok" : "pill-warn",
      };
    }
    if (embeddingMode === "cloud" && generationMode === "cloud") {
      return {
        label: "Cloud embeddings · Cloud generation",
        className: llmKey && embeddingKey ? "pill-ok" : "pill-warn",
      };
    }
    if (embeddingMode === "demo" && generationMode === "cloud") {
      return {
        label: "Demo embeddings · Cloud generation",
        className: llmKey ? "pill-ok" : "pill-warn",
      };
    }

    const mode = typeof info.mode === "string" ? info.mode : "";
    if (mode === "demo") {
      return { label: "DEMO (extractive)", className: "pill-warn" };
    }
    if (mode === "external") {
      return {
        label: legacyKey ? "External AI" : "External AI (no API key)",
        className: legacyKey ? "pill-ok" : "pill-warn",
      };
    }
    return {
      label: legacyKey ? "ok" : "no API key",
      className: legacyKey ? "pill-ok" : "pill-warn",
    };
  }

  const api = { aiStatusLabel: aiStatusLabel };
  if (typeof module !== "undefined" && module.exports) {
    module.exports = api;
  }
  if (root) {
    root.RagUiStatus = api;
  }
})(typeof globalThis !== "undefined" ? globalThis : this);
