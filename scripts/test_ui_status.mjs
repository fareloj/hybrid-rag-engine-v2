import assert from "node:assert/strict";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { aiStatusLabel } = require(
  "../gateway-java/src/main/resources/static/ui-status.js"
);

let assertions = 0;

function expect(label, input, expected) {
  assert.deepEqual(aiStatusLabel(input), expected, label);
  assertions += 1;
}

const ok = (embeddingMode, generationMode, flags) => ({
  status: "ok",
  embedding_mode: embeddingMode,
  generation_mode: generationMode,
  ...flags,
});

// Unreachable or unknown status is offline regardless of flags.
expect(
  "unreachable status is offline",
  { status: "unreachable", mode: "demo", api_key_configured: true },
  { label: "offline", className: "pill-err" }
);
expect(
  "missing status is offline",
  { mode: "demo", embedding_mode: "demo", generation_mode: "demo" },
  { label: "offline", className: "pill-err" }
);

// All six mixed-mode pairs: exact label and ok/warn class based on relevant keys.
const modePairs = [
  {
    name: "demo + demo",
    embeddingMode: "demo",
    generationMode: "demo",
    label: "DEMO (extractive)",
    cases: [
      { flags: {}, className: "pill-warn" },
      {
        flags: { llm_api_key_configured: true, embedding_api_key_configured: true },
        className: "pill-warn",
      },
    ],
  },
  {
    name: "ollama + demo",
    embeddingMode: "ollama",
    generationMode: "demo",
    label: "Local embeddings · DEMO",
    cases: [
      { flags: {}, className: "pill-ok" },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: false },
        className: "pill-ok",
      },
    ],
  },
  {
    name: "ollama + cloud",
    embeddingMode: "ollama",
    generationMode: "cloud",
    label: "Local embeddings · Cloud generation",
    cases: [
      {
        flags: { llm_api_key_configured: true, embedding_api_key_configured: false },
        className: "pill-ok",
      },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: true },
        className: "pill-warn",
      },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: false },
        className: "pill-warn",
      },
    ],
  },
  {
    name: "cloud + demo",
    embeddingMode: "cloud",
    generationMode: "demo",
    label: "Cloud embeddings · Demo generation",
    cases: [
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: true },
        className: "pill-ok",
      },
      {
        flags: { llm_api_key_configured: true, embedding_api_key_configured: false },
        className: "pill-warn",
      },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: false },
        className: "pill-warn",
      },
    ],
  },
  {
    name: "cloud + cloud",
    embeddingMode: "cloud",
    generationMode: "cloud",
    label: "Cloud embeddings · Cloud generation",
    cases: [
      {
        flags: { llm_api_key_configured: true, embedding_api_key_configured: true },
        className: "pill-ok",
      },
      {
        flags: { llm_api_key_configured: true, embedding_api_key_configured: false },
        className: "pill-warn",
      },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: true },
        className: "pill-warn",
      },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: false },
        className: "pill-warn",
      },
    ],
  },
  {
    name: "demo + cloud",
    embeddingMode: "demo",
    generationMode: "cloud",
    label: "Demo embeddings · Cloud generation",
    cases: [
      {
        flags: { llm_api_key_configured: true, embedding_api_key_configured: false },
        className: "pill-ok",
      },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: true },
        className: "pill-warn",
      },
      {
        flags: { llm_api_key_configured: false, embedding_api_key_configured: false },
        className: "pill-warn",
      },
    ],
  },
];

for (const pair of modePairs) {
  for (const testCase of pair.cases) {
    expect(
      `${pair.name} (${JSON.stringify(testCase.flags)})`,
      ok(pair.embeddingMode, pair.generationMode, testCase.flags),
      { label: pair.label, className: testCase.className }
    );
  }
}

// Missing explicit flags fall back to legacy api_key_configured.
expect(
  "ollama + cloud falls back to legacy key flag true",
  ok("ollama", "cloud", { api_key_configured: true }),
  { label: "Local embeddings · Cloud generation", className: "pill-ok" }
);
expect(
  "ollama + cloud falls back to legacy key flag false",
  ok("ollama", "cloud", { api_key_configured: false }),
  { label: "Local embeddings · Cloud generation", className: "pill-warn" }
);
expect(
  "cloud + cloud falls back to legacy key flag false",
  ok("cloud", "cloud", { api_key_configured: false }),
  { label: "Cloud embeddings · Cloud generation", className: "pill-warn" }
);
expect(
  "explicit boolean overrides legacy key flag",
  ok("demo", "cloud", { api_key_configured: true, llm_api_key_configured: false }),
  { label: "Demo embeddings · Cloud generation", className: "pill-warn" }
);

// Older gateways without mode fields keep legacy mode labels.
expect(
  "legacy mode demo",
  { status: "ok", mode: "demo", api_key_configured: false },
  { label: "DEMO (extractive)", className: "pill-warn" }
);
expect(
  "legacy mode external with key",
  { status: "ok", mode: "external", api_key_configured: true },
  { label: "External AI", className: "pill-ok" }
);
expect(
  "legacy mode external without key",
  { status: "ok", mode: "external", api_key_configured: false },
  { label: "External AI (no API key)", className: "pill-warn" }
);

// Unknown mode pairs use the existing safe fallback.
expect(
  "unknown pair with legacy external mode",
  ok("unknown", "demo", { mode: "external", api_key_configured: true }),
  { label: "External AI", className: "pill-ok" }
);
expect(
  "unknown pair without mode",
  ok("unknown", "unknown", {}),
  { label: "no API key", className: "pill-warn" }
);

console.log(`ui-status: ${assertions} assertions passed`);
