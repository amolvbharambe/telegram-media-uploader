// Telegram Resumable Uploader Client App
let selectedFiles = [];
let currentTasks = [];
let ws = null;
let wsReconnectTimer = null;
let scanDebounceTimer = null;
let duplicateCheckDebounceTimer = null;
let duplicateMatches = {};
let lastKnownAuthorized = null;
let isQueuePaused = false;
let splitLimitBytes = 1900 * 1024 * 1024;
let queueDateFilter = "all";
let queueStatusFilter = "all";
let queueViewMode = localStorage.getItem("tg_queue_view_mode") || "cards";
let activeDockVisible = localStorage.getItem("tg_active_dock_visible") !== "false";
let lastDestinationSaved = "";
let heldTaskIds = new Set();

// Initialization
function initApp() {
  initThemeMode();
  initTopBarPin();
  initActiveDock();
  initReminderPrefs();
  initUploadSortOrder();
  restoreSavedDestination();
  initQueueViewToggle();
  setupDropzone();
  checkStatus();
  fetchTasks();
  fetchDialogs();
  loadCacheStats();
  connectWebSocket();
  setInterval(checkDailyReminder, 30000);
}

function initThemeMode() {
  const saved = localStorage.getItem("tg_theme_mode") || "dark";
  applyThemeMode(saved, false);
}

function applyThemeMode(mode, notify = true) {
  const clean = ["dark", "amoled", "light", "system"].includes(mode) ? mode : "dark";
  document.documentElement.setAttribute("data-theme", clean);
  localStorage.setItem("tg_theme_mode", clean);
  const sel = document.getElementById("setting-theme-mode");
  if (sel && sel.value !== clean) sel.value = clean;
  if (notify) {
    const names = { dark: "Dark", amoled: "AMOLED True Black (#000000)", light: "Light", system: "Follow System" };
    showToast(`Theme switched to ${names[clean]}.`, "info");
  }
}

function initActiveDock() {
  setActiveDockVisible(activeDockVisible, false);
}

function toggleActiveDock() {
  setActiveDockVisible(!activeDockVisible, true);
}

function setActiveDockVisible(visible, notify = true) {
  activeDockVisible = Boolean(visible);
  localStorage.setItem("tg_active_dock_visible", String(activeDockVisible));
  const btn = document.getElementById("btn-toggle-active-dock");
  if (btn) {
    btn.classList.toggle("is-pinned", activeDockVisible);
    btn.innerText = activeDockVisible ? "👁 Active On" : "👁 Active Off";
  }
  const box = document.getElementById("setting-active-dock-toggle");
  if (box) box.checked = activeDockVisible;
  renderActiveUploadDock();
  if (notify) {
    showToast(activeDockVisible ? "Active upload bar stays visible across all tabs." : "Active upload bar hidden.", "info");
  }
}

function renderActiveUploadDock() {
  const dock = document.getElementById("active-upload-dock");
  if (!dock) return;
  if (!activeDockVisible) {
    dock.style.display = "none";
    dock.innerHTML = "";
    return;
  }
  const uploading = (currentTasks || []).filter(t => t.status === "uploading");
  if (uploading.length === 0) {
    dock.style.display = "none";
    dock.innerHTML = "";
    return;
  }
  dock.style.display = "flex";
  dock.innerHTML = uploading.map(t => {
    const pct = t.file_size > 0 ? Math.min(100, Math.round((t.bytes_uploaded / t.file_size) * 100)) : 0;
    const isHeld = Boolean(t.held_for_order) || heldTaskIds.has(Number(t.id));
    const metaLabel = isHeld
      ? `${pct}% • ⏳ Held (Order)`
      : `${pct}% • ${formatBytes(t.bytes_uploaded)}/${formatBytes(t.file_size)}`;
    const skipBtn = isHeld
      ? `<button type="button" class="btn btn-secondary btn-sm" style="padding:2px 7px;font-size:0.7rem;" onclick="skipOrderHold(${t.id})" title="Deliver now without waiting for earlier retrying file(s)">⏭ Skip</button>`
      : "";
    return `
      <div class="active-dock-row" id="dock-row-${t.id}">
        <div class="active-dock-top">
          <span class="active-dock-name">${isHeld ? "⏳" : "📌"} ${escapeHtml(t.file_name)}</span>
          <span id="dock-meta-${t.id}" style="font-size:0.72rem;color:var(--text-secondary);white-space:nowrap;">${metaLabel}</span>
          ${skipBtn}
          <button type="button" class="btn btn-secondary btn-sm" style="padding:2px 7px;font-size:0.7rem;" onclick="pauseTask(${t.id})">⏸ Pause</button>
          <button type="button" class="btn btn-danger btn-sm" style="padding:2px 7px;font-size:0.7rem;" onclick="deleteTask(${t.id})">✕</button>
        </div>
        <div class="active-dock-bar">
          <div id="dock-bar-${t.id}" class="active-dock-fill" style="width:${pct}%;"></div>
        </div>
      </div>`;
  }).join("");
}

function initReminderPrefs() {
  const enabled = localStorage.getItem("tg_reminder_enabled") === "true";
  const timeVal = localStorage.getItem("tg_reminder_time") || "21:00";
  const cb = document.getElementById("setting-reminder-enabled");
  const ti = document.getElementById("setting-reminder-time");
  if (cb) cb.checked = enabled;
  if (ti) ti.value = timeVal;
}

function saveReminderPrefs() {
  const enabled = Boolean(document.getElementById("setting-reminder-enabled")?.checked);
  const timeVal = document.getElementById("setting-reminder-time")?.value || "21:00";
  localStorage.setItem("tg_reminder_enabled", String(enabled));
  localStorage.setItem("tg_reminder_time", timeVal);
  if (enabled && "Notification" in window && Notification.permission === "default") {
    Notification.requestPermission().catch(() => {});
  }
  showToast(enabled ? `Daily status reminder set for ${timeVal}.` : "Daily status reminder turned off.", "info");
}

function checkDailyReminder() {
  if (localStorage.getItem("tg_reminder_enabled") !== "true") return;
  const target = localStorage.getItem("tg_reminder_time") || "21:00";
  const now = new Date();
  const hhmm = `${String(now.getHours()).padStart(2, "0")}:${String(now.getMinutes()).padStart(2, "0")}`;
  const todayKey = `${now.getFullYear()}-${now.getMonth() + 1}-${now.getDate()}`;
  if (hhmm !== target || localStorage.getItem("tg_reminder_last_day") === todayKey) return;
  localStorage.setItem("tg_reminder_last_day", todayKey);
  const done = currentTasks.filter(t => t.status === "completed").length;
  const active = currentTasks.filter(t => _isTaskActiveStatus(t.status)).length;
  const failed = currentTasks.filter(t => t.status === "failed").length;
  const msg = `Daily Summary: ${done} done • ${active} active • ${failed} failed.`;
  if ("Notification" in window && Notification.permission === "granted") {
    try { new Notification("Telegram Media Uploader", { body: msg }); } catch (_) {}
  }
  showToast(msg, "info");
}

const HELP_TOPICS = {
  select_media: {
    title: "Select Media or Folder",
    body: "<strong>What it does:</strong> Pick multiple files, drag entire folders, or scan a local disk path without browser copying.<br><strong>Safe tip:</strong> Your original files on disk are never deleted or modified."
  },
  sort_order: {
    title: "Upload Sequence (Sort Order)",
    body: "<strong>What it does:</strong> Sorts selected files and scanned folders <em>before</em> adding them to the Queue (Chronological Date, natural A–Z, Size, or As Added).<br><strong>Tip:</strong> Sequence numbers (#1, #2, #3...) match the exact upload order in Telegram."
  },
  queue_qos: {
    title: "Upload Queue, QoS & Reports",
    body: "<strong>QoS:</strong> Cap upload speed live mid-upload (e.g. 2 MB/s) when other apps need bandwidth — set back to Unlimited anytime.<br><strong>Cancel Queued:</strong> Safely cancels waiting items only.<br><strong>Reports:</strong> Downloads .txt, .csv, and .json summaries of completed, failed, cancelled, and retried files."
  },
  themes: {
    title: "Appearance Themes",
    body: "<strong>AMOLED True Black (#000000):</strong> Saves OLED battery and eliminates glow in dark rooms.<br><strong>Dark / Light / System:</strong> Instantly changes colors across the entire dashboard."
  },
  reminders: {
    title: "Daily Status Reminder",
    body: "<strong>What it does:</strong> Pops up a once-a-day summary (completed, active, failed counts) at your chosen local time while the app/dashboard is open."
  },
  about_rules: {
    title: "About, Tips & Standards",
    body: "<strong>Includes:</strong> Live Version + Build, creator attribution loaded from your local developer profile, Recent Changes, Version History, Tips &amp; Tricks, and plain-English ? Help."
  },
  notifications: {
    title: "Notifications & Telegram Bot Push",
    body: "<strong>What:</strong> Saves the latest 500 redacted events (uploads, session done, cache cleared, errors) in local SQLite and optionally pushes alerts to your Telegram Bot chat or channel.<br><strong>How:</strong> Press <code>/start</code> once inside your bot chat, enter your Telegram User ID (or <code>-100...</code> channel ID), pick event toggles, save, and tap <strong>Test Bot Push</strong>.<br><strong>Privacy:</strong> Bot Tokens are automatically redacted and never included in alert logs."
  },
  storage_breakdown: {
    title: "Disk Space Breakdown & Safe Cleanup",
    body: "<strong>What:</strong> Shows exact bytes used across uploads, active queue (protected), thumbnails, session reports, logs, SQLite DB, auth sessions, config, and macOS <code>venv/</code>.<br><strong>Safety:</strong> Individual buttons never delete active/queued uploads, auth sessions, config.json, or original folders on disk. <strong>Vacuum DB</strong> compacts unused SQLite space while preserving all history."
  },
  speed_tuning: {
    title: "MTProto Speed Tuning",
    body: "<strong>What:</strong> Controls parallel chunk workers (<code>1–24</code>), TCP sockets per file (<code>1–8</code>), and global in-flight chunk RPCs (<code>4–24</code>).<br><strong>Why:</strong> On high-latency links (~250 ms ping), raising Global RPCs from 12 to 16–24 multiplies throughput.<br><strong>Risk:</strong> Too high may trigger Telegram FloodWaits; the engine automatically pauses and backs off safely."
  }
};

function openHelp(topicKey) {
  const modal = document.getElementById("help-modal");
  const titleEl = document.getElementById("help-modal-title");
  const bodyEl = document.getElementById("help-modal-body");
  if (!modal || !titleEl || !bodyEl) return;
  const info = HELP_TOPICS[topicKey] || { title: "Help", body: "No additional help entry for this topic yet." };
  titleEl.innerText = `❓ ${info.title}`;
  bodyEl.innerHTML = info.body;
  modal.style.display = "flex";
}

function closeHelp() {
  const modal = document.getElementById("help-modal");
  if (modal) modal.style.display = "none";
}

function openAboutModal(section = null) {
  const modal = document.getElementById("about-modal");
  if (!modal) {
    switchTab("settings");
    return;
  }
  modal.style.display = "flex";
  if (section === "history") {
    const det = document.getElementById("about-modal-history");
    if (det) {
      det.open = true;
      det.scrollIntoView({ behavior: "smooth", block: "nearest" });
    }
  } else if (section === "recent") {
    document.getElementById("about-modal-recent")?.scrollIntoView({ behavior: "smooth", block: "nearest" });
  } else if (section === "tips") {
    document.getElementById("about-modal-tips")?.scrollIntoView({ behavior: "smooth", block: "nearest" });
  }
}

function closeAboutModal() {
  const modal = document.getElementById("about-modal");
  if (modal) modal.style.display = "none";
}

function openUserGuideModal() {
  const modal = document.getElementById("user-guide-modal");
  if (modal) modal.style.display = "flex";
}

function closeUserGuideModal() {
  const modal = document.getElementById("user-guide-modal");
  if (modal) modal.style.display = "none";
}

function openJoinModal() {
  const modal = document.getElementById("join-modal");
  if (!modal) return;
  const chatInput = document.getElementById("join-tg-chat-input");
  const curTarget = document.getElementById("target-chat-input")?.value?.trim() || localStorage.getItem("tg_default_target_chat") || "";
  if (chatInput && !chatInput.value.trim() && curTarget) chatInput.value = curTarget;
  modal.style.display = "flex";
}

function closeJoinModal() {
  const modal = document.getElementById("join-modal");
  if (modal) modal.style.display = "none";
}

async function runJoinLocal() {
  const dirVal = (document.getElementById("join-local-dir-input")?.value || "").trim();
  const outVal = (document.getElementById("join-local-out-input")?.value || "").trim();
  const statusEl = document.getElementById("join-local-status");
  if (!dirVal) {
    showToast("Enter the folder containing .part001, .part002... files first.", "warning");
    return;
  }
  if (statusEl) statusEl.innerText = "⏳ Joining parts & checking SHA-256...";
  try {
    const res = await fetch("/api/join-local", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ parts_dir: dirVal, output_path: outVal || null })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Join failed");
    const ver = data.verified ? "✅ SHA-256 VERIFIED" : "ℹ️ Joined (no RESTORE_INFO.txt)";
    if (statusEl) statusEl.innerText = `${ver} • Saved: ${data.output_path} (${formatBytes(data.total_bytes)}, ${data.parts_count} parts)`;
    showToast(`Joined ${data.file_name} (${formatBytes(data.total_bytes)})!`, "success");
  } catch (e) {
    if (statusEl) statusEl.innerText = `❌ ${e.message}`;
    showToast(`Join failed: ${e.message}`, "error");
  }
}

async function scanTelegramSplitSets() {
  const chatVal = (document.getElementById("join-tg-chat-input")?.value || "").trim();
  const listEl = document.getElementById("join-tg-list");
  if (!chatVal) {
    showToast("Enter a Target Chat ID (-100...) or @channel first.", "warning");
    return;
  }
  if (listEl) listEl.innerHTML = "Scanning Telegram chat for split archives...";
  try {
    const res = await fetch(`/api/telegram/split-groups?target_chat=${encodeURIComponent(chatVal)}&limit=500`);
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Scan failed");
    const sets = data.split_sets || [];
    if (sets.length === 0) {
      listEl.innerHTML = `<div>No <code>.partNNN</code> split sets found in recent messages of this chat.</div>`;
      return;
    }
    listEl.innerHTML = sets.map(s => `
      <div style="display:flex;justify-content:space-between;align-items:center;gap:0.5rem;background:var(--bg-card);border:1px solid var(--border-color);border-radius:6px;padding:0.55rem 0.7rem;flex-wrap:wrap;">
        <div>
          <div style="font-weight:600;color:var(--text-primary);">${escapeHtml(s.base_name)}</div>
          <div style="font-size:0.72rem;color:var(--text-secondary);">${s.parts_count} part(s) • ${formatBytes(s.total_bytes)} ${s.has_restore_info ? "• ✅ SHA-256 Restore Info" : ""}</div>
        </div>
        <button type="button" class="btn btn-primary btn-sm" onclick='runDownloadAndJoin(${JSON.stringify(chatVal)}, ${JSON.stringify(s.base_name)}, this)'>⬇️ Download &amp; Join</button>
      </div>
    `).join("");
  } catch (e) {
    if (listEl) listEl.innerHTML = `<div style="color:var(--accent-red);">❌ ${escapeHtml(e.message)}</div>`;
  }
}

