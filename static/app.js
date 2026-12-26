// YTMusic → MP3 · lógica del frontend
const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => [...document.querySelectorAll(sel)];

// Estado (v1.9): la vista puede traer varias listas a la vez (cola de
// URLs o una búsqueda). Cada grupo conserva su título: al descargar se
// crea un trabajo por grupo, cada uno a su carpeta.
let groups = [];
const allItems = () => groups.flatMap(g => g.items);
const findItem = (key) => allItems().find(t => t._key === key);
let pollTimer = null;

const fmtDur = (s) => {
  if (s == null || isNaN(s)) return "--:--";
  s = Math.floor(s);
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
  return h ? `${h}:${String(m).padStart(2, "0")}:${String(sec).padStart(2, "0")}` : `${m}:${String(sec).padStart(2, "0")}`;
};
const esc = (str) => String(str ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#039;" }[c]));

// Recorte: acepta "90", "1:30" o "1:02:03". Vacío/inválido -> null
const parseTime = (v) => {
  if (v == null) return null;
  const s = String(v).trim();
  if (!s) return null;
  if (!s.includes(":")) { const n = Number(s); return isNaN(n) || n < 0 ? null : n; }
  const p = s.split(":").map(Number);
  if (p.length < 2 || p.length > 3 || p.some(n => isNaN(n) || n < 0)) return null;
  return p.length === 2 ? p[0] * 60 + p[1] : p[0] * 3600 + p[1] * 60 + p[2];
};
const trimOf = (t) => {
  const start = parseTime(t.trim_start);
  const end = parseTime(t.trim_end);
  if (start === null && end === null) return null;
  const s = start ?? 0;
  const e = end ?? (t.duration != null ? Number(t.duration) : null);
  if (e !== null && e <= s) return { invalid: true };
  if (s === 0 && (end === null || (t.duration != null && e >= Number(t.duration)))) return null;
  return { start: s, end: e };
};

// Cargar carpeta por defecto
fetch("/api/health").then(r => r.json()).then(d => {
  if (d.version) $("#app-version").textContent = "v" + d.version;
  const saved = localStorage.getItem("ytmp3.out_dir");
  $("#out_dir").value = saved || d.default_dir || "";
  const dmin = localStorage.getItem("ytmp3.dur_min");
  const dmax = localStorage.getItem("ytmp3.dur_max");
  if (dmin !== null) $("#dur_min").value = dmin;
  if (dmax !== null) $("#dur_max").value = dmax;
}).catch(() => {});

$("#playlist-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  const raw = $("#url").value.trim();
  const errBox = $("#load-error");
  const btn = $("#btn-load");
  errBox.hidden = true;
  btn.disabled = true;
  // Una tanda nueva: se limpia la vista y los filtros.
  groups = [];
  $("#track-search").value = "";
  $("#tab-filter").value = "no-shorts";
  const params = "&dir=" + encodeURIComponent($("#out_dir").value.trim()) + "&dmin=" + encodeURIComponent($("#dur_min").value) + "&dmax=" + encodeURIComponent($("#dur_max").value);
  const urls = [...new Set(raw.match(/https?:\/\/[^\s]+/g) || [])];
  const errors = [];
  try {
    if (urls.length) {
      // Cola (v1.9): se carga cada URL y se añade como grupo, en orden.
      for (let i = 0; i < urls.length; i++) {
        btn.innerHTML = `<span class="spinner"></span>Leyendo ${i + 1}/${urls.length}…`;
        try {
          const r = await fetch("/api/playlist?url=" + encodeURIComponent(urls[i]) + params);
          const data = await r.json();
          if (!r.ok) throw new Error(data.error || "No se pudo leer la playlist.");
          addGroup(data);
        } catch (err) {
          errors.push(`${urls[i]}: ${err.message}`);
        }
      }
    } else {
      // Buscador interno (v1.9): texto libre sin URL.
      btn.innerHTML = '<span class="spinner"></span>Buscando…';
      const r = await fetch("/api/search?q=" + encodeURIComponent(raw) + params);
      const data = await r.json();
      if (!r.ok) throw new Error(data.error || "No se pudo buscar.");
      addGroup(data);
    }
    localStorage.setItem("ytmp3.out_dir", $("#out_dir").value.trim());
    localStorage.setItem("ytmp3.dur_min", $("#dur_min").value);
    localStorage.setItem("ytmp3.dur_max", $("#dur_max").value);
    if (!groups.length) throw new Error(errors.join("\n") || "No se pudo cargar nada.");
    if (errors.length) {
      errBox.textContent = "Algunas URL no cargaron:\n" + errors.join("\n");
      errBox.hidden = false;
    }
  } catch (err) {
    errBox.textContent = err.message;
    errBox.hidden = false;
    if (!groups.length) $("#step-tracks").hidden = true;
  } finally {
    btn.disabled = false;
    btn.textContent = "Cargar";
  }
});

