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

const selectedDocs = new Set();

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

async function fetchHealth() {
  try {
    const res = await fetch("/api/health");
    const data = await res.json();
    const pyOk = data.ai_python?.status === "ok";
    const pyKey = data.ai_python?.api_key_configured;
    const rsOk = data.engine_rust?.status === "ok";
    const chunks = data.engine_rust?.chunk_count ?? 0;

    healthBar.innerHTML = `
      <span class="pill pill-ok">Java Gateway: OK</span>
      <span class="pill ${pyOk ? (pyKey ? "pill-ok" : "pill-warn") : "pill-err"}">
        Python AI: ${pyOk ? (pyKey ? escapeHtml(data.ai_python.text_model) : "sem API key") : "offline"}
      </span>
      <span class="pill ${rsOk ? "pill-ok" : "pill-err"}">
        Rust Engine: ${rsOk ? `${chunks} chunks` : "offline"}
      </span>
    `;
  } catch {
    healthBar.innerHTML = `<span class="pill pill-err">Gateway offline</span>`;
  }
}

async function fetchDocuments() {
  const res = await fetch("/api/documents");
  const docs = await res.json();
  if (!docs.length) {
    docList.innerHTML = `<p class="empty">Nenhum documento ainda.</p>`;
    return;
  }

  docList.innerHTML = docs
    .map((d) => {
      const checked = selectedDocs.has(d.doc_id) ? "checked" : "";
      const pillCls =
        d.status === "READY" ? "pill-ok" : d.status === "FAILED" ? "pill-err" : "pill-warn";
      const errBlock = d.error_message
        ? `<div class="doc-err">${escapeHtml(d.error_message)}</div>`
        : "";
      return `
        <div class="doc-item">
          <div class="doc-row">
            <label style="display:flex;align-items:center;gap:6px;min-width:0;cursor:pointer;">
              <input type="checkbox" data-doc-id="${escapeHtml(d.doc_id)}" ${checked} />
              <span class="doc-name" title="${escapeHtml(d.filename)}">${escapeHtml(d.filename)}</span>
            </label>
            <button class="btn-ghost btn-del" data-delete-id="${escapeHtml(d.doc_id)}" title="Remover">✕</button>
          </div>
          <div class="doc-meta">
            <span class="pill ${pillCls}">${escapeHtml(d.status)}</span>
            <span>${d.chunk_count} chunks</span>
            <span>${(d.size_bytes / 1024).toFixed(1)} KB</span>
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
      await fetch(`/api/documents/${encodeURIComponent(id)}`, { method: "DELETE" });
      selectedDocs.delete(id);
      await Promise.all([fetchDocuments(), fetchHealth()]);
    });
  });
}

async function uploadFile(file) {
  if (!file) return;
  uploadStatus.className = "status-line";
  uploadStatus.textContent = `Processando ${file.name} (Python parse -> Rust chunk -> Python embed -> Rust index)...`;

  const form = new FormData();
  form.append("file", file);

  try {
    const res = await fetch("/api/documents", { method: "POST", body: form });
    const data = await res.json();
    if (!res.ok) {
      uploadStatus.className = "status-line error";
      uploadStatus.textContent = `Erro (${res.status}): ${data.detail || "falha ao indexar"}`;
    } else {
      const t = data.timings_ms;
      uploadStatus.className = "status-line ok";
      uploadStatus.textContent = `OK! ${data.document.chunk_count} chunks — parse ${t.parse}ms · chunk ${t.chunk}ms · embed ${t.embed}ms · index ${t.index}ms`;
    }
  } catch (err) {
    uploadStatus.className = "status-line error";
    uploadStatus.textContent = `Erro de rede: ${err.message}`;
  }

  await Promise.all([fetchDocuments(), fetchHealth()]);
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

  const loading = appendMessage(`<div class="msg-text">Buscando no Rust e gerando resposta no Python...</div>`, "msg-bot");

  try {
    const payload = {
      question,
      top_k: Number(topKInput.value) || 5,
      mode: modeSelect.value,
      doc_ids: selectedDocs.size > 0 ? Array.from(selectedDocs) : null,
    };
    const res = await fetch("/api/query", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
    const data = await res.json();
    if (!res.ok) {
      loading.classList.add("msg-error");
      loading.innerHTML = `<div class="msg-text">Erro (${res.status}${data.service ? " · " + escapeHtml(data.service) : ""}): ${escapeHtml(data.detail || "erro inesperado")}</div>`;
    } else {
      const t = data.timings_ms;
      const sourcesHtml = (data.sources || [])
        .map(
          (s) => `
          <details class="source-card">
            <summary>[${s.citation_id}] ${escapeHtml(s.filename)} #${s.chunk_index} · score ${s.score.toFixed(4)} (cos ${s.vector_score.toFixed(3)} · bm25 ${s.bm25_score.toFixed(2)})</summary>
            <div class="source-body">${escapeHtml(s.snippet)}</div>
          </details>
        `
        )
        .join("");

      loading.innerHTML = `
        <div class="msg-text">${escapeHtml(data.answer)}</div>
        <div class="timings">
          <span class="badge badge-python">Python embed: ${t.embed}ms</span>
          <span class="badge badge-rust">Rust search (${escapeHtml(data.mode)}): ${t.search}ms</span>
          <span class="badge badge-python">Python LLM${data.model ? " (" + escapeHtml(data.model) + ")" : ""}: ${t.generate}ms</span>
          <span class="badge badge-java">Total: ${t.total}ms</span>
        </div>
        ${sourcesHtml ? `<div class="sources">${sourcesHtml}</div>` : ""}
      `;
    }
  } catch (err) {
    loading.classList.add("msg-error");
    loading.innerHTML = `<div class="msg-text">Erro de rede: ${escapeHtml(err.message)}</div>`;
  } finally {
    askBtn.disabled = false;
    questionInput.focus();
  }
});

fetchHealth();
fetchDocuments();