async function runDownloadAndJoin(targetChat, baseName, btnEl) {
  const outDir = (document.getElementById("join-tg-outdir-input")?.value || "").trim();
  const listEl = document.getElementById("join-tg-list");
  if (btnEl) {
    btnEl.disabled = true;
    btnEl.innerText = "⏳ Downloading...";
  }
  showToast(`Downloading & joining ${baseName}...`, "info");
  try {
    const res = await fetch("/api/telegram/download-and-join", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ target_chat: targetChat, base_name: baseName, output_dir: outDir })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Download & join failed");
    const ver = data.verified ? "✅ SHA-256 VERIFIED" : "Joined";
    if (listEl) {
      const note = document.createElement("div");
      note.style.cssText = "color:var(--accent-green);font-size:0.78rem;padding:0.4rem 0;";
      note.innerText = `${ver}: ${data.output_path} (${formatBytes(data.total_bytes)})`;
      listEl.prepend(note);
    }
    showToast(`Rebuilt ${data.file_name} (${formatBytes(data.total_bytes)})!`, "success");
  } catch (e) {
    showToast(`Download & join failed: ${e.message}`, "error");
  } finally {
    if (btnEl) {
      btnEl.disabled = false;
      btnEl.innerText = "⬇️ Download & Join";
    }
  }
}

function restoreSavedDestination(serverChat = "", serverTitle = "") {
  const savedChat = (localStorage.getItem("tg_default_target_chat") || serverChat || "").trim();
  const savedTitle = (localStorage.getItem("tg_default_chat_title") || serverTitle || "").trim();
  const targetInput = document.getElementById("target-chat-input");
  const select = document.getElementById("dialog-select");
  if (savedChat && targetInput && !targetInput.value.trim()) {
    targetInput.value = savedChat;
    lastDestinationSaved = savedChat;
  }
  if (savedChat && select && select.options.length > 1) {
    const matchIdx = Array.from(select.options).findIndex(o => String(o.value) === savedChat);
    if (matchIdx > 0) select.selectedIndex = matchIdx;
  }
  if (savedChat && !localStorage.getItem("tg_default_target_chat")) {
    localStorage.setItem("tg_default_target_chat", savedChat);
    if (savedTitle) localStorage.setItem("tg_default_chat_title", savedTitle);
  }
}

function persistSelectedDestination(targetChat, chatTitle = "") {
  const cleanChat = String(targetChat || "").trim();
  if (!cleanChat) return;
  localStorage.setItem("tg_default_target_chat", cleanChat);
  if (chatTitle) localStorage.setItem("tg_default_chat_title", String(chatTitle).trim());
  if (cleanChat !== lastDestinationSaved) {
    lastDestinationSaved = cleanChat;
    fetch("/api/preferences/destination", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ target_chat: cleanChat, chat_title: String(chatTitle || "").trim() })
    }).catch(() => {});
  }
}

function getUploadSortOrder() {
  const el = document.getElementById("upload-sort-select");
  return el ? (el.value || "selected") : "selected";
}

function initUploadSortOrder() {
  const el = document.getElementById("upload-sort-select");
  if (!el) return;
  const saved = localStorage.getItem("tg_upload_sort_order");
  if (saved && [...el.options].some(o => o.value === saved)) {
    el.value = saved;
  }
}

function handleUploadSortChanged() {
  const order = getUploadSortOrder();
  localStorage.setItem("tg_upload_sort_order", order);
  renderSelectedFiles();
  const localInput = document.getElementById("local-path-input");
  if (localInput && localInput.value.trim()) {
    scanLocalPath();
  }
}

function getSortedSelectedFiles() {
  const order = getUploadSortOrder();
  const list = [...selectedFiles];
  if (order === "selected") return list;
  const cmpName = (a, b) => (a.name || "").localeCompare(b.name || "", undefined, { numeric: true, sensitivity: "base" });
  switch (order) {
    case "name_asc": return list.sort(cmpName);
    case "name_desc": return list.sort((a, b) => cmpName(b, a));
    case "date_asc": return list.sort((a, b) => ((a.lastModified || 0) - (b.lastModified || 0)) || cmpName(a, b));
    case "date_desc": return list.sort((a, b) => ((b.lastModified || 0) - (a.lastModified || 0)) || cmpName(a, b));
    case "size_asc": return list.sort((a, b) => ((a.size || 0) - (b.size || 0)) || cmpName(a, b));
    case "size_desc": return list.sort((a, b) => ((b.size || 0) - (a.size || 0)) || cmpName(a, b));
    default: return list;
  }
}

function applyTopBarPinState(isPinned) {
  const bar = document.getElementById("top-sticky-bar");
  const btn = document.getElementById("btn-pin-topbar");
  if (bar) {
    bar.classList.toggle("is-pinned", isPinned);
  }
  if (btn) {
    btn.classList.toggle("is-pinned", isPinned);
    btn.innerText = isPinned ? "📌 Pinned" : "📍 Pin Top Bar";
    btn.title = isPinned
      ? "Top bar, live stats, and tabs are frozen while scrolling (click to unpin)"
      : "Top bar scrolls with page (click to pin/freeze at top)";
  }
}

function initTopBarPin() {
  const saved = localStorage.getItem("tg_topbar_pinned");
  const isPinned = saved === null ? true : saved === "true";
  applyTopBarPinState(isPinned);
}

function toggleTopBarPin() {
  const bar = document.getElementById("top-sticky-bar");
  const nextPinned = !(bar && bar.classList.contains("is-pinned"));
  localStorage.setItem("tg_topbar_pinned", String(nextPinned));
  applyTopBarPinState(nextPinned);
  showToast(nextPinned ? "Top options & stats pinned to top." : "Top options & stats unpinned.", "info");
}

if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", initApp);
} else {
  initApp();
}

// Periodic status check & refresh when tab becomes active
setInterval(checkStatus, 6000);
window.addEventListener("focus", () => {
  checkStatus();
  fetchDialogs();
  fetchTasks();
});

// Toast Notifications
function showToast(message, type = "info") {
  const container = document.getElementById("toast-container");
  if (!container) return;
  const toast = document.createElement("div");
  toast.className = `toast ${type}`;
  toast.innerText = message;
  container.appendChild(toast);
  setTimeout(() => {
    toast.style.opacity = "0";
    toast.style.transform = "translateX(100%)";
    setTimeout(() => toast.remove(), 300);
  }, 4000);
}

// Tab Switching
function switchTab(tabId) {
  document.querySelectorAll(".tab-btn").forEach(btn => btn.classList.remove("active"));
  document.querySelectorAll(".tab-content").forEach(c => c.classList.remove("active"));

  if (tabId === "upload") {
    document.querySelector(".tab-btn:nth-child(1)").classList.add("active");
    document.getElementById("tab-upload").classList.add("active");
    fetchDialogs(false);
  } else if (tabId === "queue") {
    document.querySelector(".tab-btn:nth-child(2)").classList.add("active");
    document.getElementById("tab-queue").classList.add("active");
    fetchTasks();
    loadCacheStats();
  } else if (tabId === "settings") {
    document.querySelector(".tab-btn:nth-child(3)").classList.add("active");
    document.getElementById("tab-settings").classList.add("active");
    loadSettings();
    loadCacheStats();
  }
}

// Dropzone & Multiple File/Folder Handling
function setupDropzone() {
  const dropzone = document.getElementById("dropzone");
  const miniDropzone = document.getElementById("mini-dropzone");
  const dropTargets = [dropzone, miniDropzone].filter(Boolean);

  // Prevent browser from navigating away or opening dropped files anywhere on the page
  window.addEventListener("dragover", (e) => {
    e.preventDefault();
    e.stopPropagation();
  });
  window.addEventListener("drop", (e) => {
    e.preventDefault();
    e.stopPropagation();
  });

  dropTargets.forEach(target => {
    let dragCounter = 0;

    target.addEventListener("dragenter", (e) => {
      e.preventDefault();
      e.stopPropagation();
      dragCounter++;
      target.classList.add("dragover");
    });

    target.addEventListener("dragover", (e) => {
      e.preventDefault();
      e.stopPropagation();
      e.dataTransfer.dropEffect = "copy";
      target.classList.add("dragover");
    });

    target.addEventListener("dragleave", (e) => {
      e.preventDefault();
      e.stopPropagation();
      dragCounter--;
      if (dragCounter <= 0) {
        dragCounter = 0;
        target.classList.remove("dragover");
      }
    });

    target.addEventListener("drop", async (e) => {
      e.preventDefault();
      e.stopPropagation();
      dragCounter = 0;
      target.classList.remove("dragover");

      console.log("Drop event triggered. Inspecting dataTransfer...");

      // 1. Immediately and synchronously grab raw files list before any await
      const directFiles = Array.from(e.dataTransfer.files || []);

      // 2. Synchronously extract entries from items before any async boundary
      const entries = [];
      if (e.dataTransfer.items && e.dataTransfer.items.length > 0) {
        for (let i = 0; i < e.dataTransfer.items.length; i++) {
          const item = e.dataTransfer.items[i];
          if (item && item.webkitGetAsEntry) {
            try {
              const entry = item.webkitGetAsEntry();
              if (entry) entries.push(entry);
            } catch (err) {
              console.warn("webkitGetAsEntry error:", err);
            }
          }
        }
      }

      // 3. If directory entries exist, recursively traverse them
      if (entries.length > 0) {
        showToast("Scanning dropped files and folders...", "info");
        try {
          const fileLists = await Promise.all(entries.map(entry => scanEntryRecursively(entry)));
          const extracted = fileLists.flat(Infinity).filter(f => f && f.name && f.size > 0);
          if (extracted.length > 0) {
            handleFilesSelected(extracted);
            return;
          }
        } catch (err) {
          console.warn("Entry traversal error, falling back to direct files:", err);
        }
      }

      // 4. Fallback to direct files
      if (directFiles.length > 0) {
        handleFilesSelected(directFiles);
      } else {
        showToast("No uploadable files found in the dropped item.", "warning");
      }
    });
  });
}

// Recursively traverse dropped directories and files
async function scanEntryRecursively(entry) {
  if (!entry) return [];
  if (entry.isFile) {
    return new Promise(resolve => {
      entry.file(
        file => resolve([file]),
        err => {
          console.warn("Could not read file entry:", err);
          resolve([]);
        }
      );
    });
  } else if (entry.isDirectory) {
    const dirReader = entry.createReader();
    const readEntriesBatch = () => new Promise(resolve => {
      dirReader.readEntries(
        entries => resolve(entries || []),
        err => {
          console.warn("Could not read directory batch:", err);
          resolve([]);
        }
      );
    });

    let allEntries = [];
    let batch = await readEntriesBatch();
    while (batch.length > 0) {
      allEntries.push(...batch);
      batch = await readEntriesBatch();
    }

    const subPromises = allEntries.map(child => scanEntryRecursively(child));
    const subFiles = await Promise.all(subPromises);
    return subFiles.flat(Infinity);
  }
  return [];
}

function handleFilesSelected(fileList) {
  if (!fileList || fileList.length === 0) return;
  
  let addedCount = 0;
  for (let i = 0; i < fileList.length; i++) {
    const f = fileList[i];
    if (!f || !f.name) continue;
    // Avoid exact duplicate additions by name & size
    const exists = selectedFiles.some(x => x.name === f.name && x.size === f.size);
    if (!exists) {
      selectedFiles.push(f);
      addedCount++;
    }
  }

  // Clear local path input to avoid ambiguity
  const localInput = document.getElementById("local-path-input");
  if (localInput) localInput.value = "";
  const preview = document.getElementById("local-scan-preview");
  if (preview) preview.style.display = "none";

  renderSelectedFiles();
  debounceCheckDuplicates();

  if (addedCount > 0) {
    showToast(`Added ${addedCount} file${addedCount > 1 ? 's' : ''} to upload queue! Total: ${selectedFiles.length}`, "success");
  } else {
    showToast("Selected files are already queued.", "info");
  }
}