const fmtMins = (secs) => {
  const m = (Number(secs) || 0) / 60;
  return Number.isInteger(m) ? String(m) : String(Math.round(m * 10) / 10);
};

const KIND_LABELS = { canal: "canal/perfil", "artista-topic": "artista (Topic)", "artista-discografia": "artista (discografía)", busqueda: "resultados", playlist: "playlist" };

function addGroup(data) {
  const gi = groups.length;
  const items = (data.items || []).map(t => ({ ...t, _key: gi + ":" + t.id, _group: data.title || "Playlist" }));
  groups.push({
    title: data.title || "Playlist",
    items,
    durMin: data.dur_min,
    durMax: data.dur_max,
    meta: [data.note || "", data.uploader, `${data.count ?? items.length} ${KIND_LABELS[data.kind] === "canal/perfil" ? "videos" : "canciones"}`, data.existing_count ? `${data.existing_count} ya en tu carpeta` : "", data.out_count ? `${data.out_count} fuera de ${fmtMins(data.dur_min)}–${fmtMins(data.dur_max)} min` : ""].filter(Boolean).join(" · "),
  });
  renderHeader();
  // Filtro de Shorts: visible solo si algún grupo trae pestaña de Shorts.
  const hasShorts = allItems().some(t => /short/i.test(t.tab || ""));
  $("#tab-filter-label").hidden = !hasShorts;
  renderTrackList();
}

function renderHeader() {
  if (groups.length === 1) {
    $("#playlist-title").textContent = groups[0].title;
    $("#playlist-meta").textContent = groups[0].meta;
  } else {
    $("#playlist-title").textContent = `Cola · ${groups.length} listas`;
    const total = allItems().length;
    $("#playlist-meta").textContent = `${total} canciones en ${groups.length} listas — cada una baja a su carpeta`;
  }
}

function visibleItems(list) {
  const mode = $("#tab-filter").value;
  let out = list;
  if (!$("#tab-filter-label").hidden) {
    if (mode === "only-shorts") out = out.filter(t => /short/i.test(t.tab || ""));
    else if (mode === "no-shorts") out = out.filter(t => !/short/i.test(t.tab || ""));
  }
  const q = ($("#track-search").value || "").trim().toLowerCase();
  if (q) out = out.filter(t => `${t.title || ""} ${t.uploader || ""}`.toLowerCase().includes(q));
  return out;
}

function trackHtml(t, g) {
  const outr = t.in_range === false && !t.unavailable;
  const note = t.duration == null ? "duración desconocida" : `fuera de ${fmtMins(g.durMin)}–${fmtMins(g.durMax)} min`;
  return `
    <li class="track${t.unavailable ? " unavailable" : ""}${t.exists ? " exists" : ""}${outr ? " outrange" : ""}">
      <input type="checkbox" class="track-check${t.exists || outr ? " is-skip" : ""}" data-id="${esc(t._key)}" ${t.unavailable || t.exists || outr ? "" : "checked"} ${t.unavailable ? "disabled" : ""} aria-label="Seleccionar ${esc(t.title)}">
      <img src="${esc(t.thumbnail)}" alt="" loading="lazy" onerror="this.style.visibility='hidden'">
      <div>
        <div class="t-title"${outr ? ` data-note="${esc(note)}"` : ""}>${esc(t.title)}</div>
        <div class="t-sub">${[esc(t.uploader || ""), esc(t.tab || "")].filter(Boolean).join(" · ")}</div>
        <div class="t-trim" title="Recortar antes de descargar: solo se baja ese tramo. Vacío = canción completa">
          <span>✂️ Recorte</span>
          <input type="text" class="trim-start" data-id="${esc(t._key)}" placeholder="Inicio 0:00" value="${esc(t.trim_start || "")}" ${t.unavailable ? "disabled" : ""} aria-label="Inicio del recorte de ${esc(t.title)}">
          <span>–</span>
          <input type="text" class="trim-end" data-id="${esc(t._key)}" placeholder="Fin ${fmtDur(t.duration)}" value="${esc(t.trim_end || "")}" ${t.unavailable ? "disabled" : ""} aria-label="Fin del recorte de ${esc(t.title)}">
        </div>
      </div>
      <div class="t-dur">${fmtDur(t.duration)}</div>
    </li>`;
}

