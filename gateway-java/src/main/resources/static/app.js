const healthBar = document.getElementById("healthBar");
const dropzone = document.getElementById("dropzone");
const fileInput = document.getElementById("fileInput");
const uploadStatus = document.getElementById("uploadStatus");
const docList = document.getElementById("docList");
const refreshBtn = document.getElementById("refreshBtn");
const chatFeed = document.getElementById("chatFeed");
const queryForm = document.getElementById("queryForm");
const questionInput = document.getElementById("questionInput");
const modeSelect = document.getElementById("modeSelect");
const topKInput = document.getElementById("topKInput");
const askBtn = document.getElementById("askBtn");
const apiKeyInput = document.getElementById("apiKeyInput");

const API_KEY_STORAGE_KEY = "ragv2.apiKey";
const selectedDocs = new Set();

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function loadStoredApiKey() {
  try {
    return sessionStorage.getItem(API_KEY_STORAGE_KEY) || "";
  } catch {
    return "";
  }
}

function getApiKey() {
  if (apiKeyInput && apiKeyInput.value.trim()) {
    return apiKeyInput.value.trim();
  }
  return loadStoredApiKey().trim();
}

function persistApiKey(value) {
  const trimmed = String(value || "").trim();
  try {
    if (trimmed) sessionStorage.setItem(API_KEY_STORAGE_KEY, trimmed);
    else sessionStorage.removeItem(API_KEY_STORAGE_KEY);
  } catch {
    // sessionStorage unavailable (e.g. private mode): keep the value in the input only.
  }
}

function authHeaders(extra) {
  const headers = Object.assign({}, extra || {});
  const key = getApiKey();
  if (key) headers["Authorization"] = `Bearer ${key}`;
  return headers;
}

function problemDetail(data, fallback) {
  if (data && typeof data === "object") {
    const detail = data.detail || data.title || data.error || data.message;
    if (detail) return String(detail);
  }
  return fallback;
}

function errorMessage(res, data) {
  const code = data && typeof data === "object" ? data.code || data.service : "";
  const detail = problemDetail(
    data,
    res.status === 401 ? "Missing or invalid API key" : "unexpected error"
  );
  return `Error (${res.status}${code ? " · " + code : ""}): ${detail}`;
}

async function readJsonSafe(res) {
  try {
    return await res.json();
  } catch {
    return null;
  }
}

async function fetchHealth() {
  try {
    const res = await fetch("/api/health");
    const data = await readJsonSafe(res);
    if (!data) throw new Error("invalid response");
    const py = data.ai_python || {};
    const rs = data.engine_rust || {};
    const pyOk = py.status === "ok";
    const pyKey = Boolean(py.api_key_configured);
    const pyMode = py.mode || "";
    const pyEmbeddingMode = py.embedding_mode || "";
    const pyGenerationMode = py.generation_mode || "";
    const rsOk = rs.status === "ok";
    const chunks = rs.chunk_count ?? 0;

    let pyLabel;
    let pyClass;
    if (!pyOk) {
      pyLabel = "offline";
      pyClass = "pill-err";
    } else if (pyEmbeddingMode === "demo" && pyGenerationMode === "demo") {
      pyLabel = "DEMO (extractive)";
      pyClass = "pill-warn";
    } else if (pyEmbeddingMode === "ollama" && pyGenerationMode === "demo") {
      pyLabel = "Local embeddings · DEMO";
      pyClass = "pill-ok";
    } else if (pyEmbeddingMode === "ollama" && pyGenerationMode === "cloud") {
      pyLabel = pyKey
        ? "Local embeddings · External AI"
        : "Local embeddings · External AI (no API key)";
      pyClass = pyKey ? "pill-ok" : "pill-warn";
    } else if (pyEmbeddingMode === "cloud" && pyGenerationMode === "cloud") {
      pyLabel = pyKey ? "External AI" : "External AI (no API key)";
      pyClass = pyKey ? "pill-ok" : "pill-warn";
    } else if (pyMode === "demo") {
      pyLabel = "DEMO (extractive)";
      pyClass = "pill-warn";
    } else if (pyMode === "external") {
      pyLabel = pyKey ? "External AI" : "External AI (no API key)";
      pyClass = pyKey ? "pill-ok" : "pill-warn";
    } else {
      pyLabel = pyKey ? "ok" : "no API key";
      pyClass = pyKey ? "pill-ok" : "pill-warn";
    }

    healthBar.innerHTML = `
      <span class="pill pill-ok">Java Gateway: OK</span>
      <span class="pill ${pyClass}">Python AI: ${escapeHtml(pyLabel)}</span>
      <span class="pill ${rsOk ? "pill-ok" : "pill-err"}">
        Rust Engine: ${rsOk ? `${escapeHtml(chunks)} chunks` : "offline"}
      </span>
    `;
  } catch {
    healthBar.innerHTML = `<span class="pill pill-err">Gateway offline</span>`;
  }
}