function renderSelectedFiles() {
  const card = document.getElementById("selected-files-card");
  const list = document.getElementById("selected-files-list");
  const summary = document.getElementById("selected-summary");
  const totalSize = document.getElementById("selected-total-size");
  const dropzone = document.getElementById("dropzone");
  const dupBanner = document.getElementById("selected-duplicates-banner");
  const dupCountSpan = document.getElementById("dup-banner-count");

  if (!card || !list || !dropzone) return;

  if (selectedFiles.length === 0) {
    card.style.display = "none";
    dropzone.style.display = "block";
    if (dupBanner) dupBanner.style.display = "none";
    return;
  }

  card.style.display = "flex";
  dropzone.style.display = "none";

  const totalBytes = selectedFiles.reduce((acc, f) => acc + (f.size || 0), 0);
  summary.innerText = `${selectedFiles.length} file${selectedFiles.length > 1 ? 's' : ''} queued`;
  totalSize.innerText = `(${formatBytes(totalBytes)})`;

  // Count exact duplicates
  let exactDupCount = 0;

  list.innerHTML = getSortedSelectedFiles().map((f, displayIdx) => {
    const idx = selectedFiles.indexOf(f);
    const modDateStr = f.lastModified ? new Date(f.lastModified).toLocaleDateString() : "";
    const icon = getFileIcon(f.name, "auto");
    const key = `${f.name}::${f.size}`;
    const dupMatch = duplicateMatches[key];

    let badgeHtml = "";
    let itemStyle = "background: var(--bg-card); border: 1px solid var(--border-color);";

    if (dupMatch) {
      if (dupMatch.status === "exact_duplicate") {
        exactDupCount++;
        itemStyle = "background: rgba(239, 68, 68, 0.08); border: 1px solid rgba(239, 68, 68, 0.35);";
        const msgRef = dupMatch.matched_with?.message_id ? `#${dupMatch.matched_with.message_id}` : 'In Group';
        badgeHtml = `<span style="background: rgba(239, 68, 68, 0.2); color: var(--accent-red); padding: 1px 6px; border-radius: 4px; font-size: 0.7rem; font-weight: 600; white-space: nowrap; flex-shrink: 0;">⚠️ In Group (${msgRef})</span>`;
      } else if (dupMatch.status === "same_name_diff_size") {
        itemStyle = "background: rgba(245, 158, 11, 0.08); border: 1px solid rgba(245, 158, 11, 0.35);";
        badgeHtml = `<span style="background: rgba(245, 158, 11, 0.2); color: var(--accent-amber); padding: 1px 6px; border-radius: 4px; font-size: 0.7rem; font-weight: 600; white-space: nowrap; flex-shrink: 0;">⚡ Name match</span>`;
      } else if (dupMatch.status === "same_size_diff_name") {
        badgeHtml = `<span style="background: rgba(59, 130, 246, 0.15); color: var(--tg-blue); padding: 1px 6px; border-radius: 4px; font-size: 0.7rem; font-weight: 600; white-space: nowrap; flex-shrink: 0;">ℹ️ Size match</span>`;
      }
    }

    const autoSplitEnabled = document.getElementById("auto-split-checkbox")?.checked ?? true;
    const isOversized = f.size > splitLimitBytes;
    const splitPartsEst = isOversized ? Math.max(2, Math.ceil(f.size / splitLimitBytes)) : 0;
    const splitBadgeHtml = isOversized
      ? (autoSplitEnabled
          ? `<span style="background: rgba(139, 92, 246, 0.2); color: var(--accent-purple); padding: 1px 6px; border-radius: 4px; font-size: 0.7rem; font-weight: 600; white-space: nowrap; flex-shrink: 0;">✂️ ~${splitPartsEst} parts</span>`
          : `<span style="background: rgba(245, 158, 11, 0.2); color: var(--accent-amber); padding: 1px 6px; border-radius: 4px; font-size: 0.7rem; font-weight: 600; white-space: nowrap; flex-shrink: 0;">⚠️ > Free Limit</span>`)
      : "";

    return `
      <div style="display: flex; align-items: center; justify-content: space-between; padding: 0.4rem 0.65rem; border-radius: var(--radius-sm); ${itemStyle} font-size: 0.8rem; gap: 0.5rem; min-width: 0;">
        <div style="display: flex; align-items: center; gap: 0.4rem; overflow: hidden; white-space: nowrap; min-width: 0; flex: 1;">
          <span class="seq-badge">#${displayIdx + 1}</span>
          <span style="flex-shrink: 0;">${icon}</span>
          <span style="font-weight: 500; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; flex: 1;" title="${escapeHtml(f.name)}">${escapeHtml(f.name)}</span>
          <span style="font-size: 0.72rem; color: var(--text-secondary); white-space: nowrap; flex-shrink: 0;">(${formatBytes(f.size)}${modDateStr ? ` • ${modDateStr}` : ""})</span>
          ${splitBadgeHtml}
          ${badgeHtml}
        </div>
        <button type="button" onclick="removeSelectedFile(${idx})" style="background: none; border: none; color: var(--accent-red); cursor: pointer; font-size: 0.9rem; padding: 2px 6px; flex-shrink: 0;" title="Remove this file">✕</button>
      </div>
    `;
  }).join("");

  // Update duplicate banner in card
  if (dupBanner) {
    if (exactDupCount > 0) {
      dupBanner.style.display = "flex";
      if (dupCountSpan) dupCountSpan.innerText = `${exactDupCount} file${exactDupCount > 1 ? 's' : ''}`;
    } else {
      dupBanner.style.display = "none";
    }
  }
}

function removeSelectedFile(index) {
  selectedFiles.splice(index, 1);
  renderSelectedFiles();
  debounceCheckDuplicates();
}

function clearSelectedFiles() {
  selectedFiles = [];
  duplicateMatches = {};
  const fileInput = document.getElementById("file-input");
  const folderInput = document.getElementById("folder-input");
  if (fileInput) fileInput.value = "";
  if (folderInput) folderInput.value = "";
  renderSelectedFiles();
}

// Remove files from active selection that are already exact duplicates in Telegram
function removeDuplicateSelectedFiles() {
  const beforeCount = selectedFiles.length;
  selectedFiles = selectedFiles.filter(f => {
    const key = `${f.name}::${f.size}`;
    const match = duplicateMatches[key];
    return !(match && match.status === "exact_duplicate");
  });
  const removed = beforeCount - selectedFiles.length;
  if (removed > 0) {
    showToast(`Removed ${removed} duplicate file${removed > 1 ? 's' : ''} from upload queue!`, "info");
  }
  renderSelectedFiles();
  debounceCheckDuplicates();
}

// Debounced Duplicate Verification
function debounceCheckDuplicates() {
  clearTimeout(duplicateCheckDebounceTimer);
  duplicateCheckDebounceTimer = setTimeout(checkDuplicatesForSelectedFiles, 350);
}

async function checkDuplicatesForSelectedFiles() {
  const targetChat = (document.getElementById("target-chat-input")?.value || "").trim();
  const dupBanner = document.getElementById("selected-duplicates-banner");

  if (!targetChat || selectedFiles.length === 0) {
    duplicateMatches = {};
    if (dupBanner) dupBanner.style.display = "none";
    renderSelectedFiles();
    return;
  }

  try {
    const payload = {
      target_chat: targetChat,
      files: selectedFiles.map(f => ({ name: f.name, size: f.size }))
    };

    const res = await fetch("/api/check-duplicates", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload)
    });

    if (!res.ok) return;
    const data = await res.json();

    duplicateMatches = {};
    if (data.file_matches) {
      data.file_matches.forEach(m => {
        if (m.file && m.file.name) {
          const key = `${m.file.name}::${m.file.size}`;
          duplicateMatches[key] = m;
        }
      });
    }

    renderSelectedFiles();
  } catch (err) {
    console.warn("Duplicate check error:", err);
  }
}

// Duplicate Scanner Modal
async function openDuplicateScannerModal() {
  const modal = document.getElementById("duplicate-modal");
  const body = document.getElementById("duplicate-modal-body");
  const targetChat = (document.getElementById("target-chat-input")?.value || "").trim();

  if (!targetChat) {
    showToast("Please select or enter a destination chat first.", "warning");
    return;
  }

  if (modal) modal.style.display = "flex";
  if (body) {
    body.innerHTML = `
      <div style="text-align: center; padding: 2.5rem 1rem;">
        <div style="font-size: 2.2rem; margin-bottom: 0.75rem;">🔄</div>
        <div style="font-weight: 600; font-size: 1rem; color: var(--text-primary); margin-bottom: 0.25rem;">
          Scanning Group Media &amp; Upload History...
        </div>
        <div style="font-size: 0.8rem; color: var(--text-secondary);">
          Checking Telegram group dialog and indexed uploads for target: <code>${escapeHtml(targetChat)}</code>
        </div>
      </div>
    `;
  }

  try {
    const res = await fetch("/api/check-duplicates", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        target_chat: targetChat,
        files: selectedFiles.map(f => ({ name: f.name, size: f.size }))
      })
    });

    if (!res.ok) {
      const err = await res.json();
      throw new Error(err.detail || `Server returned ${res.status}`);
    }

    const data = await res.json();
    renderDuplicateModalContent(data);
  } catch (err) {
    if (body) {
      body.innerHTML = `
        <div style="padding: 1.5rem; background: rgba(239, 68, 68, 0.1); border-radius: var(--radius-sm); border: 1px solid rgba(239, 68, 68, 0.3); color: var(--accent-red); font-size: 0.85rem;">
          <strong>Error scanning duplicates:</strong> ${escapeHtml(err.message)}
        </div>
      `;
    }
  }
}

function closeDuplicateScannerModal() {
  const modal = document.getElementById("duplicate-modal");
  if (modal) modal.style.display = "none";
}

function renderDuplicateModalContent(data) {
  const body = document.getElementById("duplicate-modal-body");
  if (!body) return;

  const totalFiles = data.total_known_files_in_group || 0;
  const internalDups = data.internal_duplicates || [];
  const allMatches = data.file_matches || [];
  const selectedDups = allMatches.filter(m => m.status === "exact_duplicate");
  const nearDups = allMatches.filter(m => m.status === "same_name_diff_size" || m.status === "same_size_diff_name");
  const targetChat = data.target_chat || "";

  let html = `
    <div style="display: flex; flex-direction: column; gap: 1rem;">
      
      <!-- Stats Overview Cards -->
      <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(130px, 1fr)); gap: 0.75rem;">
        <div style="background: var(--bg-card); padding: 0.75rem; border-radius: var(--radius-sm); border: 1px solid var(--border-color); text-align: center;">
          <div style="font-size: 0.72rem; color: var(--text-muted); text-transform: uppercase;">Indexed Files</div>
          <div style="font-size: 1.35rem; font-weight: 700; color: var(--tg-blue); margin-top: 2px;">${totalFiles}</div>
          <div style="font-size: 0.7rem; color: var(--text-secondary); margin-top: 2px;">Uploaded to this group</div>
        </div>

        <div style="background: var(--bg-card); padding: 0.75rem; border-radius: var(--radius-sm); border: 1px solid var(--border-color); text-align: center;">
          <div style="font-size: 0.72rem; color: var(--text-muted); text-transform: uppercase;">Internal Duplicates</div>
          <div style="font-size: 1.35rem; font-weight: 700; color: ${internalDups.length > 0 ? 'var(--accent-red)' : 'var(--accent-green)'}; margin-top: 2px;">
            ${internalDups.length}
          </div>
          <div style="font-size: 0.7rem; color: var(--text-secondary); margin-top: 2px;">Duplicate copies in group</div>
        </div>

        <div style="background: var(--bg-card); padding: 0.75rem; border-radius: var(--radius-sm); border: 1px solid var(--border-color); text-align: center;">
          <div style="font-size: 0.72rem; color: var(--text-muted); text-transform: uppercase;">Queue Matches</div>
          <div style="font-size: 1.35rem; font-weight: 700; color: ${selectedDups.length > 0 ? 'var(--accent-amber)' : 'var(--accent-green)'}; margin-top: 2px;">
            ${selectedDups.length}
          </div>
          <div style="font-size: 0.7rem; color: var(--text-secondary); margin-top: 2px;">Already in group</div>
        </div>
      </div>
  `;

  // Notice about bot privacy if present
  if (data.error_notice) {
    html += `
      <div style="padding: 0.65rem 0.85rem; background: rgba(59, 130, 246, 0.08); border-left: 3px solid var(--tg-blue); border-radius: 4px; font-size: 0.78rem; color: var(--text-secondary);">
        ℹ️ <strong>Group Media History:</strong> Deduplication is powered by your local indexed database (<strong>${data.db_history_count}</strong> completed uploads) which tracks every single file sent to this group with exact byte-size and filename matching.
      </div>
    `;
  }

  // Section 1: Queue Duplicates (if files are currently queued)
  if (selectedFiles.length > 0) {
    html += `
      <div style="background: var(--bg-card); border-radius: var(--radius-sm); border: 1px solid var(--border-color); padding: 0.85rem;">
        <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 0.6rem; flex-wrap: wrap; gap: 0.5rem;">
          <strong style="font-size: 0.88rem;">Queued Files Verification (${selectedFiles.length} files)</strong>
          ${selectedDups.length > 0 ? `
            <button type="button" class="btn btn-secondary btn-sm" onclick="removeDuplicateSelectedFiles(); openDuplicateScannerModal();" style="font-size: 0.75rem; padding: 2px 8px;">
              ⚡ Skip ${selectedDups.length} Duplicates from Queue
            </button>
          ` : (nearDups.length > 0
            ? `<span style="font-size: 0.75rem; color: var(--accent-amber); font-weight: 600;">⚠️ ${nearDups.length} Possible Match${nearDups.length > 1 ? 'es' : ''} Found</span>`
            : `<span style="font-size: 0.75rem; color: var(--accent-green); font-weight: 600;">✅ All Queued Files are New</span>`)}
        </div>

        <div style="max-height: 140px; overflow-y: auto; display: flex; flex-direction: column; gap: 4px;">
          ${allMatches.map(m => {
            const isDup = m.status === 'exact_duplicate';
            const isNear = m.status === 'same_name_diff_size' || m.status === 'same_size_diff_name';
            const bg = isDup ? 'rgba(239, 68, 68, 0.08)' : (isNear ? 'rgba(245, 158, 11, 0.08)' : 'var(--bg-secondary)');
            const icon = isDup ? '⚠️' : (isNear ? '⚡' : '✅');
            const clr = isDup ? 'var(--accent-red)' : (isNear ? 'var(--accent-amber)' : 'var(--accent-green)');
            return `
              <div style="display: flex; align-items: center; justify-content: space-between; padding: 0.35rem 0.6rem; background: ${bg}; border-radius: 4px; font-size: 0.78rem; gap: 0.5rem;">
                <div style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap; flex: 1;">
                  <span>${icon}</span>
                  <span style="font-weight: 500;">${escapeHtml(m.file.name)}</span>
                  <span style="opacity: 0.7; font-size: 0.72rem;">(${formatBytes(m.file.size)})</span>
                </div>
                <span style="font-size: 0.72rem; color: ${clr}; font-weight: 600; white-space: nowrap;">
                  ${escapeHtml(m.reason)}
                </span>
              </div>
            `;
          }).join('')}
        </div>
      </div>
    `;
  }

  // Section 2: Internal duplicates inside group
  if (internalDups.length > 0) {
    html += `
      <div style="background: var(--bg-card); border-radius: var(--radius-sm); border: 1px solid rgba(239, 68, 68, 0.3); padding: 0.85rem;">
        <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 0.6rem;">
          <strong style="font-size: 0.88rem; color: var(--accent-red);">
            ⚠️ Duplicate Copies Found in Group (${internalDups.length})
          </strong>
        </div>
        <div style="max-height: 160px; overflow-y: auto; display: flex; flex-direction: column; gap: 6px;">
          ${internalDups.map(dup => {
            const extraMsgs = dup.messages.slice(1).map(m => m.message_id).filter(Boolean);
            return `
              <div style="padding: 0.5rem 0.65rem; background: var(--bg-secondary); border-radius: 4px; font-size: 0.78rem; display: flex; justify-content: space-between; align-items: center; gap: 0.5rem;">
                <div>
                  <div style="font-weight: 600;">${escapeHtml(dup.file_name)} (${formatBytes(dup.file_size)})</div>
                  <div style="color: var(--text-secondary); font-size: 0.72rem; margin-top: 2px;">
                    Appears ${dup.occurrences} times &bull; Message IDs: ${dup.messages.map(m => '#' + (m.message_id || 'DB')).join(', ')}
                  </div>
                </div>
                ${extraMsgs.length > 0 ? `
                  <button type="button" class="btn btn-danger btn-sm" onclick="deleteDuplicateMessages('${escapeHtml(targetChat)}', [${extraMsgs.join(',')}])" style="font-size: 0.72rem; padding: 2px 7px; white-space: nowrap;">
                    🗑 Remove Extra Copy
                  </button>
                ` : ''}
              </div>
            `;
          }).join('')}
        </div>
      </div>
    `;
  } else {
    html += `
      <div style="padding: 0.85rem; background: rgba(16, 185, 129, 0.08); border: 1px solid rgba(16, 185, 129, 0.25); border-radius: var(--radius-sm); font-size: 0.82rem; color: var(--accent-green); display: flex; align-items: center; gap: 0.5rem;">
        <span style="font-size: 1.1rem;">✅</span>
        <div>
          <strong>No Duplicate Copies Found in Group:</strong> All ${totalFiles} files registered in this destination are completely unique!
        </div>
      </div>
    `;
  }

  html += `
      <div style="display: flex; justify-content: flex-end; margin-top: 0.5rem;">
        <button type="button" class="btn btn-secondary btn-sm" onclick="closeDuplicateScannerModal()">
          Close
        </button>
      </div>
    </div>
  `;

  body.innerHTML = html;
}