function renderTrackList() {
  const ul = $("#track-list");
  const multi = groups.length > 1;
  let html = "";
  let shownCount = 0;
  for (const g of groups) {
    const shown = visibleItems(g.items);
    if (!shown.length) continue;
    shownCount += shown.length;
    if (multi) html += `<li class="group-head">${esc(g.title)} <span class="muted">· ${shown.length} canciones</span></li>`;
    html += shown.map(t => trackHtml(t, g)).join("");
  }
  ul.innerHTML = html;
  $("#tot-count").textContent = shownCount;
  updateSelCount();
  $("#step-tracks").hidden = false;
  $("#step-tracks").scrollIntoView({ behavior: "smooth", block: "start" });
}

$("#tab-filter").addEventListener("change", renderTrackList);
$("#track-search").addEventListener("input", renderTrackList);

function selectedByGroup() {
  const ids = new Set($$(".track-check:checked").map(cb => cb.dataset.id));
  // Una canción que un criterio dejó fuera, si se marca a mano, va forzada.
  // Una con recorte también va forzada: es una versión distinta a la completa.
  return groups
    .map(g => ({
      title: g.title,
      items: g.items.filter(t => ids.has(t._key)).map(t => ({ ...t, force: !!(t.exists || t.in_range === false || trimOf(t)) })),
    }))
    .filter(x => x.items.length);
}
function selectedItems() {
  return selectedByGroup().flatMap(x => x.items);
}
function updateSelCount() {
  const sel = selectedItems();
  $("#sel-count").textContent = sel.length;
  const secs = sel.reduce((a, t) => {
    const tr = trimOf(t);
    if (tr && !tr.invalid && tr.end !== null) return a + (tr.end - tr.start);
    return a + (Number(t.duration) || 0);
  }, 0);
  $("#sel-dur").textContent = sel.length ? fmtDur(secs) : "0:00";
  $("#btn-download").disabled = sel.length === 0;
  const boxes = $$(".track-check:not(:disabled):not(.is-skip)");
  $("#check-all").checked = boxes.length > 0 && boxes.every(b => b.checked);
  $("#check-all").indeterminate = !$("#check-all").checked && boxes.some(b => b.checked);
}

$("#track-list").addEventListener("change", updateSelCount);
$("#track-list").addEventListener("input", (e) => {
  const inp = e.target.closest(".trim-start, .trim-end");
  if (!inp) return;
  const item = findItem(inp.dataset.id);
  if (!item) return;
  if (inp.classList.contains("trim-start")) item.trim_start = inp.value;
  else item.trim_end = inp.value;
  const tr = trimOf(item);
  inp.closest(".t-trim")?.classList.toggle("invalid", !!(tr && tr.invalid));
  // Marcar la canción al escribir un recorte: es lo que el usuario quiere bajar.
  if ((inp.value || "").trim()) {
    const cb = $(`.track-check[data-id="${CSS.escape(inp.dataset.id)}"]`);
    if (cb && !cb.disabled) cb.checked = true;
  }
  updateSelCount();
});
$("#check-all").addEventListener("change", (e) => {
  // «Seleccionar todo» no marca las que un criterio dejó fuera: esas se fuerzan a mano, una a una.
  $$(".track-check:not(:disabled):not(.is-skip)").forEach(cb => { cb.checked = e.target.checked; });
  updateSelCount();
});