async function fetchDocuments() {
  try {
    const res = await fetch("/api/documents", { headers: authHeaders() });
    const docs = await readJsonSafe(res);
    if (!res.ok) {
      const hint = res.status === 401 ? " — enter the API key in the field above." : "";
      docList.innerHTML = `<p class="empty error-text">${escapeHtml(errorMessage(res, docs) + hint)}</p>`;
      return;
    }
    if (!Array.isArray(docs) || !docs.length) {
      docList.innerHTML = `<p class="empty">No documents yet.</p>`;
      return;
    }

    docList.innerHTML = docs
      .map((d) => {
        const checked = selectedDocs.has(d.doc_id) ? "checked" : "";
        const statusUpper = String(d.status || "").toUpperCase();
        const pillCls =
          statusUpper === "READY" ? "pill-ok" : statusUpper === "FAILED" ? "pill-err" : "pill-warn";
        const errBlock = d.error_message
          ? `<div class="doc-err">${escapeHtml(d.error_message)}</div>`
          : "";
        const sizeKb = (Number(d.size_bytes || 0) / 1024).toFixed(1);
        return `
          <div class="doc-item">
            <div class="doc-row">
              <label style="display:flex;align-items:center;gap:6px;min-width:0;cursor:pointer;">
                <input type="checkbox" data-doc-id="${escapeHtml(d.doc_id)}" ${checked} />
                <span class="doc-name" title="${escapeHtml(d.filename)}">${escapeHtml(d.filename)}</span>
              </label>
              <button class="btn-ghost btn-del" data-delete-id="${escapeHtml(d.doc_id)}" title="Remove">✕</button>
            </div>
            <div class="doc-meta">
              <span class="pill ${pillCls}">${escapeHtml(d.status)}</span>
              <span>${escapeHtml(d.chunk_count ?? 0)} chunks</span>
              <span>${escapeHtml(sizeKb)} KB</span>
            </div>
            ${errBlock}
          </div>
        `;
      })
      .join("");

    docList.querySelectorAll("input[data-doc-id]").forEach((cb) => {
      cb.addEventListener("change", (e) => {
        const id = e.target.getAttribute("data-doc-id");
        if (e.target.checked) selectedDocs.add(id);
        else selectedDocs.delete(id);
      });
    });

    docList.querySelectorAll("button[data-delete-id]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const id = btn.getAttribute("data-delete-id");
        btn.disabled = true;
        try {
          const res = await fetch(`/api/documents/${encodeURIComponent(id)}`, {
            method: "DELETE",
            headers: authHeaders(),
          });
          if (!res.ok) {
            const data = await readJsonSafe(res);
            uploadStatus.className = "status-line error";
            uploadStatus.textContent = errorMessage(res, data);
            return;
          }
          selectedDocs.delete(id);
          await Promise.all([fetchDocuments(), fetchHealth()]);
        } catch (err) {
          uploadStatus.className = "status-line error";
          uploadStatus.textContent = `Network error: ${err.message}`;
        } finally {
          btn.disabled = false;
        }
      });
    });
  } catch (err) {
    docList.innerHTML = `<p class="empty error-text">Network error: ${escapeHtml(err.message)}</p>`;
  }
}

async function uploadFile(file) {
  if (!file) return;
  uploadStatus.className = "status-line";
  uploadStatus.textContent = `Processing ${file.name} (Python parse -> Rust chunk -> Python embed -> Rust index)...`;

  const form = new FormData();
  form.append("file", file);

  try {
    const res = await fetch("/api/documents", {
      method: "POST",
      headers: authHeaders(),
      body: form,
    });
    const data = await readJsonSafe(res);
    if (!res.ok) {
      uploadStatus.className = "status-line error";
      uploadStatus.textContent = errorMessage(res, data);
    } else {
      const t = (data && data.timings_ms) || {};
      const doc = data && data.document;
      if (!doc) throw new Error("invalid gateway response");
      uploadStatus.className = "status-line ok";
      uploadStatus.textContent = `OK! ${doc.chunk_count} chunks — parse ${t.parse}ms · chunk ${t.chunk}ms · embed ${t.embed}ms · index ${t.index}ms`;
    }
  } catch (err) {
    uploadStatus.className = "status-line error";
    uploadStatus.textContent = `Network error: ${err.message}`;
  }

  await Promise.all([fetchDocuments(), fetchHealth()]);
}