async function deleteDuplicateMessages(targetChat, messageIds) {
  if (!confirm(`Are you sure you want to delete ${messageIds.length} duplicate message(s) from Telegram?`)) {
    return;
  }
  showToast("Deleting duplicate messages from Telegram...", "info");
  try {
    const res = await fetch("/api/group/delete-messages", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        target_chat: targetChat,
        message_ids: messageIds
      })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to delete messages");

    showToast(`Successfully deleted ${data.deleted_count} duplicate message(s)!`, "success");
    openDuplicateScannerModal();
  } catch (err) {
    showToast(`Delete failed: ${err.message}`, "error");
  }
}

// Local Server Path / Folder Scanning
function debounceScanLocalPath() {
  clearTimeout(scanDebounceTimer);
  scanDebounceTimer = setTimeout(scanLocalPath, 500);
}

async function scanLocalPath() {
  const pathVal = document.getElementById("local-path-input").value.trim();
  const preview = document.getElementById("local-scan-preview");
  const summary = document.getElementById("local-scan-summary");
  const filesList = document.getElementById("local-scan-files");
  const recursive = document.getElementById("local-recursive-checkbox").checked;

  if (!pathVal) {
    preview.style.display = "none";
    return;
  }

  try {
    const res = await fetch("/api/scan-folder", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ folder_path: pathVal, recursive: recursive, sort_order: getUploadSortOrder() })
    });
    const data = await res.json();
    if (!res.ok) {
      preview.style.display = "block";
      summary.innerHTML = `<span style="color: var(--accent-red);">⚠️ ${escapeHtml(data.detail || "Path not found")}</span>`;
      filesList.innerHTML = "";
      return;
    }

    preview.style.display = "block";
    const typeLabel = data.is_dir ? "Directory" : "Single File";
    summary.innerHTML = `✅ ${typeLabel} with <strong>${data.count}</strong> file${data.count === 1 ? '' : 's'} (${formatBytes(data.total_size)}) ready to queue`;

    if (data.files && data.files.length > 0) {
      filesList.innerHTML = data.files.map((f, idx) => {
        const dt = f.mtime ? new Date(Number(f.mtime) * 1000).toLocaleDateString() : "";
        return `
        <div style="display: flex; align-items: center; gap: 0.35rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;">
          <span class="seq-badge">#${idx + 1}</span>
          <span>📄 ${escapeHtml(f.name)}</span>
          <span style="opacity: 0.7;">(${formatBytes(f.size)}${dt ? ` • ${dt}` : ""})</span>
        </div>`;
      }).join("") + (data.count > data.files.length ? `<div style="font-style: italic; opacity: 0.7;">...showing first ${data.files.length} of ${data.count} files in selected order</div>` : "");
    } else {
      filesList.innerHTML = `<div style="color: var(--accent-amber);">No uploadable files found in this directory.</div>`;
    }
  } catch (err) {
    preview.style.display = "block";
    summary.innerHTML = `<span style="color: var(--accent-red);">Error scanning path: ${escapeHtml(err.message)}</span>`;
    filesList.innerHTML = "";
  }
}

function handleDialogSelected(val) {
  if (val) {
    const select = document.getElementById("dialog-select");
    const title = (select && select.selectedIndex > 0) ? select.options[select.selectedIndex].text : "";
    document.getElementById("target-chat-input").value = val;
    persistSelectedDestination(val, title);
    debounceCheckDuplicates();
  }
}

// Fetch Status & Connection Info
async function checkStatus() {
  const badge = document.getElementById("auth-status-badge");
  const text = document.getElementById("auth-status-text");

  try {
    const res = await fetch("/api/status");
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const data = await res.json();
    isQueuePaused = Boolean(data.queue_paused);
    if (data.config && data.config.split_size_mb) {
      splitLimitBytes = Number(data.config.split_size_mb) * 1024 * 1024;
    }
    if (data.config && data.config.default_target_chat) {
      restoreSavedDestination(data.config.default_target_chat, data.config.default_chat_title || "");
    }
    if (data.config && data.config.speed_limit_mbps !== undefined) {
      syncQosDropdownUI(Number(data.config.speed_limit_mbps || 0));
    }
    const engineSubEl = document.getElementById("stat-engine-sub");
    if (engineSubEl) {
      const sockCount = Math.max(1, Math.min(8, Number(data.config?.parallel_mtproto_sockets || 3)));
      const fileCount = Math.max(1, Math.min(4, Number(data.config?.max_simultaneous_files || 1)));
      const globalRpcs = Math.max(4, Math.min(24, Number(data.config?.max_global_rpcs || 12)));
      const qosMbps = Number(data.config?.speed_limit_mbps || 0);
      const sockLabel = sockCount > 1 ? `${sockCount}x sockets` : "1x socket";
      const fileLabel = fileCount > 1 ? ` • ${fileCount} files` : "";
      const qosLabel = qosMbps > 0 ? ` • QoS ${qosMbps} MB/s` : "";
      const verLabel = data.app_version ? `v${data.app_version}${data.app_build ? ` (Build ${data.app_build})` : ""}` : "v1.10.0 (Build 17)";
      engineSubEl.innerText = `${sockLabel} • ${globalRpcs} RPCs${fileLabel}${qosLabel} • ${verLabel}`;
    }
    if (typeof data.unread_notifications === "number") {
      updateNotificationBadge(data.unread_notifications);
    }
    if (Array.isArray(data.held_task_ids)) {
      heldTaskIds = new Set(data.held_task_ids.map(x => Number(x)));
    }
    const headerAbout = document.getElementById("header-btn-about");
    if (headerAbout && data.app_version) {
      headerAbout.innerText = `ℹ️ About v${data.app_version}`;
    }
    const aboutVer = document.getElementById("about-version-line");
    const aboutModalVer = document.getElementById("about-modal-version");
    const guideModalVer = document.getElementById("guide-modal-version");
    if (data.app_version) {
      const fullVer = `Version v${data.app_version}${data.app_build ? ` (Build ${data.app_build})` : ""}`;
      if (aboutVer) aboutVer.innerText = fullVer;
      if (aboutModalVer) aboutModalVer.innerText = fullVer;
      if (guideModalVer) guideModalVer.innerText = fullVer;
    }
    const aboutCreator = document.getElementById("about-creator-line");
    const aboutModalCreator = document.getElementById("about-modal-creator");
    if (data.creator && data.creator.display_name) {
      const h = data.creator.handle ? ` (@${data.creator.handle})` : "";
      const cText = `Developed by ${data.creator.display_name}${h}`;
      if (aboutCreator) aboutCreator.innerText = cText;
      if (aboutModalCreator) aboutModalCreator.innerText = cText;
    }
    updateAuthUI(data.auth);
    updateStatsUI(data.stats);
    updateQueueControlsUI(data.stats);
  } catch (err) {
    console.error("Status check failed:", err);
    if (badge && text) {
      badge.className = "status-badge disconnected";
      text.innerText = "Offline (Reconnecting...)";
    }
  }
}

function updateAuthUI(auth) {
  const badge = document.getElementById("auth-status-badge");
  const text = document.getElementById("auth-status-text");
  const logoutContainer = document.getElementById("logout-container");
  const loggedUserName = document.getElementById("logged-user-name");
  const loggedUserSub = document.getElementById("logged-user-sub");

  if (!badge || !text) return;

  const isAuthorizedNow = Boolean(auth && auth.is_authorized && auth.user);
  const becameAuthorized = isAuthorizedNow && lastKnownAuthorized !== true;
  lastKnownAuthorized = isAuthorizedNow;

  if (isAuthorizedNow) {
    badge.className = "status-badge connected";
    const name = auth.user.first_name || auth.user.username || "Connected";
    const role = auth.user.is_bot ? "Bot" : "User";
    text.innerText = `${name} (${role})`;

    if (logoutContainer) logoutContainer.style.display = "block";
    if (loggedUserName) loggedUserName.innerText = name;
    if (loggedUserSub) loggedUserSub.innerText = `@${auth.user.username || auth.user.id} • ${role}`;
    if (becameAuthorized) {
      fetchDialogs(false);
    }
  } else {
    badge.className = "status-badge disconnected";
    text.innerText = (auth && auth.error) ? "Auth Error (Click Settings)" : "Disconnected (Click Settings)";
    if (logoutContainer) logoutContainer.style.display = "none";
  }
}

function updateStatsUI(stats) {
  if (!stats) return;
  const activeEl = document.getElementById("stat-active");
  const activeSubEl = document.getElementById("stat-active-sub");
  const completedEl = document.getElementById("stat-completed");
  const transferredEl = document.getElementById("stat-transferred");
  const queueBadge = document.getElementById("queue-badge");
  const activeCount = stats.active_tasks || 0;
  const pausedCount = stats.paused_tasks || 0;

  if (activeEl) activeEl.innerText = activeCount;
  if (activeSubEl) {
    activeSubEl.innerText = pausedCount > 0
      ? `${pausedCount} paused for later`
      : "Queued, uploading or auto-retrying";
  }
  if (completedEl) completedEl.innerText = stats.completed_tasks || 0;
  if (transferredEl) transferredEl.innerText = formatBytes(stats.total_bytes_transferred || 0);

  if (queueBadge) {
    const totalPending = activeCount + pausedCount;
    if (totalPending > 0) {
      queueBadge.innerText = pausedCount > 0 && activeCount === 0 ? `⏸ ${pausedCount}` : totalPending;
      queueBadge.style.display = "inline-block";
    } else {
      queueBadge.style.display = "none";
    }
  }
}

function updateQueueControlsUI(stats = null) {
  const headerPauseBtn = document.getElementById("header-btn-pause-all");
  const headerResumeBtn = document.getElementById("header-btn-resume-all");
  const pauseAllBtn = document.getElementById("btn-pause-all");
  const resumeAllBtn = document.getElementById("btn-resume-all");
  const banner = document.getElementById("queue-paused-banner");
  const bannerText = document.getElementById("queue-paused-text");

  const activeFromTasks = currentTasks.filter(t => ["uploading", "queued", "retrying"].includes(t.status)).length;
  const pausedFromTasks = currentTasks.filter(t => t.status === "paused").length;
  const activeCount = stats && typeof stats.active_tasks === "number" ? stats.active_tasks : activeFromTasks;
  const pausedCount = stats && typeof stats.paused_tasks === "number" ? stats.paused_tasks : pausedFromTasks;

  [headerPauseBtn, pauseAllBtn].forEach(btn => {
    if (!btn) return;
    btn.style.display = "inline-flex";
    btn.disabled = isQueuePaused && activeCount === 0;
    btn.innerText = (isQueuePaused && activeCount === 0) ? "⏸ Paused" : "⏸ Pause All";
  });
  [headerResumeBtn, resumeAllBtn].forEach(btn => {
    if (!btn) return;
    btn.style.display = "inline-flex";
    btn.disabled = !isQueuePaused && pausedCount === 0;
    btn.innerText = pausedCount > 0 ? `▶ Resume All (${pausedCount})` : "▶ Resume All";
  });
  if (banner) {
    banner.style.display = (isQueuePaused || pausedCount > 0) ? "flex" : "none";
  }
  if (bannerText) {
    bannerText.innerText = pausedCount > 0
      ? `${pausedCount} upload${pausedCount === 1 ? "" : "s"} paused with all uploaded chunks saved. Shift or close anytime and click ▶ Resume All when ready.`
      : "Queue is paused. New or pending uploads will wait until you click ▶ Resume All.";
  }
}

function renderDialogsDropdown(dialogs) {
  const select = document.getElementById("dialog-select");
  const targetInput = document.getElementById("target-chat-input");
  if (!select) return;

  select.innerHTML = '<option value="">-- Choose from your Telegram dialogs --</option>';
  if (!dialogs || dialogs.length === 0) return;

  dialogs.forEach(d => {
    const opt = document.createElement("option");
    opt.value = String(d.id);
    const icon = d.type === "channel" ? "📢" : (d.type === "group" ? "👥" : (d.type === "saved" ? "⭐" : "👤"));
    opt.innerText = `${icon} ${d.title} (${d.type})`;
    select.appendChild(opt);
  });

  const currentVal = (targetInput ? targetInput.value.trim() : "") || (localStorage.getItem("tg_default_target_chat") || "").trim();
  if (currentVal) {
    if (targetInput && !targetInput.value.trim()) targetInput.value = currentVal;
    const matchIdx = Array.from(select.options).findIndex(o => String(o.value) === currentVal);
    if (matchIdx > 0) select.selectedIndex = matchIdx;
  } else if (targetInput) {
    select.selectedIndex = 1;
    targetInput.value = String(dialogs[0].id);
    persistSelectedDestination(String(dialogs[0].id), dialogs[0].title || "");
    debounceCheckDuplicates();
  }
}

// Fetch Dialogs / Chats
async function fetchDialogs(showFeedback = false) {
  const select = document.getElementById("dialog-select");
  const targetInput = document.getElementById("target-chat-input");
  const refreshBtn = document.getElementById("btn-refresh-dialogs");
  if (!select) return;

  if (showFeedback && refreshBtn) {
    refreshBtn.disabled = true;
    refreshBtn.innerText = "⏳";
  }

  try {
    const typedTarget = targetInput ? targetInput.value.trim() : "";
    const url = typedTarget
      ? `/api/dialogs?target_chat=${encodeURIComponent(typedTarget)}`
      : "/api/dialogs";
    const res = await fetch(url);
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const data = await res.json();
    const dialogs = data.dialogs || [];
    renderDialogsDropdown(dialogs);

    if (dialogs.length > 0) {
      if (showFeedback) {
        showToast(`Synced ${dialogs.length} Telegram group(s)/chat(s).`, "success");
      }
    } else if (showFeedback) {
      showToast("No groups found yet. Add your bot to the group, send /start, or enter Chat ID & click + Add.", "warning");
    }
  } catch (err) {
    console.error("Failed to fetch dialogs:", err);
    if (showFeedback) {
      showToast(`Failed to refresh groups: ${err.message}`, "error");
    }
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
      refreshBtn.innerText = "🔄";
    }
  }
}