$("#btn-download").addEventListener("click", async () => {
  const byGroup = selectedByGroup();
  const items = byGroup.flatMap(x => x.items);
  if (!items.length) return;
  const bad = items.find(t => { const tr = trimOf(t); return tr && tr.invalid; });
  if (bad) { alert(`El recorte de «${bad.title}» no vale: el fin debe ser después del inicio (ej. 0:30 – 1:45).`); return; }
  const btn = $("#btn-download");
  btn.disabled = true;
  const original = btn.textContent;
  btn.innerHTML = '<span class="spinner"></span>Iniciando…';
  try {
    let cookies_content = "";
    const cf = $("#cookies_file").files && $("#cookies_file").files[0];
    if (cf) {
      if (cf.size > 1024 * 1024) throw new Error("cookies.txt demasiado grande (máx 1 MB).");
      cookies_content = await cf.text();
      if (!/netscape|#http|youtube|google/i.test(cookies_content)) {
        throw new Error("Ese archivo no parece un cookies.txt válido (expórtalo con “Get cookies.txt LOCALLY”).");
      }
    }
    // Un trabajo por grupo (v1.9): cada lista baja a su propia carpeta.
    for (const grp of byGroup) {
      const r = await fetch("/api/download", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          items: grp.items,
          format: $("#quality").value,
          normalize: $("#opt-normalize").checked,
          cut_silence: $("#opt-silence").checked,
          lyrics: $("#opt-lyrics").checked,
          parallel: Number($("#opt-parallel").value || 3),
          out_dir: $("#out_dir").value.trim(),
          playlist_title: grp.title,
          dmin: $("#dur_min").value,
          dmax: $("#dur_max").value,
          cookies_content,
        }),
      });
      const data = await r.json();
      if (!r.ok) throw new Error(data.error || "No se pudo iniciar la descarga.");
    }
    localStorage.setItem("ytmp3.out_dir", $("#out_dir").value.trim());
    $("#step-jobs").hidden = false;
    await refreshJobs();
    startPolling();
  } catch (err) {
    alert("Error: " + err.message);
  } finally {
    btn.disabled = false;
    btn.textContent = original;
    updateSelCount();
  }
});

$("#btn-open-folder").addEventListener("click", async () => {
  const r = await fetch("/api/open-folder", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ path: $("#out_dir").value.trim() }),
  });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) alert(data.error || "No se pudo abrir la carpeta.");
});

$("#btn-clear-jobs").addEventListener("click", async (e) => {
  const btn = e.currentTarget;
  btn.disabled = true;
  try {
    await fetch("/api/jobs", { method: "DELETE" });
    await refreshJobs();
  } finally {
    btn.disabled = false;
  }
});

let pollDelay = 1500;
let lastSig = "";
let idleRounds = 0;
let pollErrs = 0;
let lastJobs = [];

function armPolling(ms) {
  clearInterval(pollTimer);
  pollDelay = ms;
  pollTimer = setInterval(pollTick, ms);
}

function startPolling() {
  lastSig = "";
  idleRounds = 0;
  pollErrs = 0;
  armPolling(1500);
}

async function pollTick() {
  if (document.hidden) return;
  const st = await refreshJobs();
  if (st === null) {
    if (++pollErrs > 8) { clearInterval(pollTimer); pollTimer = null; }
    return;
  }
  pollErrs = 0;
  if (!st) { clearInterval(pollTimer); pollTimer = null; pollDelay = 1500; idleRounds = 0; return; }
  const sig = lastJobs.map(j => `${j.id}:${j.status}:${j.done}:${j.failed}:${j.skipped || 0}:${Math.round(j.percent || 0)}`).join("|");
  if (sig === lastSig) idleRounds++;
  else { idleRounds = 0; lastSig = sig; }
  const want = idleRounds >= 3 ? 4000 : 1500;
  if (want !== pollDelay) armPolling(want);
}

document.addEventListener("visibilitychange", () => {
  if (!document.hidden && !pollTimer && lastJobs.some(j => j.status === "descargando")) startPolling();
});

async function refreshJobs() {
  try {
    const r = await fetch("/api/jobs");
    const { jobs } = await r.json();
    const prev = new Map(lastJobs.map(j => [j.id, j.status]));
    lastJobs = jobs || [];
    // Aviso al terminar (v2.0): si un trabajo pasa a estado final y el
    // aviso está activado, notificación del navegador + refrescar historial.
    for (const j of lastJobs) {
      const was = prev.get(j.id);
      const isFinal = ["completado", "completado con errores", "cancelado", "error"].includes(String(j.status));
      if (was && was !== j.status && isFinal) {
        maybeNotify(j);
        loadHistory();
      }
    }
    renderJobs(lastJobs);
    return lastJobs.some(j => j.status === "descargando");
  } catch {
    return null;
  }
}

function statusClass(s) {
  return "st-" + String(s || "").toLowerCase().normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "").replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "");
}