if (apiKeyInput) {
  apiKeyInput.value = loadStoredApiKey();
  apiKeyInput.addEventListener("input", () => persistApiKey(apiKeyInput.value));
  apiKeyInput.addEventListener("change", () => {
    persistApiKey(apiKeyInput.value);
    Promise.all([fetchDocuments(), fetchHealth()]);
  });
}

dropzone.addEventListener("dragover", (e) => {
  e.preventDefault();
  dropzone.classList.add("dragover");
});
dropzone.addEventListener("dragleave", () => dropzone.classList.remove("dragover"));
dropzone.addEventListener("drop", (e) => {
  e.preventDefault();
  dropzone.classList.remove("dragover");
  uploadFile(e.dataTransfer.files[0]);
});
fileInput.addEventListener("change", () => {
  uploadFile(fileInput.files[0]);
  fileInput.value = "";
});
refreshBtn.addEventListener("click", () => Promise.all([fetchDocuments(), fetchHealth()]));

function appendMessage(html, cls) {
  const welcome = chatFeed.querySelector(".welcome");
  if (welcome) welcome.remove();
  const div = document.createElement("div");
  div.className = `msg ${cls}`;
  div.innerHTML = html;
  chatFeed.appendChild(div);
  chatFeed.scrollTop = chatFeed.scrollHeight;
  return div;
}

queryForm.addEventListener("submit", async (e) => {
  e.preventDefault();
  const question = questionInput.value.trim();
  if (!question) return;

  appendMessage(`<div class="msg-text">${escapeHtml(question)}</div>`, "msg-user");
  questionInput.value = "";
  askBtn.disabled = true;

  const loading = appendMessage(`<div class="msg-text">Searching in Rust and generating an answer in Python...</div>`, "msg-bot");

  try {
    const payload = {
      question,
      top_k: Number(topKInput.value) || 5,
      mode: modeSelect.value,
      doc_ids: selectedDocs.size > 0 ? Array.from(selectedDocs) : null,
    };
    const res = await fetch("/api/query", {
      method: "POST",
      headers: authHeaders({ "Content-Type": "application/json" }),
      body: JSON.stringify(payload),
    });
    const data = await readJsonSafe(res);
    if (!res.ok) {
      const hint = res.status === 401 ? " — enter the API key in the field above." : "";
      loading.classList.add("msg-error");
      loading.innerHTML = `<div class="msg-text">${escapeHtml(errorMessage(res, data) + hint)}</div>`;
    } else {
      const t = (data && data.timings_ms) || {};
      const sourcesHtml = (data.sources || [])
        .map((s) => {
          const score = Number(s.score ?? 0).toFixed(4);
          const details =
            s.vector_score != null
              ? ` (cos ${Number(s.vector_score).toFixed(3)} · bm25 ${Number(s.bm25_score ?? 0).toFixed(2)})`
              : "";
          return `
          <details class="source-card">
            <summary>[${escapeHtml(s.citation_id)}] ${escapeHtml(s.filename)} #${escapeHtml(s.chunk_index)} · score ${score}${details}</summary>
            <div class="source-body">${escapeHtml(s.snippet)}</div>
          </details>
        `;
        })
        .join("");

      loading.innerHTML = `
        <div class="msg-text">${escapeHtml(data.answer)}</div>
        <div class="timings">
          <span class="badge badge-python">Python embed: ${escapeHtml(t.embed)}ms</span>
          <span class="badge badge-rust">Rust search (${escapeHtml(data.mode)}): ${escapeHtml(t.search)}ms</span>
          <span class="badge badge-python">Python LLM${data.model ? " (" + escapeHtml(data.model) + ")" : ""}: ${escapeHtml(t.generate)}ms</span>
          <span class="badge badge-java">Total: ${escapeHtml(t.total)}ms</span>
        </div>
        ${sourcesHtml ? `<div class="sources">${sourcesHtml}</div>` : ""}
      `;
    }
  } catch (err) {
    loading.classList.add("msg-error");
    loading.innerHTML = `<div class="msg-text">Network error: ${escapeHtml(err.message)}</div>`;
  } finally {
    askBtn.disabled = false;
    questionInput.focus();
  }
});

fetchHealth();
fetchDocuments();