async function addTargetDialog() {
  const targetInput = document.getElementById("target-chat-input");
  const addBtn = document.getElementById("btn-add-dialog");
  const val = targetInput ? targetInput.value.trim() : "";

  if (!val) {
    showToast("Enter a Chat ID (e.g. -100...), @channel, or group name in the box first, then click + Add.", "warning");
    if (targetInput) targetInput.focus();
    return;
  }

  if (addBtn) {
    addBtn.disabled = true;
    addBtn.innerText = "Adding...";
  }
  try {
    const res = await fetch("/api/dialogs/add", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ target_chat: val })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Could not add group");

    if (data.dialog && data.dialog.id && targetInput) {
      targetInput.value = String(data.dialog.id);
    }
    renderDialogsDropdown(data.dialogs || []);
    debounceCheckDuplicates();
    showToast(`Added "${data.dialog?.title || val}" to dropdown!`, "success");
  } catch (err) {
    showToast(err.message, "error");
  } finally {
    if (addBtn) {
      addBtn.disabled = false;
      addBtn.innerText = "➕ Add";
    }
  }
}

async function removeSelectedDialog() {
  const select = document.getElementById("dialog-select");
  const targetInput = document.getElementById("target-chat-input");
  const selectedId = select && select.selectedIndex > 0 ? select.value : (targetInput ? targetInput.value.trim() : "");
  const selectedLabel = select && select.selectedIndex > 0 ? select.options[select.selectedIndex].text : selectedId;

  if (!selectedId) {
    showToast("Select a group from the dropdown to remove.", "warning");
    return;
  }
  if (!confirm(`Remove "${selectedLabel}" from the dropdown?\n\n(Your upload history and Telegram messages stay safe; you can re-add it anytime.)`)) {
    return;
  }

  try {
    const res = await fetch(`/api/dialogs/${encodeURIComponent(selectedId)}`, { method: "DELETE" });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to remove group");

    if (targetInput && targetInput.value.trim() === String(selectedId)) {
      targetInput.value = "";
    }
    renderDialogsDropdown(data.dialogs || []);
    debounceCheckDuplicates();
    showToast(`Removed "${selectedLabel}" from dropdown.`, "info");
  } catch (err) {
    showToast(err.message, "error");
  }
}

// Live Streaming Notice Toggle
function toggleStreamingNotice() {
  const isDoc = document.getElementById("force-doc-checkbox").checked;
  const mediaType = document.getElementById("media-type-select").value;
  const notice = document.getElementById("streaming-badge-notice");
  if (!notice) return;

  if (isDoc || mediaType === "document") {
    notice.style.background = "rgba(245, 158, 11, 0.1)";
    notice.style.borderColor = "rgba(245, 158, 11, 0.25)";
    notice.style.color = "var(--accent-amber)";
    notice.innerHTML = `<span>📁</span><span><strong>Document Mode:</strong> Sent as an uncompressed file. Telegram will require downloading it before playing.</span>`;
  } else {
    notice.style.background = "rgba(16, 185, 129, 0.1)";
    notice.style.borderColor = "rgba(16, 185, 129, 0.25)";
    notice.style.color = "var(--accent-green)";
    notice.innerHTML = `<span>▶️</span><span><strong>Instant Streaming Enabled:</strong> Media will play inline in the Telegram chat player without downloading the file.</span>`;
  }
}

// Queue Upload Action (Single or Multiple / Folder)
function uploadFileViaStream(file, queryParams, onProgress) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", `/api/upload-stream?${queryParams.toString()}`, true);
    xhr.timeout = 0;

    if (xhr.upload && typeof onProgress === "function") {
      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable && ev.total > 0) {
          onProgress(Math.min(100, Math.round((ev.loaded / ev.total) * 100)));
        }
      };
    }

    xhr.onload = () => {
      let data = {};
      try {
        data = JSON.parse(xhr.responseText || "{}");
      } catch (_) {}
      if (xhr.status >= 200 && xhr.status < 300) {
        resolve(data);
      } else {
        reject(new Error(data.detail || `Upload failed (HTTP ${xhr.status})`));
      }
    };

    xhr.onerror = () => reject(new Error("Network/stream error while staging file."));
    xhr.onabort = () => reject(new Error("Upload cancelled."));
    xhr.send(file);
  });
}

async function queueUpload() {
  const targetChat = document.getElementById("target-chat-input").value.trim();
  const caption = document.getElementById("caption-input").value.trim();
  const mediaType = document.getElementById("media-type-select").value;
  const forceDocument = document.getElementById("force-doc-checkbox").checked;
  const localPath = document.getElementById("local-path-input").value.trim();
  const recursive = document.getElementById("local-recursive-checkbox").checked;
  const skipDuplicatesCheckbox = document.getElementById("skip-duplicates-checkbox");
  const skipDuplicates = skipDuplicatesCheckbox ? skipDuplicatesCheckbox.checked : true;
  const autoSplitCheckbox = document.getElementById("auto-split-checkbox");
  const autoSplit = autoSplitCheckbox ? autoSplitCheckbox.checked : true;
  const splitModeElem = document.getElementById("split-mode-select");
  const splitMode = splitModeElem ? splitModeElem.value : "auto";

  if (!targetChat) {
    showToast("Please select or enter a destination chat/group.", "error");
    return;
  }

  let chatTitle = "";
  const selectElem = document.getElementById("dialog-select");
  if (selectElem && selectElem.selectedIndex > 0 && String(selectElem.value) === String(targetChat)) {
    chatTitle = selectElem.options[selectElem.selectedIndex].text;
  }
  persistSelectedDestination(targetChat, chatTitle);
  const batchSessionId = `session_${new Date().toISOString().replace(/[-:T]/g, "").slice(0, 15).replace(/^(\d{8})(\d{6})/, "$1_$2")}`;

  const btn = document.getElementById("btn-queue-upload");
  const hasOversized = autoSplit && selectedFiles.some(f => f.size > splitLimitBytes);
  btn.disabled = true;
  btn.innerText = hasOversized ? "✂️ Splitting & Queueing..." : "Queueing...";

  try {
    // Priority 1: Browser files selected or dropped — stream each directly without SpooledTemporaryFile copy
    if (selectedFiles.length > 0) {
      let totalQueued = 0;
      let totalSkipped = 0;
      let totalSplitParts = 0;
      let queuePaused = false;
      const totalFiles = selectedFiles.length;
      const filesSnapshot = getSortedSelectedFiles();

      for (let i = 0; i < filesSnapshot.length; i++) {
        const f = filesSnapshot[i];
        const params = new URLSearchParams({
          file_name: f.name,
          file_size: String(f.size || 0),
          target_chat: targetChat,
          caption: caption,
          media_type: mediaType,
          force_document: String(forceDocument),
          skip_duplicates: String(skipDuplicates),
          auto_split: String(autoSplit),
          split_mode: splitMode,
          session_id: batchSessionId,
          sequence_order: String(i + 1)
        });
        if (chatTitle) params.set("chat_title", chatTitle);

        const isOversizedThis = autoSplit && f.size > splitLimitBytes;
        const actionLabel = isOversizedThis ? "✂️ Splitting & Streaming" : "⬆️ Staging";
        btn.innerText = `${actionLabel} (${i + 1}/${totalFiles}): 0%`;

        const data = await uploadFileViaStream(f, params, (pct) => {
          btn.innerText = pct >= 100 && isOversizedThis
            ? `✂️ Finalizing split parts (${i + 1}/${totalFiles})...`
            : `${actionLabel} (${i + 1}/${totalFiles}): ${pct}%`;
        });

        totalQueued += data.queued_count || 0;
        totalSkipped += data.skipped_duplicates_count || 0;
        totalSplitParts += data.split_parts_count || 0;
        queuePaused = Boolean(data.queue_paused);

        // Remove completed file from selectedFiles so partial failures keep remaining files
        const doneIdx = selectedFiles.indexOf(f);
        if (doneIdx !== -1) {
          selectedFiles.splice(doneIdx, 1);
          renderSelectedFiles();
        }
      }

      const splitNote = totalSplitParts > 0 ? ` (${totalSplitParts} split parts <= 1.9 GB)` : "";
      let toastMsg = queuePaused
        ? `Queued ${totalQueued} file${totalQueued > 1 ? 's' : ''}${splitNote} (Queue paused — click ▶ Resume All when ready).`
        : `Queued ${totalQueued} file${totalQueued > 1 ? 's' : ''}${splitNote}! Starting upload...`;
      if (totalSkipped > 0) {
        toastMsg = `Queued ${totalQueued} new file${totalQueued > 1 ? 's' : ''}${splitNote} (${totalSkipped} duplicate${totalSkipped > 1 ? 's' : ''} auto-skipped)`;
      }
      showToast(toastMsg, totalQueued > 0 ? (queuePaused ? "info" : "success") : "info");
      clearSelectedFiles();
    } else if (localPath) {
      // Priority 2: Local server path or folder
      const res = await fetch("/api/upload-local", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          file_path: localPath,
          target_chat: targetChat,
          chat_title: chatTitle,
          caption: caption,
          media_type: mediaType,
          force_document: forceDocument,
          recursive: recursive,
          skip_duplicates: skipDuplicates,
          auto_split: autoSplit,
          split_mode: splitMode,
          sort_order: getUploadSortOrder()
        })
      });
      const data = await res.json();
      if (!res.ok) throw new Error(data.detail || "Failed to queue local files");

      const count = data.queued_count || 0;
      const splitNote = data.split_parts_count > 0 ? ` (${data.split_parts_count} split parts <= 1.9 GB)` : "";
      let toastMsg = data.queue_paused
        ? `Queued ${count} file${count > 1 ? 's' : ''}${splitNote} from local path (Queue paused — click ▶ Resume All when ready).`
        : `Queued ${count} file${count > 1 ? 's' : ''}${splitNote} from local path!`;
      if (data.skipped_duplicates_count > 0) {
        toastMsg = `Queued ${count} new file${count > 1 ? 's' : ''}${splitNote} (${data.skipped_duplicates_count} duplicate${data.skipped_duplicates_count > 1 ? 's' : ''} auto-skipped)`;
      }
      showToast(toastMsg, count > 0 ? (data.queue_paused ? "info" : "success") : "info");
      document.getElementById("local-path-input").value = "";
      document.getElementById("local-scan-preview").style.display = "none";
    } else {
      showToast("Please select files, a folder, or specify a local server path.", "error");
      btn.disabled = false;
      btn.innerText = "🚀 Start / Queue Upload";
      return;
    }

    switchTab("queue");
  } catch (err) {
    showToast(err.message, "error");
  } finally {
    btn.disabled = false;
    btn.innerText = "🚀 Start / Queue Upload";
  }
}

// Fetch Tasks / Queue List
async function fetchTasks() {
  try {
    const res = await fetch("/api/tasks");
    const data = await res.json();
    currentTasks = data.tasks || [];
    if (Array.isArray(data.held_task_ids)) {
      heldTaskIds = new Set(data.held_task_ids.map(x => Number(x)));
    }
    if (typeof data.queue_paused === "boolean") {
      isQueuePaused = data.queue_paused;
    }
    renderTasks();
    updateQueueControlsUI();
  } catch (err) {
    console.error("Failed to fetch tasks:", err);
  }
}

function getTaskSortRank(status) {
  switch (status) {
    case "uploading": return 0;
    case "retrying": return 1;
    case "queued":
    case "pending": return 2;
    case "paused": return 3;
    case "failed": return 4;
    case "completed": return 5;
    case "cancelled": return 6;
    default: return 7;
  }
}

function initQueueViewToggle() {
  const btn = document.getElementById("btn-queue-view-toggle");
  if (btn) btn.innerText = queueViewMode === "table" ? "🃏 Cards View" : "🗂 Compact Table";
}

function toggleQueueViewMode() {
  queueViewMode = queueViewMode === "table" ? "cards" : "table";
  localStorage.setItem("tg_queue_view_mode", queueViewMode);
  initQueueViewToggle();
  renderTasks();
}

function setQueueDateFilter(mode) {
  queueDateFilter = mode;
  if (mode !== "custom") {
    const dp = document.getElementById("queue-date-picker");
    if (dp) dp.value = "";
  }
  document.querySelectorAll("#queue-date-chips .filter-chip").forEach(btn => {
    btn.classList.toggle("is-active", btn.dataset.dateFilter === mode);
  });
  renderTasks();
}

function handleQueueDatePickerChange() {
  const dp = document.getElementById("queue-date-picker");
  if (dp && dp.value) {
    queueDateFilter = "custom";
    document.querySelectorAll("#queue-date-chips .filter-chip").forEach(btn => btn.classList.remove("is-active"));
  } else {
    setQueueDateFilter("all");
    return;
  }
  renderTasks();
}

function setQueueStatusFilter(status) {
  queueStatusFilter = status;
  document.querySelectorAll("#queue-status-chips .filter-chip").forEach(btn => {
    btn.classList.toggle("is-active", btn.dataset.statusFilter === status);
  });
  renderTasks();
}

function handleQueueFilterChange() {
  renderTasks();
}

function _taskLocalDateStr(task) {
  const raw = task.completed_at || task.created_at || "";
  if (!raw) return "";
  const d = new Date(raw);
  if (isNaN(d.getTime())) return "";
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, "0");
  const day = String(d.getDate()).padStart(2, "0");
  return `${y}-${m}-${day}`;
}

function _todayOffsetStr(offsetDays) {
  const d = new Date();
  d.setDate(d.getDate() + offsetDays);
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, "0");
  const day = String(d.getDate()).padStart(2, "0");
  return `${y}-${m}-${day}`;
}

function _isTaskActiveStatus(st) {
  return st === "uploading" || st === "queued" || st === "pending" || st === "retrying";
}

function updateGroupFilterOptions(tasks) {
  const sel = document.getElementById("queue-group-filter");
  if (!sel) return;
  const prev = sel.value;
  const groups = new Map();
  tasks.forEach(t => {
    const id = String(t.target_chat || "");
    if (id && !groups.has(id)) groups.set(id, t.chat_title || id);
  });
  sel.innerHTML = '<option value="">All Groups / Chats</option>';
  groups.forEach((label, id) => {
    const opt = document.createElement("option");
    opt.value = id;
    opt.innerText = label;
    sel.appendChild(opt);
  });
  if (prev && groups.has(prev)) sel.value = prev;
}