function renderJobs(jobs) {
  const box = $("#jobs");
  if (!jobs.length) { box.innerHTML = '<p class="muted">Aún no hay descargas.</p>'; return; }
  box.innerHTML = jobs.map(j => {
    const isFinal = ["completado", "completado con errores", "cancelado", "error"].includes(String(j.status));
    const inTrack = isFinal ? 0 : Math.min(Math.max(j.percent || 0, 0), 100 * 3) / 100;
    const width = isFinal ? 100 : (j.total ? Math.min(100, Math.round(((j.done + inTrack) / j.total) * 1000) / 10) : 0);
    const log = (j.log || []).slice(-12).join("\n");
    const failed = (j.results || []).filter(r => r.status === "error" || r.status === "cancelado");
    const skipped = (j.results || []).filter(r => r.status === "saltada");
    const skippedRange = (j.results || []).filter(r => r.status === "rango");
    const errorsOnly = (j.results || []).filter(r => r.status === "error");
    const canRetry = isFinal && errorsOnly.length > 0;
    return `
    <div class="job" data-id="${esc(j.id)}">
      <div class="job-top">
        <div class="job-title">${esc(j.title)}</div>
        <span class="job-status ${statusClass(j.status)}">${esc(j.status)}</span>
      </div>
      <div class="progress"><div style="width:${width}%"></div></div>
      <div class="job-meta">
        <span>${j.done}/${j.total} canciones · ${j.failed} errores${j.skipped ? ` · ${j.skipped} saltada(s)` : ""}${j.current ? " · " + esc(j.current) : ""}</span>
        <span title="${esc(j.out_dir)}">${esc(j.out_dir)}</span>
      </div>
      ${failed.length ? `<details class="job-failed"><summary>Ver ${failed.length} con error</summary><ul>${failed.map(r => `<li>${esc(r.title || r.id)} <span class="muted">(${esc(r.status)})</span></li>`).join("")}</ul></details>` : ""}
      ${skipped.length ? `<details class="job-failed"><summary>Ver ${skipped.length} saltada(s) — ya las tenías</summary><ul>${skipped.map(r => `<li>${esc(r.title || r.id)}</li>`).join("")}</ul></details>` : ""}
      ${skippedRange.length ? `<details class="job-failed"><summary>Ver ${skippedRange.length} saltada(s) — fuera de rango</summary><ul>${skippedRange.map(r => `<li>${esc(r.title || r.id)}</li>`).join("")}</ul></details>` : ""}
      ${log ? `<pre class="job-log">${esc(log)}</pre>` : ""}
      ${j.status === "descargando"
        ? `<div class="job-actions"><button class="btn ghost small" data-cancel="${esc(j.id)}">Cancelar</button></div>`
        : canRetry
          ? `<div class="job-actions"><button class="btn primary small" data-retry="${esc(j.id)}">Reintentar ${errorsOnly.length} error(es)</button></div>`
          : ""}
    </div>`;
  }).join("");

  box.querySelectorAll("[data-cancel]").forEach(btn => {
    btn.addEventListener("click", async () => {
      btn.disabled = true;
      await fetch(`/api/jobs/${btn.dataset.cancel}/cancel`, { method: "POST" });
      refreshJobs();
    });
  });

  box.querySelectorAll("[data-retry]").forEach(btn => {
    btn.addEventListener("click", async () => {
      btn.disabled = true;
      btn.innerHTML = '<span class="spinner"></span>Reintentando…';
      try {
        const r = await fetch(`/api/jobs/${btn.dataset.retry}/retry`, { method: "POST" });
        const data = await r.json().catch(() => ({}));
        if (!r.ok) throw new Error(data.error || "No se pudo reintentar.");
        await refreshJobs();
        startPolling();
      } catch (err) {
        alert("Error: " + err.message);
        btn.disabled = false;
        refreshJobs();
      }
    });
  });
}

// Estado inicial por si la pestaña se recarga con jobs vivos
refreshJobs().then(active => { if (active) { $("#step-jobs").hidden = false; startPolling(); } });

// ---------- v2.0: avisos, motor e historial ----------

// Formato Original: los filtros de conversión no aplican.
$("#quality").addEventListener("change", () => {
  const orig = $("#quality").value === "ORIGINAL";
  for (const id of ["#opt-normalize", "#opt-silence"]) {
    $(id).disabled = orig;
    if (orig) $(id).checked = false;
  }
});