function renderTasks() {
  const list = document.getElementById("task-list");
  const empty = document.getElementById("empty-queue");
  const titleEl = document.getElementById("queue-title-label");

  if (!currentTasks || currentTasks.length === 0) {
    list.innerHTML = "";
    empty.style.display = "block";
    if (titleEl) titleEl.innerText = "Active & Pending Uploads";
    renderActiveUploadDock();
    return;
  }
  renderActiveUploadDock();

  updateGroupFilterOptions(currentTasks);
  const searchQuery = (document.getElementById("queue-search-input")?.value || "").trim().toLowerCase();
  const groupFilter = (document.getElementById("queue-group-filter")?.value || "").trim();
  const pickedDate = (document.getElementById("queue-date-picker")?.value || "").trim();
  const alwaysActive = Boolean(document.getElementById("queue-always-active")?.checked ?? true);

  const todayStr = _todayOffsetStr(0);
  const yestStr = _todayOffsetStr(-1);
  const sevenDaysAgo = new Date();
  sevenDaysAgo.setDate(sevenDaysAgo.getDate() - 7);
  const sevenDaysMs = sevenDaysAgo.setHours(0, 0, 0, 0);

  const todayCount = currentTasks.filter(t => _taskLocalDateStr(t) === todayStr).length;
  const yestCount = currentTasks.filter(t => _taskLocalDateStr(t) === yestStr).length;
  const dateChips = {
    all: `All Dates (${currentTasks.length})`,
    today: `Today (${todayCount})`,
    yesterday: `Yesterday (${yestCount})`,
  };
  Object.entries(dateChips).forEach(([k, label]) => {
    const btn = document.querySelector(`#queue-date-chips [data-date-filter="${k}"]`);
    if (btn) btn.innerText = label;
  });

  const filtered = currentTasks.filter(t => {
    const isActive = _isTaskActiveStatus(t.status);
    if (queueStatusFilter !== "all") {
      if (queueStatusFilter === "active" && !isActive) return false;
      if (queueStatusFilter !== "active" && t.status !== queueStatusFilter) return false;
    }
    if (groupFilter && String(t.target_chat || "") !== groupFilter) return false;
    if (searchQuery) {
      const hay = `${t.file_name || ""} ${t.chat_title || ""} ${t.target_chat || ""} ${t.caption || ""} #${t.message_id || ""} ${t.id || ""}`.toLowerCase();
      if (!hay.includes(searchQuery)) return false;
    }
    if (queueDateFilter !== "all" && !(alwaysActive && isActive)) {
      const ds = _taskLocalDateStr(t);
      if (queueDateFilter === "today" && ds !== todayStr) return false;
      if (queueDateFilter === "yesterday" && ds !== yestStr) return false;
      if (queueDateFilter === "custom" && pickedDate && ds !== pickedDate) return false;
      if (queueDateFilter === "7d") {
        const dt = new Date(t.completed_at || t.created_at || 0).getTime();
        if (!dt || dt < sevenDaysMs) return false;
      }
    }
    return true;
  });

  const sortedTasks = [...filtered].sort((a, b) => {
    const rankDiff = getTaskSortRank(a.status) - getTaskSortRank(b.status);
    if (rankDiff !== 0) return rankDiff;
    return (Number(b.id) || 0) - (Number(a.id) || 0);
  });

  const finishedTotal = currentTasks.filter(t => t.status === "completed").length;
  if (titleEl) {
    const shownNote = sortedTasks.length !== currentTasks.length ? ` • Showing ${sortedTasks.length}` : "";
    titleEl.innerText = `Active & Pending Uploads (${currentTasks.length} total • ${finishedTotal} done${shownNote})`;
  }

  if (sortedTasks.length === 0) {
    list.innerHTML = `<div style="text-align: center; padding: 1.5rem; color: var(--text-muted); font-size: 0.85rem;">No uploads match your current search/date/status filters.</div>`;
    empty.style.display = "none";
    return;
  }

  empty.style.display = "none";
  if (queueViewMode === "table") {
    list.innerHTML = `
      <div class="queue-table-wrap">
        <table class="queue-table">
          <thead>
            <tr>
              <th>File</th>
              <th>Group</th>
              <th>Size</th>
              <th>Status</th>
              <th>Date</th>
              <th>Msg</th>
              <th>Actions</th>
            </tr>
          </thead>
          <tbody>
            ${sortedTasks.map(t => createTaskRowHtml(t)).join("")}
          </tbody>
        </table>
      </div>`;
  } else {
    list.innerHTML = sortedTasks.map(t => createTaskCardHtml(t)).join("");
  }
}

function createTaskRowHtml(t) {
  const isUploading = t.status === "uploading";
  const isHeld = isUploading && (Boolean(t.held_for_order) || heldTaskIds.has(Number(t.id)));
  const ds = _taskLocalDateStr(t) || "-";
  const msgStr = t.message_id ? `#${t.message_id}` : "-";
  const badgeClass = isHeld ? "retrying" : t.status;
  const statusText = isHeld ? "⏳ HELD (ORDER)" : (isUploading ? "📌 UPLOADING" : t.status.toUpperCase());
  const skipBtn = (t.status === "retrying" || isHeld) && !t.skip_order_hold
    ? `<button class="btn btn-secondary btn-sm" style="padding:2px 6px;font-size:0.7rem;" onclick="skipOrderHold(${t.id})" title="${isHeld ? 'Deliver right now without waiting for earlier file(s)' : 'Let later files deliver without waiting'}">⏭ Skip</button>`
    : "";
  const cancelBtn = (t.status !== "completed" && t.status !== "cancelled")
    ? `<button class="btn btn-danger btn-sm" style="padding:2px 6px;font-size:0.7rem;" onclick="deleteTask(${t.id})">✕</button>`
    : "";
  const resumeBtn = t.status === "paused"
    ? `<button class="btn btn-primary btn-sm" style="padding:2px 6px;font-size:0.7rem;" onclick="resumeTask(${t.id})">▶</button>`
    : (t.status === "failed" || t.status === "retrying"
        ? `<button class="btn btn-primary btn-sm" style="padding:2px 6px;font-size:0.7rem;" onclick="retryTask(${t.id})">🔁</button>`
        : "");
  return `
    <tr class="${isUploading ? 'is-uploading-pinned' : ''}">
      <td style="max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${escapeHtml(t.file_name)}">${escapeHtml(t.file_name)}</td>
      <td style="max-width:150px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${escapeHtml(t.chat_title || t.target_chat)}</td>
      <td style="white-space:nowrap;">${formatBytes(t.file_size)}</td>
      <td><span class="task-badge ${badgeClass}">${statusText}</span></td>
      <td style="white-space:nowrap;">${ds}</td>
      <td style="white-space:nowrap;">${msgStr}</td>
      <td style="white-space:nowrap;display:flex;gap:3px;">${resumeBtn}${skipBtn}${cancelBtn}</td>
    </tr>`;
}

function createTaskCardHtml(t) {
  const percent = t.file_size > 0 ? Math.min(100, Math.round((t.bytes_uploaded / t.file_size) * 100)) : 0;
  const isUploading = t.status === "uploading";
  const isHeld = isUploading && (Boolean(t.held_for_order) || heldTaskIds.has(Number(t.id)));
  const isPulse = (isUploading && !isHeld) ? "pulse" : "";
  const icon = getFileIcon(t.file_name, t.media_type);

  // Status text & badge
  let badgeClass = isHeld ? "retrying" : t.status;
  let statusText = isHeld ? "⏳ HELD (ORDER)" : (isUploading ? "📌 UPLOADING NOW" : t.status.toUpperCase());
  if (t.status === "retrying") {
    statusText = "AUTO-RETRYING";
  }

  let actionsHtml = "";
  if (t.status === "uploading" || t.status === "queued" || t.status === "retrying") {
    actionsHtml = `<button class="btn btn-secondary btn-sm" onclick="pauseTask(${t.id})">⏸ Pause</button>`;
  } else if (t.status === "paused") {
    actionsHtml = `<button class="btn btn-primary btn-sm" onclick="resumeTask(${t.id})">▶ Resume</button>`;
  } else if (t.status === "failed") {
    actionsHtml = `<button class="btn btn-primary btn-sm" onclick="retryTask(${t.id})">🔁 Retry Now</button>`;
  }
  if (t.status === "retrying") {
    actionsHtml += `<button class="btn btn-secondary btn-sm" onclick="retryTask(${t.id})">🔁 Retry Now</button>`;
  }
  if ((t.status === "retrying" || isHeld) && !t.skip_order_hold) {
    actionsHtml += `<button class="btn btn-secondary btn-sm" onclick="skipOrderHold(${t.id})" title="Allow delivery without waiting on strict order">⏭ Skip Hold</button>`;
  }
  if (t.status !== "completed" && t.status !== "cancelled") {
    actionsHtml += `<button class="btn btn-danger btn-sm" onclick="deleteTask(${t.id})">✕ Cancel</button>`;
  } else if (t.status === "completed") {
    actionsHtml += `<button class="btn btn-secondary btn-sm" style="color: var(--text-muted);" onclick="forgetTask(${t.id})" title="Forget local completion record so a file deleted in Telegram can be re-uploaded">↻ Forget…</button>`;
  }

  // Auto-resume / order-hold notice
  let noticeHtml = "";
  if (isHeld) {
    noticeHtml = `<div class="auto-resume-notice">⏳ 100% uploaded — waiting for earlier retrying file(s) so Telegram keeps exact order. Click ⏭ Skip Hold to deliver now.</div>`;
  } else if (t.status === "retrying" && t.error_message) {
    noticeHtml = `<div class="auto-resume-notice">⚡ Auto-resume: ${escapeHtml(t.error_message)}</div>`;
  } else if (t.status === "paused") {
    noticeHtml = `<div style="font-size: 0.75rem; color: var(--accent-purple); margin-top: 0.4rem;">⏸ Paused — ${t.completed_parts}/${t.total_parts} chunks saved for later resume</div>`;
  }

  const actionsSection = actionsHtml
    ? `<!-- Actions -->
      <div class="task-actions">
        ${actionsHtml}
      </div>`
    : "";

  return `
    <div id="task-card-${t.id}" class="task-item${isUploading ? ' is-uploading-pinned' : ''}">
      <div class="task-item-header">
        <div class="task-info-main">
          <div class="task-icon">${icon}</div>
          <div class="task-names">
            <h3>${escapeHtml(t.file_name)}</h3>
            <div class="task-meta">
              Target: <strong>${escapeHtml(t.chat_title || t.target_chat)}</strong> &bull;
              Size: ${formatBytes(t.file_size)} &bull;
              Parts: <span id="parts-${t.id}">${t.completed_parts}/${t.total_parts}</span>
            </div>
          </div>
        </div>
        <span id="badge-${t.id}" class="task-badge ${badgeClass}">${statusText}</span>
      </div>

      <!-- Progress bar -->
      <div class="progress-bar-container">
        <div id="bar-${t.id}" class="progress-bar-fill ${isPulse}" style="width: ${percent}%;"></div>
      </div>

      <!-- Metrics -->
      <div class="task-metrics">
        <span id="metric-bytes-${t.id}">${formatBytes(t.bytes_uploaded)} of ${formatBytes(t.file_size)} (${percent}%)</span>
        <span id="metric-speed-${t.id}">${t.status === 'completed' ? 'Delivered' : ''}</span>
      </div>

      ${noticeHtml}

      ${actionsSection}
    </div>
  `;
}

// WebSocket Connection & Real-Time Event Handling
function connectWebSocket() {
  if (wsReconnectTimer) clearTimeout(wsReconnectTimer);

  const protocol = window.location.protocol === "https:" ? "wss:" : "ws:";
  const wsUrl = `${protocol}//${window.location.host}/ws/progress`;

  ws = new WebSocket(wsUrl);

  ws.onopen = () => {
    console.log("WebSocket connected to Telegram Uploader.");
    fetchTasks();
    checkStatus();
    fetchDialogs(false);
  };

  ws.onmessage = (event) => {
    try {
      const msg = JSON.parse(event.data);
      handleWsEvent(msg);
    } catch (e) {
      console.error("WS Parse error:", e);
    }
  };

  ws.onclose = () => {
    console.log("WebSocket disconnected. Reconnecting in 3s...");
    wsReconnectTimer = setTimeout(connectWebSocket, 3000);
  };

  ws.onerror = (err) => {
    console.error("WS error:", err);
    ws.close();
  };
}

function handleWsEvent(msg) {
  const type = msg.type;
  const d = msg.data || {};

  if (type === "init") {
    if (msg.stats) updateStatsUI(msg.stats);
  } else if (type === "status_update") {
    if (d.message && d.message.includes("Splitting")) {
      showToast(d.message, "info");
    }
  } else if (type === "progress") {
    updateProgressUI(d);
  } else if (type === "queue_paused" || type === "queue_resumed") {
    isQueuePaused = Boolean(d.queue_paused);
    fetchTasks();
    checkStatus();
  } else if (type === "task_gate_wait") {
    const tid = Number(d.task_id);
    if (d.waiting) heldTaskIds.add(tid);
    else heldTaskIds.delete(tid);
    renderTasks();
  } else if (type === "notification") {
    if (typeof d.unread_count === "number") updateNotificationBadge(d.unread_count);
    if (d.notification && d.notification.title) {
      const lvl = d.notification.level === "error" ? "error" : (d.notification.level === "warning" ? "warning" : (d.notification.level === "success" ? "success" : "info"));
      showToast(`${d.notification.title}${d.notification.body ? ` — ${d.notification.body}` : ""}`, lvl);
    }
  } else if (type === "cache_updated") {
    loadCacheStats();
  } else if (type === "task_started" || type === "task_queued" || type === "task_completed" || type === "task_retrying" || type === "task_failed" || type === "task_paused" || type === "task_resumed" || type === "task_cancelled" || type === "queue_cancelled_queued" || type === "task_order_skipped") {
    fetchTasks();
    checkStatus();
    if (type === "task_completed") {
      showToast(`Delivered to Telegram!`, "success");
      loadCacheStats();
    } else if (type === "task_retrying") {
      const errTxt = String(d.error || "");
      if (errTxt.toLowerCase().includes("rate limit") || errTxt.toLowerCase().includes("floodwait")) {
        showToast(`⏳ ${errTxt}`, "warning");
      } else {
        showToast(`Auto-resuming in ${d.retry_in || 'a few'}s...`, "warning");
      }
    }
  }
}

function updateProgressUI(d) {
  const taskId = d.task_id;
  const bar = document.getElementById(`bar-${taskId}`);
  const metricBytes = document.getElementById(`metric-bytes-${taskId}`);
  const metricSpeed = document.getElementById(`metric-speed-${taskId}`);
  const partsSpan = document.getElementById(`parts-${taskId}`);

  if (bar) {
    bar.style.width = `${d.percent}%`;
    bar.classList.add("pulse");
  }

  if (metricBytes) {
    metricBytes.innerText = `${formatBytes(d.uploaded_bytes)} of ${formatBytes(d.total_bytes)} (${d.percent}%)`;
  }

  if (metricSpeed) {
    const speedStr = d.speed > 0 ? `${formatBytes(d.speed)}/s` : "Uploading...";
    const etaStr = d.eta > 0 ? ` • ETA: ${formatTime(d.eta)}` : "";
    metricSpeed.innerText = `${speedStr}${etaStr}`;
  }

  if (partsSpan) {
    partsSpan.innerText = `${d.completed_parts}/${d.total_parts}`;
  }

  const dockBar = document.getElementById(`dock-bar-${taskId}`);
  const dockMeta = document.getElementById(`dock-meta-${taskId}`);
  if (dockBar) dockBar.style.width = `${d.percent}%`;
  if (dockMeta) {
    const speedStr = d.speed > 0 ? ` • ${formatBytes(d.speed)}/s` : "";
    const etaStr = d.eta > 0 ? ` • ETA ${formatTime(d.eta)}` : "";
    dockMeta.innerText = `${d.percent}% • ${formatBytes(d.uploaded_bytes)}/${formatBytes(d.total_bytes)}${speedStr}${etaStr}`;
  }
}

// Task Actions
async function pauseTask(taskId) {
  try {
    await fetch(`/api/tasks/${taskId}/pause`, { method: "POST" });
    showToast("Upload paused. Saved chunks can be resumed anytime.", "info");
    await fetchTasks();
    await checkStatus();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function resumeTask(taskId) {
  try {
    await fetch(`/api/tasks/${taskId}/resume`, { method: "POST" });
    showToast("Resuming upload from saved progress...", "success");
    await fetchTasks();
    await checkStatus();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function pauseAllQueue() {
  try {
    const res = await fetch("/api/queue/pause-all", { method: "POST" });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to pause queue");
    isQueuePaused = true;
    showToast(`Paused ${data.paused_count || 0} upload(s). Safe to shift or close anytime!`, "info");
    await fetchTasks();
    await checkStatus();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function resumeAllQueue() {
  try {
    const res = await fetch("/api/queue/resume-all", { method: "POST" });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to resume queue");
    isQueuePaused = false;
    showToast(`Resuming ${data.resumed_count || 0} paused upload(s)!`, "success");
    await fetchTasks();
    await checkStatus();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function retryTask(taskId) {
  try {
    await fetch(`/api/tasks/${taskId}/retry`, { method: "POST" });
    fetchTasks();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function deleteTask(taskId) {
  if (!confirm("Are you sure you want to cancel and remove this upload task?")) return;
  try {
    await fetch(`/api/tasks/${taskId}`, { method: "DELETE" });
    fetchTasks();
    checkStatus();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function clearCompleted() {
  try {
    const res = await fetch("/api/tasks/clear-completed", { method: "POST" });
    const data = await res.json();
    showToast(`Cleared ${data.cleared_count} finished tasks.`, "info");
    fetchTasks();
    checkStatus();
    loadCacheStats();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function loadCacheStats() {
  try {
    const res = await fetch("/api/cache/stats");
    if (!res.ok) return;
    const s = await res.json();

    const upEl = document.getElementById("cache-uploads-size");
    const thEl = document.getElementById("cache-thumbs-size");
    const prEl = document.getElementById("cache-protected-size");
    const totEl = document.getElementById("cache-total-size");
    const dirEl = document.getElementById("cache-data-folder");
    const queueBtn = document.getElementById("btn-queue-clear-cache");
    const clearBtn = document.getElementById("btn-clear-cache");

    if (dirEl && s.uploads_dir) {
      dirEl.innerText = String(s.uploads_dir).replace(/[\\/]+uploads[\\/]*$/, "");
      dirEl.title = s.uploads_dir;
    }

    if (upEl) upEl.innerText = `${formatBytes(s.uploads_bytes)} (${s.uploads_count} file${s.uploads_count === 1 ? '' : 's'})`;
    if (thEl) thEl.innerText = `${formatBytes(s.thumbs_bytes)} (${s.thumbs_count} file${s.thumbs_count === 1 ? '' : 's'})`;
    if (prEl) prEl.innerText = `${formatBytes(s.protected_bytes)} (${s.protected_count} active)`;
    if (totEl) totEl.innerText = formatBytes(s.reclaimable_bytes);

    if (queueBtn) {
      queueBtn.innerText = s.reclaimable_bytes > 0
        ? `🧹 Clear Cache (${formatBytes(s.reclaimable_bytes)})`
        : "🧹 Clear Cache";
    }
    if (clearBtn) {
      clearBtn.innerText = s.reclaimable_bytes > 0
        ? `🧹 Clear Upload Cache (${formatBytes(s.reclaimable_bytes)})`
        : "🧹 Upload Cache Clean (0 B)";
    }
    loadStorageBreakdown();
    return s;
  } catch (e) {
    console.error("Failed to fetch cache stats:", e);
  }
}

async function loadStorageBreakdown() {
  const listEl = document.getElementById("storage-breakdown-list");
  const freeEl = document.getElementById("storage-disk-free");
  const totalEl = document.getElementById("storage-grand-total");
  if (!listEl) return;
  try {
    const res = await fetch("/api/storage/breakdown");
    if (!res.ok) return;
    const data = await res.json();
    const cats = data.categories || [];
    listEl.innerHTML = cats.map(c => {
      const actionLabel = c.action_label || "Clear";
      const clearBtn = c.clearable
        ? `<button type="button" class="btn btn-secondary btn-sm" style="padding:1px 7px;font-size:0.68rem;" onclick="clearStorageCategory('${escapeHtml(c.key)}', '${escapeHtml(c.label)}')">${escapeHtml(actionLabel)}</button>`
        : `<span style="font-size:0.68rem;color:var(--text-muted);">${c.bytes > 0 ? "Protected" : "Empty"}</span>`;
      return `
        <div style="display:flex;justify-content:space-between;align-items:center;gap:0.5rem;">
          <span style="min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${escapeHtml(c.path || '')}">${escapeHtml(c.label)}</span>
          <div style="display:flex;align-items:center;gap:0.45rem;flex-shrink:0;">
            <strong style="color:var(--text-primary);">${formatBytes(c.bytes)}</strong>
            ${clearBtn}
          </div>
        </div>`;
    }).join("");
    if (freeEl) freeEl.innerText = `Free disk: ${formatBytes(data.disk_free_bytes || 0)}`;
    if (totalEl) totalEl.innerText = `App total: ${formatBytes(data.grand_total_bytes || 0)}`;
  } catch (e) {
    console.warn("Storage breakdown failed:", e);
  }
}

async function clearStorageCategory(category, label) {
  const isVacuum = category === "db" || category === "vacuum_db";
  const verb = isVacuum ? "Compact (VACUUM)" : "Clear";
  if (!confirm(`${verb} "${label}"?\n\nActive uploads, auth sessions, config.json, and original files on disk are never touched.`)) {
    return;
  }
  try {
    const res = await fetch("/api/storage/clear", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ category: isVacuum ? "vacuum_db" : category })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Cleanup failed");
    showToast(data.message || "Storage updated.", "success");
    await loadCacheStats();
  } catch (e) {
    showToast(`Cleanup failed: ${e.message}`, "error");
  }
}

function updateNotificationBadge(count) {
  const badge = document.getElementById("notif-unread-badge");
  if (!badge) return;
  const n = Number(count || 0);
  if (n > 0) {
    badge.style.display = "inline-block";
    badge.innerText = n > 99 ? "99+" : String(n);
  } else {
    badge.style.display = "none";
  }
}

async function openNotificationsModal() {
  const modal = document.getElementById("notifications-modal");
  const body = document.getElementById("notifications-modal-body");
  if (!modal || !body) return;
  modal.style.display = "flex";
  body.innerHTML = "Loading notifications...";
  try {
    const res = await fetch("/api/notifications?limit=150");
    const data = await res.json();
    const list = data.notifications || [];
    updateNotificationBadge(data.unread_count || 0);
    if (list.length === 0) {
      body.innerHTML = `<div style="padding:1.25rem;text-align:center;color:var(--text-muted);">No notifications yet. Completed uploads, session summaries, cache clears, and errors will appear here.</div>`;
      return;
    }
    body.innerHTML = list.map(n => {
      const border = n.level === "error" ? "var(--accent-red)" : (n.level === "warning" ? "var(--accent-amber)" : (n.level === "success" ? "var(--accent-green)" : "var(--tg-blue)"));
      const ts = n.created_at ? new Date(n.created_at).toLocaleString() : "";
      const tgTag = n.telegram_sent ? ` • 📨 Sent to Telegram` : "";
      const unreadDot = !n.is_read ? `<span style="color:var(--accent-red);font-weight:700;">● </span>` : "";
      return `
        <div style="background:var(--bg-secondary);border:1px solid var(--border-color);border-left:3px solid ${border};border-radius:6px;padding:0.55rem 0.75rem;">
          <div style="font-weight:600;color:var(--text-primary);">${unreadDot}${escapeHtml(n.title || "")}</div>
          <div style="font-size:0.78rem;color:var(--text-secondary);margin-top:2px;">${escapeHtml(n.body || "")}</div>
          <div style="font-size:0.69rem;color:var(--text-muted);margin-top:3px;">${escapeHtml(ts)}${tgTag}</div>
        </div>`;
    }).join("");
  } catch (e) {
    body.innerHTML = `<div style="color:var(--accent-red);">Failed to load notifications: ${escapeHtml(e.message)}</div>`;
  }
}

function closeNotificationsModal() {
  const modal = document.getElementById("notifications-modal");
  if (modal) modal.style.display = "none";
}

async function markAllNotificationsRead() {
  try {
    await fetch("/api/notifications/read-all", { method: "POST" });
    updateNotificationBadge(0);
    openNotificationsModal();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function clearAllNotifications() {
  if (!confirm("Clear all saved in-app notifications?")) return;
  try {
    await fetch("/api/notifications", { method: "DELETE" });
    updateNotificationBadge(0);
    openNotificationsModal();
    showToast("Notifications cleared.", "info");
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function saveNotificationSettings() {
  const updates = {
    notify_chat_id: (document.getElementById("setting-notify-chat-id")?.value || "").trim(),
    notify_on_file_done: Boolean(document.getElementById("setting-notify-file-done")?.checked),
    notify_on_session_done: Boolean(document.getElementById("setting-notify-session-done")?.checked ?? true),
    notify_on_cache_cleared: Boolean(document.getElementById("setting-notify-cache-cleared")?.checked ?? true),
    notify_on_error: Boolean(document.getElementById("setting-notify-error")?.checked ?? true)
  };
  try {
    const res = await fetch("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(updates)
    });
    if (!res.ok) throw new Error("Failed to save alert settings");
    showToast("Notification & Telegram push settings saved!", "success");
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function testTelegramNotification() {
  const chatId = (document.getElementById("setting-notify-chat-id")?.value || "").trim();
  if (!chatId) {
    showToast("Enter your Telegram Notification Chat ID first (press /start in bot chat once).", "warning");
    return;
  }
  try {
    const res = await fetch("/api/notifications/test-telegram", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ chat_id: chatId })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Test push failed");
    showToast(data.message || "Test notification sent!", "success");
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function clearUploadCache() {
  const stats = await loadCacheStats();
  const reclaimableBytes = stats ? stats.reclaimable_bytes : 0;
  const reclaimableCount = stats ? stats.reclaimable_count : 0;

  if (stats && reclaimableCount === 0) {
    showToast("Upload cache is already clean (0 B reclaimable).", "info");
    return;
  }

  const protectedNote = stats && stats.protected_count > 0
    ? `\n\n(${stats.protected_count} active/queued file(s) remain protected.)`
    : "";

  if (!confirm(
    `Clear ${formatBytes(reclaimableBytes)} across ${reclaimableCount} cached temporary file(s)?\n\n` +
    `Media already sent to Telegram and your original folders will NOT be affected.${protectedNote}`
  )) {
    return;
  }

  const clearBtn = document.getElementById("btn-clear-cache");
  if (clearBtn) clearBtn.disabled = true;

  try {
    const res = await fetch("/api/cache/clear", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ include_thumbs: true })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to clear cache");

    showToast(
      `Freed ${formatBytes(data.freed_bytes)} (${data.deleted_files_count} cached files deleted)!`,
      "success"
    );
    await loadCacheStats();
  } catch (e) {
    showToast(`Failed to clear cache: ${e.message}`, "error");
  } finally {
    if (clearBtn) clearBtn.disabled = false;
  }
}

// Settings & Auth Functions
function setAuthMode(mode) {
  const botBtn = document.getElementById("auth-mode-bot-btn");
  const userBtn = document.getElementById("auth-mode-user-btn");
  const botForm = document.getElementById("auth-bot-form");
  const userForm = document.getElementById("auth-user-form");

  if (mode === "bot") {
    botBtn.className = "btn btn-sm btn-primary";
    userBtn.className = "btn btn-sm btn-secondary";
    botForm.style.display = "block";
    userForm.style.display = "none";
  } else {
    userBtn.className = "btn btn-sm btn-primary";
    botBtn.className = "btn btn-sm btn-secondary";
    userForm.style.display = "block";
    botForm.style.display = "none";
  }
}

async function loginBot() {
  const apiId = document.getElementById("api-id-input").value.trim();
  const apiHash = document.getElementById("api-hash-input").value.trim();
  const botToken = document.getElementById("bot-token-input").value.trim();

  if (!botToken) {
    showToast("Please provide your Bot Token from @BotFather.", "error");
    return;
  }

  showToast("Connecting to Telegram...", "info");
  try {
    const res = await fetch("/api/auth/bot", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        bot_token: botToken,
        api_id: apiId ? parseInt(apiId) : null,
        api_hash: apiHash || null
      })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to login as Bot");

    showToast("Connected as Bot successfully!", "success");
    checkStatus();
    fetchDialogs();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function sendPhoneCode() {
  const apiId = document.getElementById("api-id-input").value.trim();
  const apiHash = document.getElementById("api-hash-input").value.trim();
  const phone = document.getElementById("phone-input").value.trim();

  if (!apiId || !apiHash || !phone) {
    showToast("Please provide API ID, API Hash, and Phone Number.", "error");
    return;
  }

  showToast(`Requesting code for ${phone}...`, "info");
  try {
    const res = await fetch("/api/auth/phone/send-code", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        api_id: parseInt(apiId),
        api_hash: apiHash,
        phone: phone
      })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to send code");

    document.getElementById("phone-verify-section").style.display = "block";
    showToast(data.message, "success");
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function verifyPhoneCode() {
  const code = document.getElementById("phone-code-input").value.trim();
  const password = document.getElementById("phone-password-input").value.trim() || null;

  if (!code) {
    showToast("Please enter the verification code.", "error");
    return;
  }

  showToast("Verifying code...", "info");
  try {
    const res = await fetch("/api/auth/phone/verify-code", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: code, password: password })
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Verification failed");

    if (data.requires_2fa) {
      showToast(data.message, "warning");
      document.getElementById("phone-password-input").focus();
      return;
    }

    showToast("Logged in successfully!", "success");
    checkStatus();
    fetchDialogs();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function logout() {
  if (!confirm("Are you sure you want to disconnect?")) return;
  try {
    await fetch("/api/auth/logout", { method: "POST" });
    showToast("Disconnected from Telegram.", "info");
    checkStatus();
    fetchDialogs();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function cancelAllQueued() {
  if (!confirm("Cancel all waiting queued and retrying uploads? (Your original files and any already completed uploads stay untouched.)")) return;
  try {
    const res = await fetch("/api/queue/cancel-queued", { method: "POST" });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Failed to cancel queued tasks");
    showToast(`Cancelled ${data.cancelled_count || 0} queued upload(s).`, "info");
    await fetchTasks();
    await checkStatus();
    loadCacheStats();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function skipOrderHold(taskId) {
  try {
    const res = await fetch(`/api/tasks/${taskId}/skip-hold`, { method: "POST" });
    if (!res.ok) throw new Error("Failed to skip delivery hold");
    showToast("Released delivery-order hold for this item.", "info");
    await fetchTasks();
  } catch (e) {
    showToast(e.message, "error");
  }
}

function syncQosDropdownUI(mbps) {
  const sel = document.getElementById("qos-limit-select");
  const custom = document.getElementById("qos-custom-mbps");
  if (!sel || !custom) return;
  const presets = ["0", "1", "2", "5", "10", "20"];
  const valStr = String(mbps > 0 ? mbps : 0);
  if (presets.includes(valStr)) {
    sel.value = valStr;
    custom.style.display = "none";
  } else {
    sel.value = "custom";
    custom.style.display = "inline-block";
    custom.value = String(mbps);
  }
}

async function applyQosPreset(val) {
  const custom = document.getElementById("qos-custom-mbps");
  if (val === "custom") {
    if (custom) {
      custom.style.display = "inline-block";
      custom.focus();
    }
    return;
  }
  if (custom) custom.style.display = "none";
  await pushQosLimit(parseFloat(val) || 0);
}

async function applyCustomQos() {
  const custom = document.getElementById("qos-custom-mbps");
  await pushQosLimit(Math.max(0, parseFloat(custom?.value) || 0));
}

async function pushQosLimit(mbps) {
  try {
    const res = await fetch("/api/qos", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ speed_limit_mbps: mbps })
    });
    if (!res.ok) throw new Error("Failed to update QoS speed limit");
    showToast(mbps > 0 ? `QoS speed limit set to ${mbps} MB/s (live).` : "QoS speed limit disabled (Unlimited).", "success");
    checkStatus();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function openReportsModal() {
  const modal = document.getElementById("reports-modal");
  const body = document.getElementById("reports-modal-body");
  if (!modal || !body) return;
  modal.style.display = "flex";
  body.innerHTML = "Loading session reports...";
  try {
    const res = await fetch("/api/reports");
    const data = await res.json();
    const list = data.reports || [];
    if (list.length === 0) {
      body.innerHTML = `<div style="padding:1rem;text-align:center;">No session reports yet. Click <strong>Generate Latest Report</strong> above after queueing or completing uploads.</div>`;
      return;
    }
    body.innerHTML = `
      <div style="font-size:0.72rem;color:var(--text-muted);margin-bottom:0.65rem;">Saved in: <code>${escapeHtml(data.reports_dir || "")}</code></div>
      <div style="display:flex;flex-direction:column;gap:0.55rem;">
        ${list.map(r => {
          const s = r.summary || {};
          const links = Object.entries(r.files || {}).map(([ext, fname]) =>
            `<a class="btn btn-secondary btn-sm" style="text-decoration:none;font-size:0.72rem;padding:2px 8px;" href="/api/reports/${encodeURIComponent(fname)}" download>⬇ ${ext.toUpperCase()}</a>`
          ).join(" ");
          return `
            <div style="background:var(--bg-secondary);border:1px solid var(--border-color);border-radius:var(--radius-sm);padding:0.65rem 0.8rem;display:flex;justify-content:space-between;align-items:center;gap:0.6rem;flex-wrap:wrap;">
              <div>
                <div style="font-weight:600;color:var(--text-primary);">${escapeHtml(r.session_id)}</div>
                <div style="font-size:0.73rem;color:var(--text-secondary);">✅ ${s.completed || 0} done • ❌ ${s.failed || 0} failed • ✕ ${s.cancelled || 0} cancelled • 🔁 ${s.total_retries || 0} retries • ${formatBytes(s.bytes_completed || 0)}</div>
              </div>
              <div style="display:flex;gap:0.35rem;flex-wrap:wrap;">${links}</div>
            </div>`;
        }).join("")}
      </div>`;
  } catch (e) {
    body.innerHTML = `<div style="color:var(--accent-red);">Failed to load reports: ${escapeHtml(e.message)}</div>`;
  }
}

function closeReportsModal() {
  const modal = document.getElementById("reports-modal");
  if (modal) modal.style.display = "none";
}

async function exportLatestReport() {
  try {
    const res = await fetch("/api/reports/export", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Export failed");
    showToast(`Report generated: ${data.report.session_id}`, "success");
    openReportsModal();
  } catch (e) {
    showToast(e.message, "error");
  }
}

async function loadSettings() {
  try {
    const res = await fetch("/api/settings");
    const data = await res.json();
    const s = data.settings || {};

    if (s.api_id) document.getElementById("api-id-input").value = s.api_id;
    if (s.api_hash) document.getElementById("api-hash-input").value = s.api_hash;
    if (s.bot_token) document.getElementById("bot-token-input").value = s.bot_token;
    if (s.phone) document.getElementById("phone-input").value = s.phone;
    if (s.chunk_size_kb) document.getElementById("setting-chunk-size").value = s.chunk_size_kb;
    if (s.max_concurrent_chunks) document.getElementById("setting-concurrent").value = s.max_concurrent_chunks;
    if (s.parallel_mtproto_sockets !== undefined) {
      const sockEl = document.getElementById("setting-parallel-sockets");
      if (sockEl) sockEl.value = Math.max(1, Math.min(8, parseInt(s.parallel_mtproto_sockets) || 3));
    }
    if (s.max_global_rpcs !== undefined) {
      const rpcEl = document.getElementById("setting-max-global-rpcs");
      if (rpcEl) rpcEl.value = Math.max(4, Math.min(24, parseInt(s.max_global_rpcs) || 12));
    }
    if (s.max_simultaneous_files !== undefined) {
      const simEl = document.getElementById("setting-simultaneous-files");
      if (simEl) simEl.value = Math.max(1, Math.min(4, parseInt(s.max_simultaneous_files) || 1));
    }
    const nChat = document.getElementById("setting-notify-chat-id");
    if (nChat && s.notify_chat_id !== undefined) nChat.value = s.notify_chat_id || "";
    const nFile = document.getElementById("setting-notify-file-done");
    if (nFile && s.notify_on_file_done !== undefined) nFile.checked = Boolean(s.notify_on_file_done);
    const nSess = document.getElementById("setting-notify-session-done");
    if (nSess && s.notify_on_session_done !== undefined) nSess.checked = Boolean(s.notify_on_session_done);
    const nCache = document.getElementById("setting-notify-cache-cleared");
    if (nCache && s.notify_on_cache_cleared !== undefined) nCache.checked = Boolean(s.notify_on_cache_cleared);
    const nErr = document.getElementById("setting-notify-error");
    if (nErr && s.notify_on_error !== undefined) nErr.checked = Boolean(s.notify_on_error);
    if (s.include_filename_in_caption !== undefined) {
      const fnBox = document.getElementById("setting-include-filename");
      if (fnBox) fnBox.checked = Boolean(s.include_filename_in_caption);
    }
    if (s.strict_delivery_order !== undefined) {
      const strictBox = document.getElementById("setting-strict-order");
      if (strictBox) strictBox.checked = Boolean(s.strict_delivery_order);
    }
    if (s.max_retries) document.getElementById("setting-max-retries").value = s.max_retries;
    if (s.retry_base_delay) document.getElementById("setting-base-delay").value = s.retry_base_delay;
    if (s.split_size_mb) {
      document.getElementById("setting-split-size-mb").value = s.split_size_mb;
      splitLimitBytes = Number(s.split_size_mb) * 1024 * 1024;
    }
    if (s.auto_split_large_files !== undefined) {
      document.getElementById("setting-auto-split").checked = Boolean(s.auto_split_large_files);
      const uploadSplitBox = document.getElementById("auto-split-checkbox");
      if (uploadSplitBox) uploadSplitBox.checked = Boolean(s.auto_split_large_files);
    }
    if (s.auto_clear_task_cache !== undefined) {
      const clearBox = document.getElementById("setting-auto-clear-cache");
      if (clearBox) clearBox.checked = Boolean(s.auto_clear_task_cache);
    }
    if (s.auto_delete_local_on_finish !== undefined) {
      document.getElementById("setting-auto-delete").checked = s.auto_delete_local_on_finish;
    }
    const syncInput = document.getElementById("setting-sync-channel-id");
    if (syncInput && s.sync_channel_id !== undefined) {
      syncInput.value = s.sync_channel_id || "";
    }
  } catch (e) {
    console.error("Failed to load settings:", e);
  }
}

async function syncWithCloud() {
  const input = document.getElementById("setting-sync-channel-id");
  const btn = document.getElementById("btn-cloud-sync");
  const statusEl = document.getElementById("cloud-sync-status");
  const channelId = input ? input.value.trim() : "";

  if (!channelId) {
    showToast("Enter your Private Sync Channel/Group ID (e.g. -100...) first.", "warning");
    if (input) input.focus();
    return;
  }

  if (btn) {
    btn.disabled = true;
    btn.innerText = "⏳ Syncing with Telegram Cloud...";
  }
  if (statusEl) {
    statusEl.style.color = "var(--text-secondary)";
    statusEl.innerText = "Checking pinned cloud sync index...";
  }

  try {
    const res = await fetch("/api/cloud-sync", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ sync_channel_id: channelId })
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.detail || `HTTP ${res.status}`);
    }
    if (input && data.channel_id) {
      input.value = data.channel_id;
    }
    const msg = data.message || `Synced ${data.dialogs_count || 0} group(s)`;
    if (statusEl) {
      statusEl.style.color = "var(--accent-green)";
      statusEl.innerText = `✅ ${msg}`;
    }
    showToast(msg, "success");
    fetchDialogs(false);
  } catch (e) {
    if (statusEl) {
      statusEl.style.color = "var(--accent-red)";
      statusEl.innerText = `❌ ${e.message}`;
    }
    showToast(`Cloud sync failed: ${e.message}`, "error");
  } finally {
    if (btn) {
      btn.disabled = false;
      btn.innerText = "☁️ Save & Sync via Telegram Cloud";
    }
  }
}

async function saveSettings() {
  const splitMb = parseInt(document.getElementById("setting-split-size-mb").value) || 1900;
  const autoSplitVal = document.getElementById("setting-auto-split").checked;
  const syncInput = document.getElementById("setting-sync-channel-id");
  const parallelSockets = Math.max(1, Math.min(8, parseInt(document.getElementById("setting-parallel-sockets")?.value) || 3));
  const maxGlobalRpcs = Math.max(4, Math.min(24, parseInt(document.getElementById("setting-max-global-rpcs")?.value) || 12));
  const maxConcChunks = Math.max(1, Math.min(24, parseInt(document.getElementById("setting-concurrent").value) || 6));
  const simFiles = Math.max(1, Math.min(4, parseInt(document.getElementById("setting-simultaneous-files")?.value) || 1));
  const updates = {
    chunk_size_kb: parseInt(document.getElementById("setting-chunk-size").value),
    max_concurrent_chunks: maxConcChunks,
    parallel_mtproto_sockets: parallelSockets,
    max_global_rpcs: maxGlobalRpcs,
    max_simultaneous_files: simFiles,
    notify_chat_id: (document.getElementById("setting-notify-chat-id")?.value || "").trim(),
    notify_on_file_done: Boolean(document.getElementById("setting-notify-file-done")?.checked),
    notify_on_session_done: Boolean(document.getElementById("setting-notify-session-done")?.checked ?? true),
    notify_on_cache_cleared: Boolean(document.getElementById("setting-notify-cache-cleared")?.checked ?? true),
    notify_on_error: Boolean(document.getElementById("setting-notify-error")?.checked ?? true),
    include_filename_in_caption: Boolean(document.getElementById("setting-include-filename")?.checked ?? true),
    strict_delivery_order: Boolean(document.getElementById("setting-strict-order")?.checked ?? true),
    max_retries: parseInt(document.getElementById("setting-max-retries").value),
    retry_base_delay: parseFloat(document.getElementById("setting-base-delay").value),
    split_size_mb: splitMb,
    auto_split_large_files: autoSplitVal,
    auto_clear_task_cache: Boolean(document.getElementById("setting-auto-clear-cache")?.checked ?? true),
    auto_delete_local_on_finish: document.getElementById("setting-auto-delete").checked,
    sync_channel_id: syncInput ? syncInput.value.trim() : ""
  };

  try {
    const res = await fetch("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(updates)
    });
    if (!res.ok) throw new Error("Failed to save settings");
    splitLimitBytes = splitMb * 1024 * 1024;
    const uploadSplitBox = document.getElementById("auto-split-checkbox");
    if (uploadSplitBox) uploadSplitBox.checked = autoSplitVal;
    renderSelectedFiles();
    checkStatus();
    showToast("Engine settings saved!", "success");
  } catch (e) {
    showToast(e.message, "error");
  }
}

// Utility Helpers
function formatBytes(bytes, decimals = 1) {
  if (!bytes || bytes === 0) return "0 B";
  const k = 1024;
  const dm = decimals < 0 ? 0 : decimals;
  const sizes = ["B", "KB", "MB", "GB", "TB"];
  const i = Math.floor(Math.log(bytes) / Math.log(k));
  return parseFloat((bytes / Math.pow(k, i)).toFixed(dm)) + " " + sizes[i];
}

function formatTime(seconds) {
  if (!seconds || seconds <= 0) return "0s";
  const s = Math.round(seconds);
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  const remS = s % 60;
  return `${m}m ${remS}s`;
}

function getFileIcon(filename, mediaType) {
  if (mediaType === "video") return "🎬";
  if (mediaType === "photo") return "🖼";
  if (mediaType === "audio") return "🎵";

  const ext = (filename.split(".").pop() || "").toLowerCase();
  if (["mp4", "mkv", "mov", "avi", "webm"].includes(ext)) return "🎬";
  if (["jpg", "jpeg", "png", "gif", "webp", "bmp"].includes(ext)) return "🖼";
  if (["mp3", "flac", "wav", "m4a", "ogg"].includes(ext)) return "🎵";
  if (["zip", "rar", "7z", "tar", "gz"].includes(ext)) return "📦";
  if (["pdf", "doc", "docx", "txt"].includes(ext)) return "📄";
  return "📁";
}

function escapeHtml(text) {
  if (!text) return "";
  return String(text)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#039;");
}

async function forgetTask(taskId) {
  const t = (currentTasks || []).find(x => Number(x.id) === Number(taskId));
  const label = t ? t.file_name : `Task #${taskId}`;
  if (!confirm(`Forget local completion history for "${label}" so it can be re-uploaded?\n\nThis does NOT delete the file from Telegram or your computer.`)) {
    return;
  }
  try {
    const res = await fetch(`/api/tasks/${taskId}/forget`, { method: "POST" });
    const data = await res.json();
    if (!res.ok) throw new Error(data.detail || "Could not forget task");
    showToast(`Forgot "${label}" locally — ready to re-upload!`, "success");
    fetchTasks();
    checkStatus();
  } catch (err) {
    showToast(`Forget failed: ${err.message}`, "error");
  }
}