// Aviso al terminar (Notification API)
function notifyEnabled() {
  return localStorage.getItem("ytmp3.notify") === "1" && "Notification" in window && Notification.permission === "granted";
}
function paintNotifyBtn() {
  $("#btn-notify").textContent = notifyEnabled() ? "🔔 Aviso activado" : "🔔 Avisarme al terminar";
}
function maybeNotify(job) {
  if (!notifyEnabled()) return;
  try {
    new Notification("YTMusic → MP3 · descarga terminada", {
      body: `«${job.title}»: ${job.done}/${job.total} canciones${job.failed ? `, ${job.failed} con error` : ""}.`,
    });
  } catch {}
}
$("#btn-notify").addEventListener("click", async () => {
  if (!("Notification" in window)) { alert("Este navegador no admite notificaciones."); return; }
  if (localStorage.getItem("ytmp3.notify") === "1" && Notification.permission === "granted") {
    localStorage.setItem("ytmp3.notify", "0");
  } else {
    const perm = await Notification.requestPermission();
    localStorage.setItem("ytmp3.notify", perm === "granted" ? "1" : "0");
    if (perm !== "granted") alert("El navegador no dio permiso para notificaciones.");
  }
  paintNotifyBtn();
});
paintNotifyBtn();

// Paralelas: recordar la elección
const savedParallel = localStorage.getItem("ytmp3.parallel");
if (savedParallel) $("#opt-parallel").value = savedParallel;
$("#opt-parallel").addEventListener("change", () => localStorage.setItem("ytmp3.parallel", $("#opt-parallel").value));

// Motor yt-dlp: estado y actualización
async function refreshEngine() {
  try {
    const r = await fetch("/api/engine");
    const d = await r.json();
    const el = $("#engine-status");
    if (d.running) el.textContent = "Actualizando el motor…";
    else if (d.ok === true) el.textContent = d.message;
    else if (d.ok === false) el.textContent = d.message;
    else el.textContent = d.current ? `Motor yt-dlp ${d.current}` : "";
    return d;
  } catch { return null; }
}
$("#btn-engine").addEventListener("click", async () => {
  const btn = $("#btn-engine");
  btn.disabled = true;
  try {
    const r = await fetch("/api/engine/update", { method: "POST" });
    const d = await r.json();
    if (!r.ok) throw new Error(d.error || "No se pudo actualizar.");
    $("#engine-status").textContent = "Actualizando el motor…";
    const timer = setInterval(async () => {
      const st = await refreshEngine();
      if (st && !st.running) { clearInterval(timer); btn.disabled = false; }
    }, 3000);
  } catch (err) {
    alert("Error: " + err.message);
    btn.disabled = false;
  }
});
refreshEngine();

// Historial persistente
const fmtDate = (ts) => new Date((ts || 0) * 1000).toLocaleString("es-MX", { day: "2-digit", month: "short", hour: "2-digit", minute: "2-digit" });
async function loadHistory() {
  try {
    const r = await fetch("/api/history");
    const { entries } = await r.json();
    const box = $("#history-list");
    $("#step-history").hidden = !(entries && entries.length);
    if (!entries || !entries.length) { box.innerHTML = ""; return; }
    box.innerHTML = entries.map(en => `
      <div class="history-item">
        <div>
          <b>${esc(en.title)}</b>
          <span class="muted"> · ${fmtDate(en.ts)} · ${esc(en.format || "")} · ${en.done}/${en.total} ok${en.failed ? ` · ${en.failed} error(es)` : ""}${en.skipped ? ` · ${en.skipped} saltada(s)` : ""}</span>
        </div>
        ${en.failed ? `<button class="btn ghost small" data-redownload="${esc(en.id)}">Reintentar fallidas (${en.failed})</button>` : ""}
      </div>`).join("");
    box.querySelectorAll("[data-redownload]").forEach(btn => {
      btn.addEventListener("click", async () => {
        btn.disabled = true;
        try {
          const r = await fetch(`/api/history/${btn.dataset.redownload}/redownload`, { method: "POST" });
          const d = await r.json();
          if (!r.ok) throw new Error(d.error || "No se pudo reintentar.");
          $("#step-jobs").hidden = false;
          await refreshJobs();
          startPolling();
        } catch (err) {
          alert("Error: " + err.message);
          btn.disabled = false;
        }
      });
    });
  } catch {}
}
$("#btn-clear-history").addEventListener("click", async () => {
  if (!confirm("¿Borrar todo el historial de descargas? (Los MP3 no se tocan.)")) return;
  await fetch("/api/history", { method: "DELETE" });
  loadHistory();
});
loadHistory();
