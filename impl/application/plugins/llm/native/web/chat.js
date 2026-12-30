"use strict";
const byId = id => document.getElementById(id);
const drafts = new Map();
let offline = "", busy = false, generating = false, activeRunGen = null;
const DEBUG_TOOL_CALLS_KEY = "cordis.debug.showToolCalls";
function showToolCallsEnabled() {
  try { return window.localStorage?.getItem?.(DEBUG_TOOL_CALLS_KEY) === "1"; }
  catch (_) { return false; }
}
function setShowToolCalls(enabled) {
  try {
    if (enabled) window.localStorage?.setItem?.(DEBUG_TOOL_CALLS_KEY, "1");
    else window.localStorage?.removeItem?.(DEBUG_TOOL_CALLS_KEY);
  } catch (_) {}
  applyState(state, stale);
}
let state = {thread: null, messages: [], pending: false};
let threads = [], model = "", catalog = [], modelPresets = null, reconciledPresetModel = false, forkTurn = null, stale = false;
let displayName = byId("wordmark").textContent;
let homeView, replyPrompt = byId("draft").placeholder;
const defaultLabels = {name: displayName, prompt: replyPrompt,
  newThread: byId("new-thread-label").textContent, threadList: byId("thread-list-label").textContent,
  createThread: byId("create").textContent};
let createThreadLabel = defaultLabels.createThread;
let latestPresentation, lastReloaded, refreshQueued = false, reloadingPlugins = false, idle = Promise.resolve();
let presentationChain = Promise.resolve(), presentationVersion = 0;
let openThreadGen = 0;
let cuApprovalBanner = null, cuPendingApprovals = [], cuApprovalCountdownTimer = null;
let cuStatusPill = null, cuStatus = null, cuAvailable = null, cuStatusEventVersion = 0;
let focusVersion = 0;
let prevLocked = null, actionsDirty = true, isFollowingStream = true;
let draftSizeRaf = null, lastDraftValue = null, prevSidebarFocus = null;
let attachments = [];
let uploading = false, dropEnabled = false;
let workspaceExt = null;
let homeContextControl = null;
function detectMacPlatform(nativePlatform) {
  if (typeof nativePlatform === "string" && nativePlatform) {
    return nativePlatform.toLowerCase() === "macos";
  }
  const nav = typeof navigator !== "undefined" ? navigator : null;
  const raw = nav?.userAgentData?.platform || nav?.platform || nav?.userAgent || "";
  return /mac|iphone|ipad|ipod/i.test(raw);
}
let isMacPlatform = detectMacPlatform();
function primaryShortcutPressed(event) {
  return isMacPlatform
    ? (Boolean(event.metaKey) && !event.ctrlKey)
    : (Boolean(event.ctrlKey) && !event.metaKey);
}
function applyPlatformShortcuts() {
  const attach = byId("attach");
  if (attach) {
    attach.setAttribute("aria-keyshortcuts", isMacPlatform ? "Meta+O" : "Control+O");
    attach.title = isMacPlatform ? "Attach files (⌘O)" : "Attach files (Ctrl+O)";
  }
  const sendHint = byId("send-hint") || document.querySelector(".compose-tools > span");
  if (sendHint) {
    sendHint.textContent = isMacPlatform ? "⌘ Return to send" : "Ctrl+Enter to send";
  }
  workspaceExt?.syncShortcuts?.();
}
function setPlatformFromBootstrap(platform) {
  isMacPlatform = detectMacPlatform(platform);
  applyPlatformShortcuts();
}
const syncListeners = new Set();
const syncControlListeners = new Set();
const beforeSendHooks = new Set();
const appLinkHandlers = new Set();
const stateChangeListeners = new Set();
const uploadProgressListeners = new Set();
let threadsRenderer = null;
const markdown = window.markdownit({html: false, linkify: false, breaks: true});
markdown.renderer.rules.link_open = (tokens, index, options, env, renderer) =>
  env.webLinks ? renderer.renderToken(tokens, index, options) : "<span>";
markdown.renderer.rules.link_close = (_tokens, _index, _options, env) => env.webLinks ? "</a>" : "</span>";
markdown.renderer.rules.image = (tokens, index) => markdown.utils.escapeHtml(tokens[index].content);
const renderTableCellOpen = (tokens, index, options, _env, renderer) => {
  const token = tokens[index];
  if (token?.attrs) {
    const style = typeof token.attrGet === "function"
      ? token.attrGet("style")
      : token.attrs.find(([k]) => String(k).toLowerCase() === "style")?.[1];
    if (style) {
      const m = String(style).match(/(?:^|;)\s*text-align\s*:\s*(left|center|right)\s*(?:;|$)/i);
      if (m) {
        if (typeof token.attrSet === "function") token.attrSet("data-align", m[1].toLowerCase());
        else token.attrs.push(["data-align", m[1].toLowerCase()]);
      }
      token.attrs = token.attrs.filter(([k]) => String(k).toLowerCase() !== "style");
    }
  }
  return renderer.renderToken(tokens, index, options);
};
markdown.renderer.rules.th_open = renderTableCellOpen;
markdown.renderer.rules.td_open = renderTableCellOpen;

function isQuarantined(obj) {
  if (typeof window.cordisBrowser?.isQuarantined === "function") {
    return window.cordisBrowser.isQuarantined(obj);
  }
  if (!obj || typeof obj !== "object") return false;
  if (obj.quarantined === true) return true;
  const st = String(obj["quarantine-state"] ?? obj.quarantine_state ?? obj.quarantineState ?? "").toLowerCase();
  if (st === "quarantined") return true;
  if (String(obj.state || "").toUpperCase() === "QUARANTINED") return true;
  if (String(obj.reason || "").toLowerCase() === "quarantined") return true;
  return false;
}
function quarantineMessage(obj) {
  const reason = obj?.["quarantine-reason"] || obj?.quarantine_reason || obj?.quarantineReason;
  return reason
    ? `Restricted by media quarantine policy: ${reason}`
    : "This file is quarantined and cannot be viewed or downloaded.";
}

function ensureOnline() {
  if (offline) throw new Error(offline);
}
function apiJson(method, path, body, extraHeaders, opts) {
  ensureOnline();
  return window.cordisBrowser.apiJson(method, path, body, extraHeaders, opts);
}
async function fetchPresentation() {
  const version = presentationVersion;
  const result = await apiJson("GET", "/v1/presentation");
  if (version === presentationVersion) latestPresentation = result;
  return result;
}
async function fetchState() {
  ensureOnline();
  const tid = window.cordisBrowser.getSelectedThreadId?.();
  if (tid) {
    try {
      const res = await apiJson("GET", `/v1/threads/${tid}`);
      window.cordisBrowser.setSelectedThreadId?.(res.thread?.id ?? tid);
      return res;
    } catch (error) {
      if (error?.status !== 404) throw error;
      window.cordisBrowser.setSelectedThreadId?.(null);
    }
  }
  const res = await apiJson("GET", "/v1/state");
  window.cordisBrowser.setSelectedThreadId?.(res.thread?.id ?? null);
  return res;
}
async function fetchThreads() {
  return (await apiJson("GET", "/v1/threads")).threads || [];
}
async function fetchModels() {
  return (await apiJson("GET", "/v1/models")).models || [];
}
async function fetchModel() {
  return (await apiJson("GET", "/v1/models?catalog=false")).model || "";
}
async function openThreadState(id, searchAnchor, expectedGen) {
  ensureOnline();
  const gen = expectedGen ?? ++openThreadGen;
  await window.cordisBrowser.closeSource?.();
  const path = `/v1/threads/${id}`;
  const res = searchAnchor
    ? await apiJson("POST", path + "/open", {"search-anchor": searchAnchor})
    : await apiJson("GET", path);
  if (gen === openThreadGen) {
    window.cordisBrowser.setSelectedThreadId?.(res.thread?.id ?? id);
  }
  return res;
}
async function createThreadState(title) {
  ensureOnline();
  await window.cordisBrowser.closeSource?.();
  const res = await apiJson("POST", "/v1/threads", {title: title || "New conversation"});
  window.cordisBrowser.setSelectedThreadId?.(res.thread?.id ?? null);
  return res;
}
async function forkThreadState(turn, title) {
  ensureOnline();
  const tid = window.cordisBrowser.getSelectedThreadId?.() ?? state.thread?.id;
  if (!tid) throw new Error("Open a thread before forking.");
  await window.cordisBrowser.closeSource?.();
  const res = await apiJson("POST", `/v1/threads/${tid}/fork`, {turn, ...(title ? {title} : {})});
  window.cordisBrowser.setSelectedThreadId?.(res.thread?.id ?? tid);
  return res;
}

window.chat = {
  openSourceChunk(uuid, kind, offset) {
    if (!workspaceExt?.openChunk?.({uuid, kind, offset})) openSource({uuid, kind, offset});
  },
  fileDrag(active) {
    if (workspaceExt?.fileDrag?.(active)) return;
    const show = Boolean(active && dropEnabled);
    byId("drop-hint").hidden = !show;
    byId("composer")?.classList?.toggle?.("drag", show);
  },
  addDroppedFiles(files) {
    if (dropEnabled && workspaceExt?.drop?.(files)) return;
    if (dropEnabled) addFiles(files);
    else releaseFiles(files.map(file => file.token).filter(Boolean));
  },
  handleServerEvent(eventType, payload) {
    handleServerEvent(eventType, payload);
  },
  reloadPlugins(id) {
    return whenIdle(() => perform(async () => {
      ensureOnline();
      reloadingPlugins = true;
      try {
        const version = presentationVersion;
        const result = await window.cordisBrowser.reloadPlugins(id);
        if (result == null) throw new Error("The service returned an empty reload result.");
        if (version === presentationVersion && result.presentation) latestPresentation = result.presentation;
        else await fetchPresentation();
        const {reloaded = [], errors = []} = result;
        let refreshError;
        try { await refreshAfterReload(); }
        catch (error) { refreshError = error; }
        if (errors.length) {
          const detail = errors.map(err => `${err.id}: ${err.message}`).join("; ");
          const refreshDetail = refreshError ? ` Could not refresh: ${refreshError.message || refreshError}` : "";
          notice(`Reload failed (previous version kept): ${detail}${refreshDetail}`, "error");
        } else if (refreshError) {
          showError(refreshError);
        } else if (reloaded.length === 1) {
          notice(`Reloaded ${reloaded[0]}`);
        } else {
          notice(`Reloaded ${reloaded.length} plugins`);
        }
      } finally {
        reloadingPlugins = false;
      }
    }));
  },
  disconnect(message) {
    offline = message;
    generating = false;
    uploading = false;
    showUpload(null);
    notice(message, "error");
    syncControls();
  }
};

function plainTitle(raw) {
  if (!raw) return "";
  return String(raw)
    .replace(/!\[([^\]]*)\]\([^)]*\)/g, "$1")
    .replace(/\[([^\]]+)\]\([^)]*\)/g, "$1")
    .replace(/`([^`]*)`/g, "$1")
    .replace(/(\*\*|__)(.*?)\1/g, "$2")
    .replace(/(\*|_)(.*?)\1/g, "$2")
    .replace(/~~(.*?)~~/g, "$1")
    .replace(/^\s{0,3}(?:#{1,6}\s+|>\s+|[-*+]\s+|\d+\.\s+)/gm, "")
    .replace(/\s+/g, " ")
    .trim();
}
function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}
function status(node, text) {
  node.textContent = text || "";
  node.hidden = !text;
}
function notice(text, kind = "status") {
  const node = byId("notice");
  delete node.dataset.streamReconnect;
  node.dataset.kind = kind;
  status(node, text);
  workspaceExt?.notice?.(text);
}
function showError(error) {
  if (["thread-advanced", "thread-busy", "prompt-pending"].includes(error.reason)) stale = true;
  notice(error.message || String(error), error?.reason === "stopped" ? "status" : "error");
  syncControls();
}
function autosizeDraft() {
  draftSizeRaf = null;
  const draft = byId("draft");
  if (!draft || draft.hidden || typeof draft.style !== "object") return;
  lastDraftValue = draft.value;
  draft.style.height = "auto";
  const scrollH = draft.scrollHeight;
  if (Number.isFinite(scrollH) && scrollH > 0) {
    const computedMax = typeof window.getComputedStyle === "function"
      ? parseFloat(window.getComputedStyle(draft).maxHeight)
      : NaN;
    if (Number.isFinite(computedMax) && computedMax > 0 && scrollH > computedMax) {
      draft.style.height = computedMax + "px";
      draft.style.overflowY = "auto";
    } else {
      draft.style.height = scrollH + "px";
      draft.style.overflowY = "hidden";
    }
  } else {
    draft.style.height = "";
    draft.style.overflowY = "hidden";
  }
}
function scheduleAutosizeDraft() {
  const draft = byId("draft");
  if (!draft || draft.value === lastDraftValue) return;
  if (typeof requestAnimationFrame === "function") {
    if (draftSizeRaf === null) draftSizeRaf = requestAnimationFrame(autosizeDraft);
  } else {
    autosizeDraft();
  }
}
function isRunActiveHere() {
  return (generating || uploading) && activeRunGen === openThreadGen;
}
function syncSendButton() {
  const locked = busy || Boolean(offline);
  byId("send").disabled = locked || isRunActiveHere() || state.pending || stale || (!byId("draft").value.trim() && !attachments.length);
}
function syncControls() {
  const locked = busy || Boolean(offline);
  const runHere = isRunActiveHere();
  document.body.classList.toggle("chat-locked", locked);
  if (locked !== prevLocked || actionsDirty) {
    document.querySelectorAll(".action").forEach(button => { button.disabled = locked; });
    prevLocked = locked;
    actionsDirty = false;
  }
  if (runHere) {
    document.querySelectorAll(".fork.action").forEach(button => { button.disabled = true; });
  }
  byId("attach").hidden = !state["can-attach"];
  byId("attach").disabled = locked || runHere || state.pending || stale;
  const workspaceDrop = workspaceExt?.canDrop?.();
  const canDrop = (workspaceDrop ?? (!byId("attach").hidden && !byId("attach").disabled)) && !document.querySelector("dialog[open]");
  if (canDrop !== dropEnabled) {
    dropEnabled = canDrop;
    if (window.cordisNative?.setDropEnabled) {
      const nativeDropAllowed = window.cordisBrowser?.canUseNativeDrop ? window.cordisBrowser.canUseNativeDrop() : true;
      window.cordisNative.setDropEnabled(dropEnabled && nativeDropAllowed);
    }
    if (!dropEnabled) window.chat.fileDrag(false);
  }
  syncSendButton();
  byId("send").hidden = runHere;
  byId("stop").hidden = !runHere;
  byId("stop").textContent = uploading ? "Cancel upload" : "Stop";
  byId("transcript")?.setAttribute?.("aria-busy", String(generating && activeRunGen === openThreadGen));
  byId("recovery").hidden = busy || runHere || (!state.pending && !stale);
  byId("pending-label").textContent = stale ? "This conversation changed in another session." : "A prompt is waiting for a reply.";
  byId("reload").hidden = !stale;
  byId("retry").hidden = stale || !state.pending;
  byId("fork-root").hidden = !state.pending || stale;
  scheduleAutosizeDraft();
  if (cuStatusPill) {
    const pillOffline = Boolean(offline);
    if (!cuStatusPill.busy) {
      cuStatusPill.killBtn.disabled = pillOffline;
      cuStatusPill.permBtn.disabled = pillOffline;
    }
  }
  workspaceExt?.sync?.(locked);
  for (const listener of syncListeners) {
    try { listener(locked); } catch (_) {}
  }
  for (const listener of syncControlListeners) {
    try { listener({locked, offline: Boolean(offline), pending: Boolean(state.pending), stale, generating, uploading}); }
    catch (_) {}
  }
}
async function perform(work) {
  if (busy || offline) return;
  ++focusVersion;
  const activeBefore = document.activeElement;
  const wasInThreadList = Boolean(activeBefore?.closest?.("#threads"));
  busy = true;
  let finished;
  idle = new Promise(resolve => { finished = resolve; });
  syncControls();
  notice("");
  try { await work(); }
  catch (error) { showError(error); }
  finally {
    busy = false;
    finished();
    syncControls();
    if (wasInThreadList && (!document.activeElement || document.activeElement === document.body)) {
      const target = state.thread?.id != null
        ? byId("threads")?.querySelector?.(`[data-thread="${state.thread.id}"]`)
        : null;
      (target || byId("new-thread"))?.focus?.({preventScroll: true});
    }
  }
}
async function whenIdle(work) {
  // A previously awakened waiter may already have started the next action.
  while (busy && !offline) await idle;
  if (!offline) return work();
}
function sidebar(open) {
  const wasOpen = document.body.classList.contains("with-sidebar");
  document.body.classList.toggle("with-sidebar", open);
  byId("toggle-threads").setAttribute("aria-expanded", String(open));
  byId("scrim").hidden = !open;
  const mainEl = byId("reading")?.closest?.("main");
  if (mainEl && "inert" in mainEl) mainEl.inert = Boolean(open);
  if (open && !wasOpen) {
    prevSidebarFocus = document.activeElement;
    byId("new-thread")?.focus?.({preventScroll: true});
  } else if (!open && wasOpen) {
    const sidebarEl = byId("sidebar");
    if (sidebarEl?.contains?.(document.activeElement) || document.activeElement === document.body) {
      const target = prevSidebarFocus?.isConnected ? prevSidebarFocus : byId("toggle-threads");
      target?.focus?.({preventScroll: true});
    }
    prevSidebarFocus = null;
  }
}
const SIDEBAR_COLLAPSE_KEY = "cordis.sidebar.collapsed";
let navTip = null;
function hideNavTip() {
  navTip?.classList?.remove?.("show");
  navTip?.setAttribute?.("aria-hidden", "true");
}
function showNavTip(el) {
  if (!navTip || !el || !document.body?.classList?.contains?.("sidebar-collapsed")) return hideNavTip();
  if (window.matchMedia?.("(max-width: 900px)")?.matches) return hideNavTip();
  if (typeof el.getBoundingClientRect !== "function") return hideNavTip();
  const label = (el.querySelector?.(".lbl")?.textContent || el.dataset?.tip || el.getAttribute?.("aria-label") || el.textContent || "").trim();
  if (!label) return hideNavTip();
  navTip.textContent = label;
  const r = typeof el.zRect === "function" ? el.zRect() : el.getBoundingClientRect();
  navTip.style.left = (r.right + 12) + "px";
  navTip.style.top = (r.top + r.height / 2) + "px";
  navTip.classList.add("show");
  navTip.setAttribute("aria-hidden", "false");
}
function sideFade() {
  const nav = byId("threads");
  if (!nav?.classList) return;
  nav.classList.toggle("ft", nav.scrollTop > 2);
  nav.classList.toggle("fb", nav.scrollTop + nav.clientHeight < nav.scrollHeight - 2);
}
function setSidebarCollapsed(collapsed, persist = true) {
  const next = Boolean(collapsed);
  document.body?.classList?.toggle?.("sidebar-collapsed", next);
  const btn = byId("collapse-sidebar");
  if (btn) {
    const label = next ? "Expand sidebar" : "Collapse sidebar";
    btn.setAttribute?.("aria-expanded", String(!next));
    btn.setAttribute?.("aria-label", label);
    if (btn.dataset) btn.dataset.tip = label;
  }
  hideNavTip();
  if (persist) {
    try { window.localStorage?.setItem?.(SIDEBAR_COLLAPSE_KEY, next ? "1" : "0"); } catch (_) {}
  }
}
(() => {
  try {
    if (window.localStorage?.getItem?.(SIDEBAR_COLLAPSE_KEY) === "1") {
      setSidebarCollapsed(true, false);
    }
  } catch (_) {}
  const collapseBtn = byId("collapse-sidebar");
  if (collapseBtn?.addEventListener) {
    const toggle = () => setSidebarCollapsed(!document.body?.classList?.contains?.("sidebar-collapsed"));
    collapseBtn.addEventListener("click", toggle);
    collapseBtn.addEventListener("keydown", event => {
      if (event.key === "Enter" || event.key === " " || event.code === "Space") {
        event.preventDefault();
        toggle();
      }
    });
  }
  const threadsNav = byId("threads");
  if (threadsNav?.addEventListener) {
    threadsNav.addEventListener("scroll", () => { sideFade(); hideNavTip(); }, {passive: true});
  }
  const sidebarEl = byId("sidebar");
  if (typeof document.createElement === "function" && document.body?.append && sidebarEl?.addEventListener) {
    navTip = element("div", "navtip");
    navTip.id = "navtip";
    navTip.setAttribute?.("role", "tooltip");
    navTip.setAttribute?.("aria-hidden", "true");
    document.body.append(navTip);
    const tipTarget = event => event.target?.closest?.("#sidebar button, #sidebar [role='button']");
    sidebarEl.addEventListener("pointerover", event => {
      const target = tipTarget(event);
      if (target) showNavTip(target);
      else hideNavTip();
    });
    sidebarEl.addEventListener("pointerleave", hideNavTip);
    sidebarEl.addEventListener("focusin", event => {
      const target = tipTarget(event);
      if (target?.matches?.(":focus-visible")) showNavTip(target);
    });
    sidebarEl.addEventListener("focusout", hideNavTip);
    sidebarEl.addEventListener("click", hideNavTip);
  }
})();

byId("toggle-threads").onclick = () => sidebar(!document.body.classList.contains("with-sidebar"));
byId("scrim").onclick = () => sidebar(false);
window.addEventListener("resize", () => {
  if (document.body.classList.contains("with-sidebar") && !byId("toggle-threads").getClientRects().length) sidebar(false);
  sideFade();
  hideNavTip();
  lastDraftValue = null;
  scheduleAutosizeDraft();
});
document.addEventListener("keydown", event => {
  if (event.key === "Escape" && !document.querySelector("dialog[open]")) sidebar(false);
});

function isHiddenThread(thread) {
  if (!thread || typeof thread !== "object") return false;
  const vis = String(thread.visibility || "").trim().toLowerCase();
  if (vis && vis !== "normal") return true;
  if (typeof window.cordisShellFilters?.isHiddenThread === "function" && window.cordisShellFilters.isHiddenThread(thread)) {
    return true;
  }
  return false;
}
function listThreads() {
  const nav = byId("threads");
  const shellPageOpen = Boolean(byId("reading")?.closest?.("main")?.classList?.contains?.("with-shell-page"));
  const selected = (workspaceExt?.isActive?.() || shellPageOpen) ? null : state.thread?.id;
  const visibleThreads = threads.filter(t => t && !isHiddenThread(t));
  if (typeof threadsRenderer === "function") {
    threadsRenderer(nav, {threads: visibleThreads, selectedId: selected, openThread, plainTitle, sideFade});
    actionsDirty = true;
    if (typeof requestAnimationFrame === "function") requestAnimationFrame(sideFade);
    else sideFade();
    return;
  }
  nav.replaceChildren();
  for (const thread of visibleThreads) {
    const button = element("button", "action");
    const label = plainTitle(thread.title) || thread.title;
    button.append(element("span", "thread-label", label));
    button.title = label;
    button.dataset.thread = thread.id;
    button.setAttribute("aria-current", String(selected === thread.id));
    button.onclick = () => perform(() => openThread(thread.id));
    nav.append(button);
  }
  if (!visibleThreads.length) nav.append(element("p", "muted", "No saved threads"));
  actionsDirty = true;
  if (typeof requestAnimationFrame === "function") requestAnimationFrame(sideFade);
  else sideFade();
}
function setThreads(next) {
  if (Array.isArray(next)) {
    threads = next.filter(t => t && !isHiddenThread(t));
    listThreads();
  }
  return threads;
}
async function refreshThreads() {
  ensureOnline();
  const next = await fetchThreads();
  threads = next.filter(t => t && !isHiddenThread(t));
  listThreads();
  return threads;
}
function remember(thread) {
  if (!thread || isHiddenThread(thread)) return;
  const idx = threads.findIndex(item => item && item.id === thread.id);
  if (idx >= 0) {
    threads[idx] = {...threads[idx], ...thread};
  } else {
    threads.unshift(thread);
  }
}
function toolActivity(name, outcome, row, files, detail, msgCtx) {
  const showDetails = showToolCallsEnabled();
  if (!showDetails) {
    if (files?.length) {
      const transcript = byId("transcript");
      const group = element("div", "tool-batch tool-attachments-only");
      const cards = element("div", "attachments");
      drawAttachments(cards, files, null, msgCtx || {role: "tool", toolName: name || "", messageId: null});
      group.append(cards);
      transcript.append(group);
      return group;
    }
    return null;
  }
  if (!row) {
    const transcript = byId("transcript");
    let group = transcript.lastElementChild;
    if (!group?.classList.contains("tool-batch")) {
      group = element("div", "tool-batch");
      const disclosure = element("details", "tool-details");
      const log = element("div", "tool-log");
      log.setAttribute("role", "log");
      log.setAttribute("aria-label", "Tool activity");
      disclosure.append(element("summary", null, "Working…"), log);
      group.append(disclosure);
      transcript.append(group);
    }
    row = element("p", "tool-activity");
    group.querySelector(".tool-log").append(row);
  }
  row.dataset.status = outcome;
  row.textContent = name + " · " + outcome.replaceAll("_", " ");
  if (detail) row.append(element("span", "tool-diagnostic", detail));
  const group = row.closest(".tool-batch");
  const rows = group.querySelectorAll(".tool-activity");
  const incomplete = group.querySelectorAll('.tool-activity:not([data-status="running"]):not([data-status="succeeded"])').length;
  group.querySelector("summary").textContent = group.querySelector('[data-status="running"]') ? "Working…" :
    rows.length + (rows.length === 1 ? " tool call" : " tool calls") + (incomplete ? " · " + incomplete + " incomplete" : "");
  if (files?.length) {
    const cards = element("div", "attachments");
    drawAttachments(cards, files, null, msgCtx || {role: "tool", toolName: name || "", messageId: null});
    group.append(cards);
  }
  return row;
}
const ARTIFACT_DL_ICON = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 4v11m0 0-4.5-4.5M12 15l4.5-4.5M5 19h14"/></svg>`;
const ARTIFACT_OK_ICON = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 13l4 4L19 7"/></svg>`;
const FORK_ICON = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="18" r="3"/><circle cx="6" cy="6" r="3"/><circle cx="18" cy="6" r="3"/><path d="M18 9v2c0 .6-.4 1-1 1H7c-.6 0-1-.4-1-1V9"/><path d="M12 12v3"/></svg>`;

function artifactMeta(name) {
  const raw = typeof name === "string" ? name : "";
  const dot = raw.lastIndexOf(".");
  const ext = dot > 0 ? raw.slice(dot + 1).toLowerCase() : "";
  if (ext === "docx" || ext === "doc") return {typeClass: "is-docx", badge: ext.toUpperCase(), kindLabel: "Word document"};
  if (ext === "pdf") return {typeClass: "is-pdf", badge: "PDF", kindLabel: "PDF document"};
  if (ext === "csv" || ext === "xlsx" || ext === "xls" || ext === "tsv") {
    return {typeClass: "is-sheet", badge: ext === "csv" ? "CSV" : ext === "tsv" ? "TSV" : "XLS", kindLabel: "Spreadsheet"};
  }
  if (ext === "rtf" || ext === "txt" || ext === "md") return {typeClass: "is-doc", badge: ext.toUpperCase(), kindLabel: "Document"};
  return null;
}

function canDownloadArtifact(file) {
  if (isQuarantined(file)) return false;
  return Boolean(file?.uuid && (
    typeof window.cordisBrowser?.downloadFile === "function"
    || typeof window.cordisBrowser?.openSource === "function"
    || typeof fetch === "function"
  ));
}

async function downloadArtifact(file, btn) {
  if (isQuarantined(file)) {
    showError(new Error(quarantineMessage(file)));
    return;
  }
  if (!btn || btn.dataset.s || offline) return;
  const iconEl = btn.querySelector?.(".k9-dl-i");
  const labelEl = btn.querySelector?.(".k9-dl-t");
  const calm = Boolean(window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches);
  const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
  const restore = () => {
    delete btn.dataset.s;
    btn.style?.removeProperty?.("--p");
    btn.removeAttribute?.("aria-busy");
    if (iconEl) iconEl.innerHTML = ARTIFACT_DL_ICON;
    if (labelEl) labelEl.textContent = "Download";
  };
  btn.dataset.s = "run";
  btn.setAttribute?.("aria-busy", "true");
  if (labelEl) labelEl.textContent = "Downloading";
  btn.style?.setProperty?.("--p", "0%");
  const bump = () => { if (btn.dataset.s === "run") btn.style?.setProperty?.("--p", "86%"); };
  if (typeof requestAnimationFrame === "function") {
    requestAnimationFrame(() => requestAnimationFrame(bump));
  } else {
    bump();
  }
  const startedAt = Date.now();
  try {
    ensureOnline();
    if (typeof window.cordisBrowser?.downloadFile === "function") {
      await window.cordisBrowser.downloadFile(file.uuid, file.name);
    } else {
      let savedDirectly = false;
      const dlUrl = file["content-url"] || file["download-url"] || `/v1/workspace/files/${encodeURIComponent(file.uuid)}/content`;
      if (typeof fetch === "function") {
        try {
          const resp = await fetch(dlUrl, {credentials: "omit", mode: "same-origin"});
          if (resp.ok) {
            const blob = await resp.blob();
            const dlBlob = typeof Blob === "function" ? new Blob([blob], {type: "application/octet-stream"}) : blob;
            const href = URL.createObjectURL(dlBlob);
            const anchor = document.createElement("a");
            anchor.href = href;
            anchor.download = file.name || "download";
            anchor.rel = "noopener noreferrer";
            anchor.style.display = "none";
            document.body?.append?.(anchor);
            anchor.click?.();
            anchor.remove?.();
            setTimeout(() => URL.revokeObjectURL(href), 2000);
            savedDirectly = true;
          }
        } catch (_) {}
      }
      if (!savedDirectly) {
        if (typeof window.cordisBrowser?.openSource === "function") {
          await window.cordisBrowser.openSource({uuid: file.uuid});
        } else {
          throw new Error(`Could not download ${file.name || "file"}.`);
        }
      }
    }
    if (!calm) await wait(Math.max(0, 500 - (Date.now() - startedAt)));
    if (btn.isConnected === false) return;
    btn.dataset.s = "end";
    btn.style?.setProperty?.("--p", "100%");
    await wait(calm ? 0 : 280);
    if (btn.isConnected === false) return;
    btn.dataset.s = "done";
    btn.removeAttribute?.("aria-busy");
    if (iconEl) iconEl.innerHTML = ARTIFACT_OK_ICON;
    if (labelEl) labelEl.textContent = "Downloaded";
    await wait(1800);
    if (btn.isConnected !== false) restore();
  } catch (error) {
    restore();
    showError(error);
  }
}

function drawAttachments(container, files, remove, msgCtx) {
  container.replaceChildren();
  container.classList.toggle("published-attachments", !remove);
  container.hidden = !files.length;
  const locked = busy || Boolean(offline);
  const isUserAttachment = msgCtx?.role === "user";
  for (const file of files) {
    const quarantined = isQuarantined(file);
    const opensSource = !remove && !quarantined && Boolean(state["source-extensions"]);
    const fileMeta = !remove && !quarantined ? artifactMeta(file.name) : null;
    const artifact = isUserAttachment ? null : fileMeta;
    const chip = element(opensSource ? "button" : "div", "attachment");
    if (isUserAttachment) chip.classList.add("is-user-file");
    if (quarantined) {
      chip.classList.add("is-quarantined");
      chip.dataset.quarantined = "true";
      chip.title = quarantineMessage(file);
    }
    if (artifact) {
      chip.classList.add("is-artifact", artifact.typeClass);
    }
    if (opensSource) {
      chip.type = "button";
      chip.classList.add("action");
      chip.disabled = locked;
      chip.onclick = () => openSource({uuid: file.uuid}, chip);
      chip.setAttribute("aria-label", "Open " + file.name);
    }
    const icon = element("span", "attachment-icon" + (artifact ? " " + artifact.typeClass : ""));
    icon.setAttribute("aria-hidden", "true");
    if (artifact) {
      icon.append(element("span", "artifact-badge", artifact.badge));
    }
    const detail = element("span", "attachment-detail");
    const name = element("span", "attachment-name", file.name);
    name.title = file.name;
    detail.append(name);
    const metaParts = [];
    if (quarantined) metaParts.push("Quarantined");
    if (fileMeta?.kindLabel) metaParts.push(fileMeta.kindLabel);
    else if (isUserAttachment && !quarantined) metaParts.push("File");
    if (Number.isFinite(file.size)) {
      const unit = file.size >= 1048576 ? ["MB", 1048576] : file.size >= 1024 ? ["KB", 1024] : ["B", 1];
      metaParts.push(new Intl.NumberFormat(undefined, {maximumFractionDigits: 1}).format(file.size / unit[1]) + " " + unit[0]);
    }
    if (metaParts.length) {
      detail.append(element("small", null, metaParts.join(" · ")));
    }
    chip.append(icon, detail);
    if (remove) {
      const button = element("button", "attachment-remove action", "×");
      button.type = "button";
      button.setAttribute("aria-label", "Remove " + file.name);
      button.onclick = () => remove(file.token);
      chip.append(button);
    }
    const extraActions = !remove && !quarantined && workspaceExt?.attachmentActions?.(file, locked, msgCtx);
    const actionNodes = !isUserAttachment && extraActions
      ? (Array.isArray(extraActions) ? [...extraActions] : [extraActions])
      : [];
    if (artifact && canDownloadArtifact(file)) {
      const dlBtn = element("button", "primary action k9-dl");
      dlBtn.type = "button";
      dlBtn.disabled = locked;
      dlBtn.setAttribute("aria-label", "Download " + file.name);
      const dlIcon = element("span", "k9-dl-i");
      dlIcon.innerHTML = ARTIFACT_DL_ICON;
      const dlLabel = element("span", "k9-dl-t", "Download");
      dlBtn.append(dlIcon, dlLabel);
      dlBtn.onclick = () => downloadArtifact(file, dlBtn);
      actionNodes.push(dlBtn);
    }
    if (actionNodes.length) {
      const group = element("span", artifact ? "file-case-actions k9-art " + artifact.typeClass : "file-case-actions");
      if (artifact) {
        const actsWrap = element("span", "k9-art-acts");
        actsWrap.append(...actionNodes);
        group.append(chip, actsWrap);
      } else {
        group.append(chip, ...actionNodes);
      }
      container.append(group);
    } else {
      container.append(chip);
    }
  }
  actionsDirty = true;
}
function openSource(params, triggerEl) {
  if (isQuarantined(params)) {
    showError(new Error(quarantineMessage(params)));
    return;
  }
  const noticeEl = byId("notice");
  const prevBusy = triggerEl?.getAttribute?.("aria-busy");
  triggerEl?.setAttribute?.("aria-busy", "true");
  notice("Opening source…", "waiting");
  Promise.resolve().then(() => {
    ensureOnline();
    return window.cordisBrowser.openSource(params);
  }).then(() => {
    if (noticeEl?.textContent === "Opening source…") notice("");
  }).catch(showError).finally(() => {
    if (triggerEl) {
      if (prevBusy == null) triggerEl.removeAttribute?.("aria-busy");
      else triggerEl.setAttribute?.("aria-busy", prevBusy);
    }
  });
}
function withoutCitationMarkers(text) {
  return text.replace(/\[\[(?:pdf|text|docx|image|video):[^\r\n]*?\]\]/g, "[Unverified source]");
}
function citationButton(row, source, index) {
  if (isQuarantined(source)) {
    const badge = element("span", "citation is-quarantined");
    badge.dataset.quarantined = "true";
    badge.append(element("span", "citation-name", source.name));
    badge.append(element("span", "citation-page", "Quarantined"));
    badge.title = quarantineMessage(source);
    badge.setAttribute("aria-label", source.name + " (quarantined)");
    return badge;
  }
  const button = element("button", "citation");
  button.append(element("span", "citation-name", source.name));
  if (source.page) button.append(element("span", "citation-page", "p. " + source.page));
  button.type = "button";
  button.title = source.quote ? source.name + " · " + source.quote : source.name;
  button.setAttribute("aria-label", source.name + (source.page ? ", page " + source.page : ""));
  button.onclick = () => openSource({uuid: source.uuid, "message-id": row.id, citation: index}, button);
  return button;
}
function safeWebUrl(raw) {
  if (typeof raw !== "string" || !/^https?:\/\//i.test(raw)) return null;
  let url;
  try { url = new URL(raw); } catch { return null; }
  if ((url.protocol !== "http:" && url.protocol !== "https:") || !url.hostname || url.username || url.password) return null;
  return url.href;
}
function sanitizeProseStyles(root) {
  for (const el of (root?.querySelectorAll?.("[style]") || [])) {
    const tag = el.tagName?.toUpperCase?.();
    if ((tag === "TH" || tag === "TD") && !el.getAttribute?.("data-align")) {
      const m = String(el.getAttribute?.("style") || "").match(/(?:^|;)\s*text-align\s*:\s*(left|center|right)\s*(?:;|$)/i);
      if (m) el.setAttribute?.("data-align", m[1].toLowerCase());
    }
    el.removeAttribute?.("style");
  }
}
function resolveAppLink(rawHref) {
  if (typeof rawHref !== "string" || !rawHref.trim()) return null;
  for (const handler of appLinkHandlers) {
    try {
      const resolved = handler(rawHref);
      if (resolved && typeof resolved.onClick === "function") {
        const normalized = typeof resolved.normalized === "string" && resolved.normalized.trim()
          ? resolved.normalized.trim()
          : rawHref.trim();
        return {normalized, onClick: resolved.onClick};
      }
    } catch (_) {}
  }
  return null;
}
function applyAppLink(anchorEl, rawHref) {
  if (!anchorEl || anchorEl.querySelector?.("button")) return false;
  const resolved = resolveAppLink(rawHref);
  if (!resolved) return false;
  anchorEl.href = "#";
  anchorEl.setAttribute?.("href", "#");
  if (anchorEl.classList && typeof anchorEl.classList.add === "function") {
    anchorEl.classList.add("link", "app-link");
  } else {
    const cls = new Set(String(anchorEl.className || "").split(/\s+/).filter(Boolean));
    cls.add("link");
    cls.add("app-link");
    anchorEl.className = Array.from(cls).join(" ");
  }
  if (anchorEl.dataset) anchorEl.dataset.appLink = resolved.normalized;
  else anchorEl.setAttribute?.("data-app-link", resolved.normalized);
  anchorEl.removeAttribute?.("target");
  anchorEl.removeAttribute?.("rel");
  anchorEl.onclick = ev => {
    ev?.preventDefault?.();
    resolved.onClick();
  };
  return true;
}
function sanitizeProseLinks(root) {
  sanitizeProseStyles(root);
  for (const link of root.querySelectorAll("a[href]")) {
    const rawHref = link.getAttribute("href");
    const safe = safeWebUrl(rawHref);
    if (!safe || link.querySelector("button")) {
      if (!link.querySelector("button") && applyAppLink(link, rawHref)) continue;
      link.replaceWith(...link.childNodes);
      continue;
    }
    link.href = safe;
    link.title = safe;
    link.className = "link";
    link.target = "_blank";
    link.rel = "noopener noreferrer";
  }
}
function primaryCaseFromContext() {
  const ctx = state["case-context"];
  if (!ctx || typeof ctx !== "object") return null;
  const list = Array.isArray(ctx.cases) ? ctx.cases : [];
  if (ctx.home != null) {
    const found = list.find(c => c && String(c.id) === String(ctx.home));
    if (found) return found;
  }
  if (list.length) return list[0];
  if (ctx.id != null) return ctx;
  return null;
}
function openBracketCitation(label, triggerEl) {
  const primary = primaryCaseFromContext();
  const caseId = primary?.id ?? state["case-context"]?.home ?? state["case-context"]?.id ?? state.thread?.["case-id"] ?? null;
  const helpers = window.caseWorkspace?.helpers;
  if (caseId != null && typeof helpers?.openCaseTab === "function") {
    const normalize = value => String(value || "").toLowerCase().replace(/[^a-z0-9]+/g, " ").trim();
    const target = normalize(label);
    const noticeEl = byId("notice");
    const prevBusy = triggerEl?.getAttribute?.("aria-busy");
    triggerEl?.setAttribute?.("aria-busy", "true");
    Promise.resolve().then(async () => {
      if (typeof apiJson === "function") {
        try {
          const detail = await apiJson("GET", "/v1/cases/" + encodeURIComponent(caseId));
          const files = detail?.case?.files || detail?.files || [];
          const match = files.find(f => {
            const name = normalize(f?.name || f?.title || "");
            return name && target && (name === target || name.includes(target) || target.includes(name));
          });
          if (match?.uuid && !isQuarantined(match)) {
            openSource({uuid: match.uuid, "case-id": caseId}, triggerEl);
            return;
          }
          if (match?.uuid) {
            await helpers.openCaseTab(caseId, "evidence", {focusId: match.uuid});
            return;
          }
        } catch (_) {}
      }
      await helpers.openCaseTab(caseId, "evidence", {search: label});
      if (noticeEl?.textContent === "Opening source…") notice("");
    }).catch(() => {
      notice("Source reference: " + label);
    }).finally(() => {
      if (triggerEl) {
        if (prevBusy == null) triggerEl.removeAttribute?.("aria-busy");
        else triggerEl.setAttribute?.("aria-busy", prevBusy);
      }
    });
    return;
  }
  notice("Source reference: " + label);
}
function linkBracketCitations(root) {
  if (!root || typeof document.createTreeWalker !== "function" || typeof NodeFilter === "undefined") return;
  const pattern = /\[([^\[\]\r\n]{2,80})\]/g;
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const replacements = [];
  while (walker.nextNode()) {
    const node = walker.currentNode;
    const parent = node.parentElement;
    if (parent && typeof parent.closest === "function" && parent.closest("code, pre, a, button, script, style")) {
      continue;
    }
    const value = node.nodeValue || "";
    if (!value.includes("[")) continue;
    let end = 0;
    const pieces = [];
    for (const match of value.matchAll(pattern)) {
      const label = match[1].trim();
      if (!label || label === "Unverified source" || !/[A-Za-z]/.test(label)) continue;
      if (/^["'{[!]/.test(label) || /https?:\/\//i.test(label)) continue;
      if (match.index > end) pieces.push(value.slice(end, match.index));
      const btn = element("button", "citation bracket-cite", label);
      btn.type = "button";
      btn.title = label;
      btn.setAttribute("aria-label", "Source: " + label);
      btn.onclick = () => openBracketCitation(label, btn);
      pieces.push(btn);
      end = match.index + match[0].length;
    }
    if (pieces.length) {
      if (end < value.length) pieces.push(value.slice(end));
      replacements.push([node, pieces]);
    }
  }
  replacements.forEach(([node, pieces]) => node.replaceWith(...pieces));
}
function renderMarkdownFragment(text) {
  const template = element("template");
  template.innerHTML = markdown.render(text, {webLinks: true});
  sanitizeProseLinks(template.content);
  return template.content;
}
function formatRedTeamVerdictJson(raw) {
  if (typeof raw !== "string") return raw;
  let trimmed = raw.trim();
  if (!trimmed || trimmed.length > 65536) return raw;
  const fence = trimmed.match(/^```(?:json)?\s*\n([\s\S]*?)\n```$/i);
  if (fence) trimmed = fence[1].trim();
  if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return raw;
  let obj;
  try { obj = JSON.parse(trimmed); } catch (_) { return raw; }
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) return raw;
  if (typeof obj.verdict !== "string" || typeof obj.summary !== "string") return raw;
  if (obj.critiques !== undefined && !Array.isArray(obj.critiques)) return raw;
  const verdictRaw = obj.verdict.trim();
  const summary = obj.summary.trim();
  if (!verdictRaw || !summary) return raw;
  const upper = verdictRaw.toUpperCase();
  const label = upper === "CLEAR" ? "Clear"
    : upper === "REVISE" ? "Needs revision"
    : upper === "UNAVAILABLE" ? "Unavailable"
    : verdictRaw.charAt(0).toUpperCase() + verdictRaw.slice(1).toLowerCase();
  const lines = [`**Review: ${label}** — ${summary}`];
  const critiques = Array.isArray(obj.critiques) ? obj.critiques : [];
  if (critiques.length) {
    lines.push("");
    for (const c of critiques) {
      if (typeof c === "string" && c.trim()) {
        lines.push(`- ${c.trim()}`);
      } else if (c && typeof c === "object") {
        const tags = [c.severity, c.category].filter(v => typeof v === "string" && v.trim()).map(v => v.trim());
        const issue = typeof c.issue === "string" ? c.issue.trim() : "";
        const fix = typeof c.fix === "string" ? c.fix.trim() : "";
        const art = typeof c.artifact_id === "string" ? c.artifact_id.trim() : "";
        const head = tags.length ? `**${tags.join(" · ")}**: ` : "";
        const body = [issue, fix ? `Fix: ${fix}` : "", art ? `(${art})` : ""].filter(Boolean).join(" — ");
        if (head || body) lines.push(`- ${head}${body}`);
      }
    }
  }
  return lines.join("\n");
}
function assistantContent(prose, row) {
  const rawContent = row.content || "";
  const citations = state["source-extensions"] ? row.citations ?? [] : [];
  const content = citations.length ? rawContent : formatRedTeamVerdictJson(rawContent);
  const clean = state["source-extensions"] ? withoutCitationMarkers : value => value;
  const plain = [];
  let offset = 0;
  citations.forEach((source, index) => {
    plain.push(clean(content.slice(offset, source.start)), citationButton(row, source, index));
    offset = source.end;
  });
  plain.push(clean(content.slice(offset)) + (row.refusal || ""));
  if (content.length > 65536) {
    prose.replaceChildren(...plain);
    return;
  }
  // Use a per-render marker so only saved, verified citations can become buttons.
  const nonce = citations.length ? crypto.getRandomValues(new Uint32Array(4)).join("-") : "";
  const template = element("template");
  template.innerHTML = markdown.render(plain.map((part, i) =>
    typeof part === "string" ? part : `\uE000${nonce}:${i}\uE001`).join(""), {webLinks: true});
  if (citations.length) {
    const pattern = new RegExp(`\uE000${nonce}:(\\d+)\uE001`, "g");
    const nodes = document.createTreeWalker(template.content, NodeFilter.SHOW_TEXT);
    const replacements = [];
    let found = 0;
    while (nodes.nextNode()) {
      const node = nodes.currentNode;
      const pieces = [], value = node.nodeValue;
      let end = 0;
      for (const match of value.matchAll(pattern)) {
        pieces.push(value.slice(end, match.index), plain[Number(match[1])]);
        end = match.index + match[0].length;
        found++;
      }
      if (pieces.length) replacements.push([node, [...pieces, value.slice(end)]]);
    }
    if (found !== citations.length) {
      prose.replaceChildren(...plain);
      return;
    }
    replacements.forEach(([node, pieces]) => node.replaceWith(...pieces));
  }
  sanitizeProseLinks(template.content);
  linkBracketCitations(template.content);
  prose.replaceChildren(template.content);
}
function releaseFiles(tokens) {
  if (tokens.length && !offline) window.cordisBrowser.releaseFiles(tokens).catch(showError);
}
function drawDraftFiles() {
  drawAttachments(byId("draft-files"), attachments, token => {
    const index = attachments.findIndex(file => file.token === token);
    attachments = attachments.filter(file => file.token !== token);
    releaseFiles([token]);
    drawDraftFiles();
    (byId("draft-files").querySelectorAll("button")[Math.min(index, attachments.length - 1)] || byId("attach")).focus();
  });
  syncControls();
}
function addFiles(files) {
  const list = Array.isArray(files) ? files : [];
  const quarantined = list.filter(file => isQuarantined(file));
  const invalid = list.filter(file => !isQuarantined(file) && !file.token);
  const accepted = list.filter(file => file.token && !isQuarantined(file));
  if (quarantined.length) {
    releaseFiles(quarantined.filter(file => file.token).map(file => file.token));
  }
  attachments = attachments.concat(accepted);
  drawDraftFiles();
  const msgs = [];
  if (quarantined.length) {
    msgs.push("Cannot attach quarantined file" + (quarantined.length > 1 ? "s" : "") + ": " + quarantined.map(file => file.name || "file").join(", ") + ".");
  }
  if (invalid.length) {
    msgs.push("Could not attach " + invalid.map(file => file.name).join(", ") + ". Choose regular files.");
  }
  notice(msgs.join(" "), "error");
  if (accepted.length) byId("draft").focus();
}
byId("attach").onclick = () => perform(async () => {
  ensureOnline();
  addFiles(await window.cordisBrowser.pickFiles());
});
document.addEventListener("keydown", event => {
  if (primaryShortcutPressed(event) && !event.shiftKey && !event.altKey
      && event.key.toLowerCase() === "o" && dropEnabled && !document.querySelector("dialog[open]")
      && !byId("attach").hidden && !byId("chat-footer").hidden) {
    event.preventDefault();
    byId("attach").click();
  }
});
function showUpload(event) {
  for (const listener of uploadProgressListeners) {
    try { listener(event); } catch (_) {}
  }
  byId("upload").hidden = !event;
  if (!event) return;
  const label = "Saving " + event.index + " of " + event.count + " · " + event.name;
  if (byId("upload-label").textContent !== label) byId("upload-label").textContent = label;
  const bar = byId("upload-progress");
  if (event.size > 0) {
    bar.max = event.size;
    bar.value = event.bytes;
  } else {
    bar.removeAttribute("value");
  }
}
function formatMessageShortDate(row) {
  const raw = row?.["created-at"] ?? row?.created_at ?? row?.createdAt ?? row?.timestamp ?? row?.at;
  if (!raw) return "";
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) return "";
  return d.toLocaleDateString(undefined, {month: "short", day: "numeric"});
}
function userSpeakerLabel(row) {
  const displayName = String(window.cordisShellPrefs?.getDisplayName?.() || "").trim();
  const dateStr = formatMessageShortDate(row);
  if (displayName && dateStr) return `${displayName} · ${dateStr}`;
  if (displayName) return displayName;
  return "You";
}
function message(row, completed, pendingTurn) {
  const msgCtx = {role: row.role, toolName: row.name || "", messageId: row.id ?? null};
  if (row.role === "tool") {
    const files = row.turn === pendingTurn ? undefined : row.attachments;
    const activity = toolActivity(row.name, row.status, null, files, row.detail, msgCtx);
    if (!activity) return null;
    if (row.id != null) activity.dataset.message = row.id;
    if (row["call-message"] != null) activity.dataset.callMessage = row["call-message"];
    activity.dataset.call = row["call-id"] || "";
    activity.dataset.turn = row.turn;
    return activity;
  }
  const block = element("article", "message");
  block.dataset.role = row.role;
  if (row.id != null) block.dataset.message = row.id;
  if (row.turn != null) block.dataset.turn = row.turn;
  const content = row.content || "";
  const hasAttachments = Boolean(row.attachments?.length);
  const hasText = Boolean(content.trim());
  const isUserAttachmentsOnly = row.role === "user" && hasAttachments && !hasText;
  if (hasAttachments) block.classList.add("has-attachments");
  if (isUserAttachmentsOnly) block.classList.add("attachments-only");
  if (!isUserAttachmentsOnly) {
    block.append(element("h2", "speaker", row.role === "user" ? userSpeakerLabel(row) : displayName));
  }
  const prose = element("div", "prose");
  if (row.role === "assistant") {
    if (content || row.refusal || (state["source-extensions"] && row.citations?.length)) assistantContent(prose, row);
  }
  else if (content.length <= 65536 && /^ {0,3}(?:`{3,}|~{3,})/m.test(content)) {
    const template = element("template");
    template.innerHTML = markdown.render(content);
    sanitizeProseStyles(template.content);
    prose.append(template.content);
  } else prose.textContent = content;
  block.append(prose);
  if (row.role === "assistant" && row["web-sources"]?.length) {
    const sources = element("ul", "web-sources");
    sources.setAttribute("aria-label", "Web sources");
    for (const {url, title, host} of row["web-sources"]) {
      const safe = safeWebUrl(url);
      if (!safe) continue;
      const item = element("li");
      const link = element("a", "link", title || host);
      link.href = safe;
      link.title = safe;
      link.target = "_blank";
      link.rel = "noopener noreferrer";
      item.append(link);
      if (title && title !== host) item.append(" · " + host);
      sources.append(item);
    }
    if (sources.childElementCount) block.append(sources);
  }
  if (row.attachments?.length) {
    const files = element("div", "attachments");
    drawAttachments(files, row.attachments, null, msgCtx);
    block.append(files);
  }
  if (completed && row.role === "assistant" && !row.intermediate) {
    if (row["finish-reason"] === "length") block.append(element("p", "finish", "Model output limit reached."));
    const fork = element("button", "link fork action");
    fork.type = "button";
    fork.dataset.fork = row.turn;
    fork.title = "Fork here";
    fork.setAttribute("aria-label", "Fork after turn " + row.turn);
    fork.innerHTML = FORK_ICON;
    fork.onclick = () => threadDialog(row.turn);
    block.append(fork);
  }
  byId("transcript").append(block);
  return prose;
}
function notifyStateChange() {
  for (const listener of stateChangeListeners) {
    try { listener(state); } catch (_) {}
  }
}
function emitViewChange(view) {
  try {
    const ev = typeof CustomEvent === "function"
      ? new CustomEvent("cordis:view-change", {detail: {view}})
      : {type: "cordis:view-change", detail: {view}};
    window.dispatchEvent?.(ev);
  } catch (_) {}
}
function ensureThreadBackButton() {
  let btn = byId("thread-back");
  if (btn) return btn;
  const titleEl = byId("title");
  if (!titleEl?.parentNode) return null;
  btn = element("button", "thread-back");
  btn.id = "thread-back";
  btn.type = "button";
  btn.hidden = true;
  const chev = element("span", "thread-back-chev", "‹");
  chev.setAttribute("aria-hidden", "true");
  const label = element("span", "thread-back-label", "Home");
  btn.append(chev, label);
  btn.onclick = () => {
    const primary = primaryCaseFromContext();
    const caseId = primary?.id ?? state["case-context"]?.home ?? state["case-context"]?.id ?? state.thread?.["case-id"] ?? null;
    if (caseId != null && typeof window.caseWorkspace?.helpers?.showCase === "function") {
      window.caseWorkspace.helpers.showCase(caseId);
    } else {
      openHome();
    }
  };
  titleEl.before(btn);
  return btn;
}
function syncThreadBackButton(empty) {
  const btn = ensureThreadBackButton();
  if (!btn) return;
  const activeThread = Boolean(homeView) && !empty && !workspaceExt?.isActive?.() && Boolean(state.thread);
  btn.hidden = !activeThread;
  if (!activeThread) return;
  const primary = primaryCaseFromContext();
  const ref = primary?.["external-ref"] || primary?.external_ref || primary?.["case-number"] || primary?.case_number || primary?.code || "";
  const title = primary?.title || "";
  const caseRef = ref && title ? `${ref} · ${title}` : (ref || title || "");
  const labelText = caseRef ? String(caseRef).trim() : "Home";
  const labelEl = btn.querySelector?.(".thread-back-label");
  if (labelEl) labelEl.textContent = labelText;
  btn.title = caseRef ? `Back to ${labelText}` : "Back to Home";
  btn.setAttribute("aria-label", caseRef ? `Back to ${labelText}` : "Back to Home");
}
function syncHome() {
  const empty = Boolean(homeView) && state.messages.length === 0 && !state.pending;
  const greeting = byId("home-greeting");
  greeting.closest("main").classList.toggle("empty-chat", empty);
  greeting.hidden = !empty;
  if (empty) {
    const hour = new Date().getHours();
    greeting.textContent = homeView.greetings.findLast(([start]) => start <= hour)[1];
    if (homeContextControl && homeContextControl.parentNode !== byId("composer")) {
      byId("composer").prepend(homeContextControl);
    }
  } else if (homeContextControl && homeContextControl.parentNode === byId("composer")) {
    const slot = byId("header-context-slot");
    if (slot) slot.append(homeContextControl);
    else byId("choose-model").before(homeContextControl);
  }
  syncThreadBackButton(empty);
  byId("draft").placeholder = empty ? homeView.prompt : replyPrompt;
  notifyStateChange();
}

function toolDetailKey(detail, counts) {
  const turn = detail.closest?.(".tool-batch")?.querySelector?.(".tool-activity")?.dataset?.turn ?? "";
  const n = counts.get(turn) || 0;
  counts.set(turn, n + 1);
  return `${turn}:${n}`;
}
function applyState(next, threadStale = false) {
  const transcript = byId("transcript");
  const expanded = new Map();
  if (state.thread?.id === next.thread?.id) {
    const counts = new Map();
    transcript.querySelectorAll(".tool-details").forEach(detail => {
      expanded.set(toolDetailKey(detail, counts), detail.open);
    });
  }
  state = next;
  syncHome();
  stale = threadStale;
  remember(state.thread);
  if (!workspaceExt?.isActive?.()) {
    const titleLabel = plainTitle(state.thread?.title) || state.thread?.title || byId("new-thread-label").textContent;
    byId("title").textContent = titleLabel;
    byId("title").title = titleLabel;
  }
  transcript.replaceChildren();
  const pendingTurn = state.pending ? state.messages.at(-1)?.turn : null;
  for (const row of state.messages) message(row, true, pendingTurn);
  const restoreCounts = new Map();
  transcript.querySelectorAll(".tool-details").forEach(detail => {
    detail.open = expanded.get(toolDetailKey(detail, restoreCounts)) ?? false;
  });
  actionsDirty = true;
  listThreads();
  syncControls();
  notifyStateChange();
}
function openHome() {
  openThreadGen++;
  emitViewChange("home");
  workspaceExt?.showChat?.();
  const draft = byId("draft"), current = state.thread?.id;
  if (current != null) {
    if (draft?.value || attachments.length) drafts.set(current, {text: draft.value, attachments});
    else drafts.delete(current);
  } else if (attachments.length) {
    releaseFiles(attachments.map(file => file.token).filter(Boolean));
  }
  if (draft) draft.value = "";
  attachments = [];
  window.cordisBrowser?.setSelectedThreadId?.(null);
  try { Promise.resolve(window.cordisBrowser?.closeSource?.()).catch(() => {}); } catch (_) {}
  const nextState = {
    ...state,
    thread: null,
    messages: [],
    pending: false
  };
  delete nextState["case-context"];
  delete nextState.head;
  applyState(nextState);
  drawDraftFiles();
  sidebar(false);
  byId("draft")?.focus?.();
}
function toBottom() {
  const pane = byId("reading");
  if (pane) pane.scrollTop = pane.scrollHeight;
  isFollowingStream = true;
}
function selectThread(next) {
  openThreadGen++;
  emitViewChange("thread");
  workspaceExt?.showChat?.();
  const draft = byId("draft"), current = state.thread?.id;
  if (current !== next.thread.id) {
    if (draft.value || attachments.length) drafts.set(current, {text: draft.value, attachments});
    else drafts.delete(current);
    const saved = drafts.get(next.thread.id);
    draft.value = saved?.text || "";
    attachments = saved?.attachments || [];
  }
  applyState(next);
  drawDraftFiles();
  sidebar(false);
  toBottom();
}
async function openThread(id) {
  const gen = ++openThreadGen;
  const next = await openThreadState(id, undefined, gen);
  if (gen !== openThreadGen) return;
  selectThread(next);
}
byId("reload").onclick = () => perform(() => openThread(state.thread.id));

function threadDialog(turn) {
  if (turn === null || turn === undefined) {
    openHome();
    return;
  }
  forkTurn = turn;
  byId("thread-title").textContent = "Fork after turn " + turn;
  byId("create").textContent = "Create fork";
  byId("thread-name").value = "";
  byId("thread-dialog").showModal();
  syncControls();
  byId("thread-name").focus();
}
byId("new-thread").onclick = () => openHome();
byId("fork-root").onclick = () => threadDialog(0);
byId("thread-form").onsubmit = event => {
  event.preventDefault();
  const title = byId("thread-name").value.trim() || null;
  byId("thread-dialog").close();
  whenIdle(() => perform(async () => {
    selectThread(await (forkTurn === null ? createThreadState(title) : forkThreadState(forkTurn, title)));
    byId("draft").focus();
  }));
};
function bindDialogBackdropClose(dialog) {
  if (!dialog?.addEventListener || dialog.dataset?.backdropBound === "true") return;
  if (dialog.dataset) dialog.dataset.backdropBound = "true";
  let downOnBackdrop = false;
  dialog.addEventListener("pointerdown", event => { downOnBackdrop = event.target === dialog; });
  dialog.addEventListener("click", event => {
    if (event.target === dialog && downOnBackdrop) dialog.close?.();
    downOnBackdrop = false;
  });
}
document.querySelectorAll(".dismiss").forEach(button => { button.onclick = () => button.closest("dialog").close(); });
document.querySelectorAll("dialog").forEach(dialog => {
  dialog.addEventListener("close", syncControls);
  bindDialogBackdropClose(dialog);
});

function findModelPreset(id) {
  if (!Array.isArray(modelPresets) || !modelPresets.length) return null;
  return modelPresets.find(preset => preset.model === id) || null;
}
function defaultModelPreset() {
  if (!Array.isArray(modelPresets) || !modelPresets.length) return null;
  return modelPresets.find(preset => preset.default) || modelPresets[0];
}
function normalizeModelPresets(raw) {
  if (!Array.isArray(raw) || !raw.length) return null;
  const cleaned = raw
    .filter(item => item && typeof item.label === "string" && item.label.trim() && typeof item.model === "string" && item.model.trim())
    .map(item => ({
      label: item.label.trim(),
      model: item.model.trim(),
      description: typeof item.description === "string" ? item.description.trim() : "",
      default: Boolean(item.default)
    }));
  return cleaned.length ? cleaned : null;
}
function renderModelButton() {
  const preset = findModelPreset(model);
  const label = modelPresets ? (preset?.label || defaultModelPreset()?.label || "Choose model") : (model || "Choose model");
  byId("model-name").textContent = label;
  byId("choose-model").title = modelPresets ? ("Model: " + label) : (model || "Choose model");
  byId("choose-model").setAttribute(
    "aria-label",
    modelPresets
      ? ("Choose model, current level " + label)
      : (model ? "Choose model, current model " + model : "Choose model")
  );
}
function ensurePresetModelSynced() {
  if (!modelPresets || reconciledPresetModel) return;
  if (findModelPreset(model)) return;
  const fallback = defaultModelPreset();
  if (!fallback) return;
  reconciledPresetModel = true;
  model = fallback.model;
  renderModelButton();
  apiJson("PUT", "/v1/model", {model: fallback.model})
    .then(res => { if (res?.model) { model = res.model; renderModelButton(); } })
    .catch(() => {});
}
function setModel(value) {
  model = value || "";
  if (modelPresets && !findModelPreset(model)) {
    const fallback = defaultModelPreset();
    if (fallback) {
      model = fallback.model;
      renderModelButton();
      if (!reconciledPresetModel) {
        reconciledPresetModel = true;
        apiJson("PUT", "/v1/model", {model: fallback.model})
          .then(res => { if (res?.model) { model = res.model; renderModelButton(); } })
          .catch(() => {});
      }
      return;
    }
  }
  renderModelButton();
}
function selectModelId(id) {
  if (!id) return;
  byId("model-dialog").close();
  whenIdle(() => perform(async () => {
    reconciledPresetModel = true;
    setModel((await apiJson("PUT", "/v1/model", {model: id})).model || id);
    byId("draft").focus();
  }));
}
function renderPresetOptions() {
  const list = byId("catalog");
  list.replaceChildren();
  const activePreset = findModelPreset(model) || defaultModelPreset();
  let selectedButton = null;
  for (const preset of modelPresets || []) {
    const isSelected = Boolean(activePreset && preset.model === activePreset.model);
    const button = element("button", "model-preset-option");
    button.type = "button";
    button.setAttribute("role", "option");
    button.setAttribute("aria-selected", String(isSelected));
    button.dataset.model = preset.model;
    const copy = element("span", "model-preset-copy");
    const title = element("span", "model-preset-label", preset.label);
    copy.append(title);
    if (preset.description) copy.append(element("span", "model-preset-desc", preset.description));
    const check = element("span", "model-preset-check", isSelected ? "✓" : "");
    check.setAttribute("aria-hidden", "true");
    button.append(copy, check);
    button.onclick = () => selectModelId(preset.model);
    if (isSelected) selectedButton = button;
    list.append(button);
  }
  return selectedButton;
}
function filterModels() {
  if (modelPresets) {
    renderPresetOptions();
    return;
  }
  const list = byId("catalog"), needle = byId("model-id").value.trim().toLowerCase();
  list.replaceChildren();
  for (const id of catalog.filter(id => id.toLowerCase().includes(needle))) {
    const button = element("button", null, id);
    button.type = "button";
    button.setAttribute("role", "option");
    button.setAttribute("aria-selected", String(id === model));
    button.onclick = () => { byId("model-id").value = id; filterModels(); byId("model-id").focus(); };
    list.append(button);
  }
}
function syncModelDialogMode() {
  const dialog = byId("model-dialog");
  const isPreset = Boolean(modelPresets);
  dialog?.classList?.toggle("preset-mode", isPreset);
  const titleEl = byId("model-title");
  if (titleEl) titleEl.textContent = isPreset ? "Model" : "Choose model";
  const input = byId("model-id");
  if (input) {
    input.hidden = isPreset;
    input.required = !isPreset;
  }
  const label = dialog?.querySelector?.('label[for="model-id"]');
  if (label) label.hidden = isPreset;
  const discoverBtn = byId("discover");
  if (discoverBtn) discoverBtn.hidden = isPreset;
  const submitBtn = dialog?.querySelector?.('#model-form button[type="submit"]');
  if (submitBtn) submitBtn.hidden = isPreset;
}
function chooseModel() {
  syncModelDialogMode();
  status(byId("catalog-status"), "");
  if (modelPresets) {
    const selectedButton = renderPresetOptions();
    byId("model-dialog").showModal();
    syncControls();
    (selectedButton || byId("catalog").firstElementChild)?.focus?.();
    return;
  }
  byId("model-id").value = model;
  filterModels();
  byId("model-dialog").showModal();
  syncControls();
  byId("model-id").select();
}
byId("choose-model").onclick = chooseModel;
byId("model-id").oninput = filterModels;
byId("discover").onclick = async () => {
  if (modelPresets) return;
  byId("discover").disabled = true;
  if (byId("model-id").value === model) byId("model-id").value = "";
  status(byId("catalog-status"), "Loading models…");
  try {
    catalog = await fetchModels();
    filterModels();
    status(byId("catalog-status"), catalog.length ? "" : "Enter a model ID directly.");
  } catch (error) { status(byId("catalog-status"), error.message); }
  finally { byId("discover").disabled = false; }
};
byId("model-form").onsubmit = event => {
  event.preventDefault();
  if (modelPresets) return;
  const id = byId("model-id").value.trim();
  if (!id) return;
  selectModelId(id);
};

function findSafeStreamingSplit(live) {
  const text = live.text;
  let pos = live.scanPos;
  while (true) {
    const nl = text.indexOf("\n", pos);
    if (nl < 0) break;
    const line = text.slice(pos, nl);
    const trimmed = line.trim();
    const fenceMatch = !live.fenceChar ? line.match(/^ {0,3}(`{3,}|~{3,})(.*)$/) : null;
    if (fenceMatch && (fenceMatch[1][0] === "~" || !fenceMatch[2].includes("`"))) {
      live.fenceChar = fenceMatch[1][0];
      live.fenceLen = fenceMatch[1].length;
      live.lastBlankEnd = -1;
    } else if (live.fenceChar) {
      const closeRe = live.fenceChar === "`" ? /^ {0,3}(`{3,})\s*$/ : /^ {0,3}(~{3,})\s*$/;
      const closeMatch = line.match(closeRe);
      if (closeMatch && closeMatch[1].length >= live.fenceLen) {
        live.fenceChar = "";
        live.fenceLen = 0;
      }
      live.lastBlankEnd = -1;
    } else if (!trimmed) {
      live.lastBlankEnd = nl + 1;
    } else {
      if (live.lastBlankEnd > live.safeSplit && !/^(?:[ \t>\[=-]|[*+-]\s|\d+[.)]\s)/.test(line)) {
        live.safeSplit = live.lastBlankEnd;
      }
      live.lastBlankEnd = -1;
    }
    pos = nl + 1;
  }
  live.scanPos = pos;
  return live.safeSplit;
}

const initialReadingPane = byId("reading");
if (initialReadingPane?.addEventListener) {
  initialReadingPane.addEventListener("scroll", () => {
    isFollowingStream = initialReadingPane.scrollHeight - initialReadingPane.clientHeight - initialReadingPane.scrollTop < 48;
  }, {passive: true});
}

async function generate(retry) {
  if (generating || uploading || offline) return;
  if (!model) { chooseModel(); return; }
  if (!retry && beforeSendHooks.size) {
    for (const hook of Array.from(beforeSendHooks)) {
      try { await hook(); }
      catch (error) { showError(error); return; }
    }
  }
  const draft = byId("draft"), text = draft.value;
  if (!retry && !text.trim() && !attachments.length) return;
  const tokens = attachments.map(file => file.token);
  let live;
  let promptCommitted = false;
  let draftCleared = false;
  const activities = new Map();
  const liveNodes = new Set();
  function beginGenerating() {
    uploading = false;
    showUpload(null);
    if (!generating) {
      generating = true;
      byId("stop").disabled = false;
      syncControls();
    }
  }
  function clearDraft() {
    if (retry || draftCleared) return;
    draftCleared = true;
    if (draft.value === text) draft.value = "";
    attachments = [];
    releaseFiles(tokens);
    drawDraftFiles();
  }
  function nowMs() {
    return typeof performance !== "undefined" && typeof performance.now === "function" ? performance.now() : Date.now();
  }
  function clearLiveTail() {
    for (const node of live.tailNodes) node.remove();
    live.tailNodes = [];
  }
  function drawLive() {
    if (!live) return;
    live.timer = null;
    live.raf = null;
    const t0 = nowMs();
    const safeSplit = findSafeStreamingSplit(live);
    if (safeSplit > live.committedLen && (live.text.length - safeSplit) <= 65536) {
      clearLiveTail();
      const committedFrag = renderMarkdownFragment(live.text.slice(live.committedLen, safeSplit));
      live.prose.append(committedFrag);
      live.committedLen = safeSplit;
    }
    const tailText = live.text.slice(live.committedLen);
    clearLiveTail();
    if (tailText.length > 65536) {
      const fallback = element("p", null, tailText);
      live.tailNodes = [fallback];
      live.prose.append(fallback);
    } else if (tailText) {
      const tailFrag = renderMarkdownFragment(tailText);
      live.tailNodes = Array.from(tailFrag.childNodes || []);
      live.prose.append(tailFrag);
    }
    const elapsed = nowMs() - t0;
    live.lastRenderAt = nowMs();
    live.cooldownMs = Math.max(16, Math.min(200, elapsed * 3));
    if (isFollowingStream) toBottom();
  }
  function scheduleDrawLive() {
    if (!live || live.timer !== null || live.raf !== null) return;
    const wait = Math.max(0, live.cooldownMs - (nowMs() - live.lastRenderAt));
    const enqueueRaf = () => {
      if (!live) return;
      if (typeof requestAnimationFrame === "function") {
        let pending = true;
        const id = requestAnimationFrame(() => {
          pending = false;
          if (live) { live.raf = null; drawLive(); }
        });
        if (pending && live) live.raf = id;
      } else {
        drawLive();
      }
    };
    if (wait > 0) {
      let timerPending = true;
      const tid = setTimeout(() => {
        timerPending = false;
        if (!live) return;
        live.timer = null;
        enqueueRaf();
      }, wait);
      if (timerPending && live) live.timer = tid;
    } else {
      enqueueRaf();
    }
  }
  let reasoningBox = null;
  function collapseReasoning() {
    if (!reasoningBox) return;
    reasoningBox.details.open = false;
    reasoningBox.summary.textContent = "Thought process";
  }
  function endText() {
    collapseReasoning();
    reasoningBox = null;
    if (!live) return;
    const hadPending = live.timer !== null || live.raf !== null;
    if (live.timer !== null) {
      clearTimeout(live.timer);
      live.timer = null;
    }
    if (live.raf !== null && typeof cancelAnimationFrame === "function") {
      cancelAnimationFrame(live.raf);
      live.raf = null;
    }
    if (hadPending) drawLive();
    live.prose.classList.remove("streaming");
    live = null;
  }
  const runGen = openThreadGen;
  activeRunGen = runGen;
  const isActiveRun = () => runGen === openThreadGen;
  generating = true;
  byId("stop").disabled = false;
  syncControls();
  notice("");
  try {
    ensureOnline();
    let currentTurn = retry ? (state.messages.at(-1)?.turn ?? null) : null;
    const run = window.cordisBrowser.runTurn(retry, retry ? {} : {text, tokens}, event => {
      if (!isActiveRun()) return;
      if (event.type === "thread") {
        applyState({...state, thread: event.thread, messages: [], pending: false});
      } else if (event.type === "upload") {
        if (!uploading) byId("stop").disabled = false;
        uploading = true;
        showUpload(event);
        syncControls();
      } else if (event.type === "prompt") {
        if (event.turn != null) currentTurn = event.turn;
        if (promptCommitted) return;
        promptCommitted = true;
        uploading = false;
        showUpload(null);
        generating = true;
        byId("stop").disabled = false;
        const rows = Array.isArray(event.messages)
          ? event.messages
          : (retry ? state.messages : (event.message ? [...state.messages, {...event.message, turn: event.turn}] : state.messages));
        const preserved = Array.from(liveNodes).filter(node => node.isConnected);
        applyState({...state, thread: event.thread || state.thread, messages: rows, pending: true});
        if (preserved.length) byId("transcript").append(...preserved);
        clearDraft();
        if (!live && !activities.size) notice("Waiting for a reply…", "waiting");
        toBottom();
      } else if (event.type === "reasoning-delta" && event.text) {
        beginGenerating();
        if (!showToolCallsEnabled()) {
          notice("Thinking…", "waiting");
        } else {
          const following = isFollowingStream;
          if (!reasoningBox) {
            const details = document.createElement("details");
            details.className = "thinking-summary";
            details.dataset.debugVisible = "true";
            details.open = true;
            const summary = document.createElement("summary");
            summary.textContent = "Thinking…";
            const body = document.createElement("div");
            body.className = "thinking-body";
            details.append(summary, body);
            byId("transcript").append(details);
            liveNodes.add(details);
            reasoningBox = {details, summary, body};
            notice("Thinking…", "waiting");
          }
          reasoningBox.body.textContent += event.text;
          if (following) toBottom();
        }
      } else if (event.type === "tool-preparing") {
        beginGenerating();
        collapseReasoning();
        notice(showToolCallsEnabled() ? "Preparing tool call…" : "Working…", "waiting");
      } else if (event.type === "tool") {
        beginGenerating();
        endText();
        const following = isFollowingStream;
        // Tools can still edit these files before the completed transcript arrives.
        const prevRow = activities.get(event.id);
        const row = toolActivity(event.name, event.status, prevRow && typeof prevRow === "object" ? prevRow : null, undefined, event.detail);
        if (row) {
          const turn = currentTurn ?? state.messages.at(-1)?.turn;
          if (turn != null) row.dataset.turn = turn;
          const batch = row.closest(".tool-batch");
          if (batch) liveNodes.add(batch);
        }
        if (event.status === "running") activities.set(event.id, row || true);
        else activities.delete(event.id);
        if (showToolCallsEnabled()) {
          notice(event.status === "running" ? "Running " + event.name.replace(/[_-]/g, " ") + "…" :
                "Continuing with tool results…", "waiting");
        } else {
          notice("Working…", "waiting");
        }
        if (following) toBottom();
      } else if (event.type === "delta" && event.text) {
        beginGenerating();
        collapseReasoning();
        if (!live) {
          live = {
            prose: message({role: "assistant"}, false),
            text: event.text,
            committedLen: 0,
            scanPos: 0,
            fenceChar: "",
            fenceLen: 0,
            lastBlankEnd: -1,
            safeSplit: 0,
            tailNodes: [],
            timer: null,
            raf: null,
            lastRenderAt: 0,
            cooldownMs: 16
          };
          const block = live.prose.closest("article");
          if (block) liveNodes.add(block);
          notice("Streaming reply…");
          live.prose.classList.add("streaming");
          drawLive();
        } else {
          live.text += event.text;
          scheduleDrawLive();
        }
      }
    });
    let next;
    try {
      next = await run;
    } catch (error) {
      if (error.pending && isActiveRun()) {
        if (!["thread-advanced", "thread-busy", "prompt-pending"].includes(error.reason)) clearDraft();
        applyState(await fetchState());
      }
      throw error;
    }
    clearDraft();
    if (isActiveRun()) {
      notice("");
      const pane = byId("reading");
      const position = pane.scrollTop;
      const following = isFollowingStream;
      applyState(next);
      pane.scrollTop = following ? pane.scrollHeight : position;
      if (!workspaceExt?.isActive?.()) draft.focus();
    } else if (next?.thread) {
      remember(next.thread);
      listThreads();
    }
  } catch (error) {
    showError(error);
  } finally {
    generating = false;
    uploading = false;
    activeRunGen = null;
    showUpload(null);
    endText();
    actionsDirty = true;
    syncControls();
  }
}
byId("stop").onclick = async () => {
  byId("stop").disabled = true;
  try {
    ensureOnline();
    await window.cordisBrowser.cancelActive();
  } catch (error) {
    byId("stop").disabled = false;
    showError(error);
  }
};
byId("composer").onsubmit = event => { event.preventDefault(); generate(false); };
byId("retry").onclick = () => generate(true);
byId("draft").oninput = () => {
  syncSendButton();
  scheduleAutosizeDraft();
};
byId("draft").onkeydown = event => {
  if (event.key === "Enter" && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    if (!byId("send").disabled) generate(false);
  }
};
async function applyPresentationNow(presentation) {
  const {name, css, css_url: cssUrl, labels, home, model_presets: rawModelPresets} = presentation || {};
  const existingPre = byId("presentation-style");
  const previous = Array.from(document.head.querySelectorAll('link[data-presentation="true"]'));
  let replacePre = null;
  let loadedSheet = null;
  const loadLink = (href, {id} = {}) => new Promise((resolve, reject) => {
    const sheet = element("link");
    sheet.rel = "stylesheet";
    if (id) sheet.id = id;
    sheet.dataset.presentation = "true";
    sheet.href = href;
    sheet.onload = () => resolve(sheet);
    sheet.onerror = () => {
      sheet.remove();
      reject(new Error("Could not load the desktop presentation."));
    };
    document.head.append(sheet);
  });
  if (css) {
    // Strict CSP allows style-src 'self' data: (never blob:).
    const href = "data:text/css;charset=utf-8," + encodeURIComponent(css);
    await loadLink(href);
  } else if (cssUrl) {
    const base = window.location?.href || "http://127.0.0.1";
    let resolvedNew = cssUrl;
    let resolvedOld = existingPre?.href || existingPre?.getAttribute?.("href") || "";
    try { resolvedNew = new URL(cssUrl, base).href; } catch (_) {}
    try { if (resolvedOld) resolvedOld = new URL(resolvedOld, base).href; } catch (_) {}
    if (!existingPre || resolvedOld !== resolvedNew) {
      replacePre = existingPre;
      loadedSheet = await loadLink(cssUrl, {id: existingPre ? undefined : "presentation-style"});
    }
  }
  if (replacePre && loadedSheet) {
    replacePre.remove();
    loadedSheet.id = "presentation-style";
    delete loadedSheet.dataset.presentation;
  }
  for (const old of previous) old.remove();
  displayName = name || defaultLabels.name;
  document.title = displayName;
  byId("wordmark").textContent = displayName;
  byId("new-thread-label").textContent = labels?.["new-thread"] || defaultLabels.newThread;
  const newThreadBtn = byId("new-thread");
  if (newThreadBtn?.dataset) newThreadBtn.dataset.tip = byId("new-thread-label").textContent;
  byId("thread-list-label").textContent = labels?.["thread-list"] || defaultLabels.threadList;
  createThreadLabel = labels?.["create-thread"] || labels?.create_thread
    || (labels?.["new-thread"] && /^new\s+/i.test(labels["new-thread"])
      ? "Create " + labels["new-thread"].replace(/^new\s+/i, "")
      : defaultLabels.createThread);
  homeView = home;
  replyPrompt = labels?.prompt || defaultLabels.prompt;
  modelPresets = normalizeModelPresets(rawModelPresets);
  syncModelDialogMode();
  renderModelButton();
  if (model) ensurePresetModelSynced();
  syncHome();
  window.cordisNative?.setPresentation?.(name ? {name} : {});
}

function applyPresentation(presentation) {
  const run = () => applyPresentationNow(presentation);
  presentationChain = presentationChain.then(run, run);
  return presentationChain;
}

const CU_APPROVAL_BANNER_CSS = `
:host {
  all: initial !important;
  position: fixed !important;
  left: 16px !important;
  right: 16px !important;
  bottom: 16px !important;
  z-index: 2147483647 !important;
  display: flex !important;
  justify-content: center !important;
  visibility: visible !important;
  opacity: 1 !important;
  pointer-events: none !important;
  transform: none !important;
  clip-path: none !important;
  width: auto !important;
  height: auto !important;
  max-width: none !important;
  max-height: none !important;
  overflow: visible !important;
  font-family: "Inter", system-ui, -apple-system, "Segoe UI", Helvetica, Arial, sans-serif !important;
  -webkit-font-smoothing: antialiased !important;
}
:host([hidden]) {
  display: none !important;
}
.banner {
  pointer-events: auto !important;
  display: flex !important;
  align-items: center !important;
  gap: 12px !important;
  flex-wrap: wrap !important;
  max-width: 840px !important;
  width: min(840px, calc(100vw - 32px)) !important;
  padding: 12px 16px !important;
  border-radius: 14px !important;
  background: #141413 !important;
  color: #f1f1ee !important;
  border: 1px solid rgba(255, 255, 255, 0.12) !important;
  box-shadow: 0 24px 60px rgba(0, 0, 0, 0.52), 0 4px 12px rgba(0, 0, 0, 0.28) !important;
  font-size: 13.5px !important;
  line-height: 1.45 !important;
  box-sizing: border-box !important;
}
.badge {
  display: inline-flex !important;
  align-items: center !important;
  gap: 6px !important;
  padding: 3px 8px !important;
  border-radius: 6px !important;
  background: #2d2412 !important;
  color: #e2b458 !important;
  font-weight: 600 !important;
  font-size: 11px !important;
  letter-spacing: 0.04em !important;
  text-transform: uppercase !important;
  font-variant-numeric: tabular-nums !important;
  flex-shrink: 0 !important;
}
.badge::before {
  content: "" !important;
  width: 6px !important;
  height: 6px !important;
  border-radius: 50% !important;
  background: #e2b458 !important;
  flex-shrink: 0 !important;
}
.info {
  flex: 1 1 220px !important;
  min-width: 0 !important;
  display: flex !important;
  flex-direction: column !important;
  gap: 2px !important;
}
.desc {
  color: #f1f1ee !important;
  font-weight: 500 !important;
  word-break: break-word !important;
}
.meta {
  color: #9c9c96 !important;
  font-size: 12px !important;
  font-variant-numeric: tabular-nums !important;
  word-break: break-word !important;
}
.actions {
  display: flex !important;
  align-items: center !important;
  flex-wrap: wrap !important;
  gap: 8px !important;
  flex-shrink: 0 !important;
}
button {
  all: unset !important;
  box-sizing: border-box !important;
  cursor: pointer !important;
  height: 32px !important;
  padding: 0 12px !important;
  border-radius: 8px !important;
  font-size: 12.5px !important;
  font-weight: 500 !important;
  line-height: 1.2 !important;
  user-select: none !important;
  display: inline-flex !important;
  align-items: center !important;
  justify-content: center !important;
  transition: background 0.15s cubic-bezier(0.2, 0, 0, 1), opacity 0.15s cubic-bezier(0.2, 0, 0, 1) !important;
}
button:disabled {
  opacity: 0.5 !important;
  cursor: wait !important;
}
button[hidden] {
  display: none !important;
}
button:focus-visible {
  outline: 2px solid #8aa6f0 !important;
  outline-offset: 2px !important;
}
.approve-once {
  background: #2f7d4f !important;
  color: #ffffff !important;
}
.approve-once:hover:not(:disabled) {
  background: #38925d !important;
}
.allow-app {
  background: #4563e0 !important;
  color: #ffffff !important;
}
.allow-app:hover:not(:disabled) {
  background: #3a55c9 !important;
}
.deny {
  background: #262624 !important;
  color: #f1f1ee !important;
}
.deny:hover:not(:disabled) {
  background: #333330 !important;
}
.kill {
  background: #b3352c !important;
  color: #ffffff !important;
}
.kill:hover:not(:disabled) {
  background: #c84137 !important;
}
`;

function formatCuTarget(target) {
  if (!target) return "";
  if (typeof target === "string") return target.trim();
  if (typeof target !== "object") return "";
  const app = target["app-name"] ?? target.app_name ?? target.appName ?? target["app-id"] ?? target.app_id ?? "";
  const title = target.title ?? target["window-title"] ?? target.window_title ?? "";
  if (app && title && title !== app) return `${app} · ${title}`;
  return app || title || "";
}

function formatCuRemaining(expiresAt) {
  if (expiresAt == null) return null;
  const ms = typeof expiresAt === "number" ? expiresAt : Date.parse(expiresAt);
  if (!Number.isFinite(ms)) return null;
  return Math.max(0, Math.ceil((ms - Date.now()) / 1000));
}

function canAllowCuApp(approval) {
  if (!approval || typeof approval !== "object") return false;
  if (approval["can-allow-app"] === false || approval.can_allow_app === false) return false;
  return true;
}

function ensureCuApprovalBanner() {
  if (cuApprovalBanner) return cuApprovalBanner;
  const host = document.createElement("cordis-cu-approval-banner");
  host.id = "cu-approval-banner-host";
  host.setAttribute("role", "region");
  host.setAttribute("aria-label", "Computer use approval request");
  if (typeof host.showPopover === "function") host.setAttribute("popover", "manual");
  host.hidden = true;
  const shadow = host.attachShadow({mode: "open"});
  const sheet = document.createElement("link");
  sheet.rel = "stylesheet";
  sheet.href = "data:text/css;charset=utf-8," + encodeURIComponent(CU_APPROVAL_BANNER_CSS);
  const banner = document.createElement("div");
  banner.className = "banner";
  const badge = document.createElement("span");
  badge.className = "badge";
  badge.textContent = "Computer Use";
  const info = document.createElement("div");
  info.className = "info";
  const desc = document.createElement("span");
  desc.className = "desc";
  desc.setAttribute("aria-live", "polite");
  const meta = document.createElement("span");
  meta.className = "meta";
  info.append(desc, meta);
  const actions = document.createElement("div");
  actions.className = "actions";
  const approveOnceBtn = document.createElement("button");
  approveOnceBtn.type = "button";
  approveOnceBtn.className = "approve-once";
  approveOnceBtn.textContent = "Approve Once";
  const allowAppBtn = document.createElement("button");
  allowAppBtn.type = "button";
  allowAppBtn.className = "allow-app";
  allowAppBtn.textContent = "Allow App (Session)";
  const denyBtn = document.createElement("button");
  denyBtn.type = "button";
  denyBtn.className = "deny";
  denyBtn.textContent = "Deny";
  const killBtn = document.createElement("button");
  killBtn.type = "button";
  killBtn.className = "kill";
  killBtn.textContent = "Kill Switch";
  actions.append(approveOnceBtn, allowAppBtn, denyBtn, killBtn);
  banner.append(badge, info, actions);
  shadow.append(sheet, banner);
  document.documentElement.append(host);

  const buttons = [approveOnceBtn, allowAppBtn, denyBtn, killBtn];
  const setDisabled = disabled => {
    buttons.forEach(btn => {
      btn.disabled = disabled || Boolean(btn.hidden);
    });
  };

  async function decideCurrent(decision) {
    const current = cuPendingApprovals[0];
    const approvalId = current?.id;
    if (!approvalId) return;
    if (decision === "approve_app_session" && !canAllowCuApp(current)) return;
    setDisabled(true);
    try {
      await apiJson("POST", `/v1/computer-use/approvals/${encodeURIComponent(String(approvalId))}/decide`, {decision});
      cuStatusEventVersion++;
      resolveCuApproval(approvalId);
    } catch (error) {
      showError(error);
      setDisabled(false);
    }
  }

  approveOnceBtn.onclick = () => decideCurrent("approve_once");
  allowAppBtn.onclick = () => decideCurrent("approve_app_session");
  denyBtn.onclick = () => decideCurrent("deny");
  killBtn.onclick = async () => {
    setDisabled(true);
    try {
      await apiJson("POST", "/v1/computer-use/kill", {reason: "approval-banner"});
      cuStatusEventVersion++;
      clearCuApprovals();
      applyCuStatus({killed: true, active: false});
      notice("Computer use kill switch engaged.", "error");
    } catch (error) {
      showError(error);
      setDisabled(false);
    }
  };

  cuApprovalBanner = {
    host, shadow, badge, desc, meta,
    approveOnceBtn, allowAppBtn, denyBtn, killBtn, setDisabled
  };
  return cuApprovalBanner;
}

function updateCuApprovalMeta() {
  const current = cuPendingApprovals[0];
  if (!cuApprovalBanner || !current) return;
  const parts = [];
  const targetLabel = formatCuTarget(current.target);
  if (targetLabel) parts.push(targetLabel);
  const action = current.action || current["tool-name"] || current.tool_name;
  if (action && !String(current.summary || "").toLowerCase().includes(String(action).toLowerCase())) {
    parts.push(String(action));
  }
  const remaining = formatCuRemaining(current["expires-at"] ?? current.expires_at);
  if (remaining !== null) {
    parts.push(remaining === 0 ? "Expired" : `Expires in ${remaining}s`);
    if (remaining === 0 && cuApprovalCountdownTimer !== null) {
      clearInterval(cuApprovalCountdownTimer);
      cuApprovalCountdownTimer = null;
    }
  }
  cuApprovalBanner.meta.textContent = parts.join(" · ");
  cuApprovalBanner.meta.hidden = !parts.length;
}

function renderCuApprovalBanner() {
  const current = cuPendingApprovals[0];
  document.body?.classList?.toggle("has-cu-banner", Boolean(current));
  if (!current) {
    if (cuApprovalCountdownTimer !== null) {
      clearInterval(cuApprovalCountdownTimer);
      cuApprovalCountdownTimer = null;
    }
    if (cuApprovalBanner) {
      cuApprovalBanner.host.hidePopover?.();
      cuApprovalBanner.host.hidden = true;
    }
    return;
  }
  const ui = ensureCuApprovalBanner();
  ui.badge.textContent = cuPendingApprovals.length > 1
    ? `Computer Use · 1/${cuPendingApprovals.length}`
    : "Computer Use";
  ui.desc.textContent = current.summary
    || `Approve ${current.action || current["tool-name"] || current.tool_name || "desktop action"}`;
  const allowApp = canAllowCuApp(current);
  ui.allowAppBtn.hidden = !allowApp;
  const appLabel = formatCuTarget(current.target);
  ui.allowAppBtn.title = appLabel
    ? `Allow actions targeting ${appLabel} for this session`
    : "Allow actions for this app for this session";
  updateCuApprovalMeta();
  if (cuApprovalCountdownTimer !== null) {
    clearInterval(cuApprovalCountdownTimer);
    cuApprovalCountdownTimer = null;
  }
  if ((current["expires-at"] ?? current.expires_at) != null) {
    cuApprovalCountdownTimer = setInterval(updateCuApprovalMeta, 1000);
  }
  ui.setDisabled(false);
  ui.host.hidden = false;
  if (ui.host.showPopover && !ui.host.matches(":popover-open")) ui.host.showPopover();
}

function enqueueCuApproval(approval) {
  if (!approval || approval.id == null) return;
  const idx = cuPendingApprovals.findIndex(item => item.id === approval.id);
  if (idx >= 0) cuPendingApprovals[idx] = approval;
  else cuPendingApprovals.push(approval);
  renderCuApprovalBanner();
}

function resolveCuApproval(id) {
  if (id == null) return;
  const prevLen = cuPendingApprovals.length;
  cuPendingApprovals = cuPendingApprovals.filter(item => item.id !== id);
  if (cuPendingApprovals.length !== prevLen) renderCuApprovalBanner();
}

function clearCuApprovals() {
  cuPendingApprovals = [];
  renderCuApprovalBanner();
}

function ensureCuStatusPill() {
  if (cuStatusPill) return cuStatusPill;
  const chooseModelBtn = byId("choose-model");
  if (!chooseModelBtn) return null;
  const pill = element("div", "cu-pill");
  pill.id = "cu-status-pill";
  pill.setAttribute("role", "status");
  pill.setAttribute("aria-live", "polite");
  pill.hidden = true;
  const dot = element("span", "cu-dot");
  dot.setAttribute("aria-hidden", "true");
  const label = element("span", "cu-label");
  const permBtn = element("button", "cu-btn cu-perm-btn", "Permissions");
  permBtn.type = "button";
  permBtn.hidden = true;
  const killBtn = element("button", "cu-btn cu-kill-btn", "Kill");
  killBtn.type = "button";
  pill.append(dot, label, permBtn, killBtn);
  chooseModelBtn.before(pill);

  const ui = {pill, dot, label, permBtn, killBtn, busy: false};

  permBtn.onclick = async () => {
    if (offline || ui.busy) return;
    ui.busy = true;
    permBtn.disabled = killBtn.disabled = true;
    try {
      ensureOnline();
      const res = await window.cordisBrowser.cuPromptPermissions();
      if (res?.status) applyCuStatus(res.status);
      else await refreshCuStatus(true);
      notice("Requested macOS computer-use permissions. Grant access in System Settings if prompted.");
    } catch (error) {
      showError(error);
    } finally {
      ui.busy = false;
      permBtn.disabled = killBtn.disabled = Boolean(offline);
    }
  };

  killBtn.onclick = async () => {
    if (offline || ui.busy) return;
    const isKilled = Boolean(cuStatus?.killed ?? cuStatus?.["killed?"]);
    ui.busy = true;
    permBtn.disabled = killBtn.disabled = true;
    try {
      if (isKilled) {
        const res = await apiJson("POST", "/v1/computer-use/reset-kill", {});
        cuStatusEventVersion++;
        applyCuStatus({...(res || {}), killed: false});
        notice("Computer use kill switch reset.");
      } else {
        const res = await apiJson("POST", "/v1/computer-use/kill", {reason: "ui-pill"});
        cuStatusEventVersion++;
        clearCuApprovals();
        applyCuStatus({...(res || {}), killed: true, active: false});
        notice("Computer use kill switch engaged.", "error");
      }
    } catch (error) {
      showError(error);
    } finally {
      ui.busy = false;
      permBtn.disabled = killBtn.disabled = Boolean(offline);
    }
  };

  cuStatusPill = ui;
  return ui;
}

function shortCuMode(mode) {
  const m = String(mode || "ask-mutating").replace(/^:/, "").replaceAll("_", "-");
  if (m === "ask-mutating") return "ask";
  if (m === "ask-sensitive") return "sensitive";
  if (m === "allow-session") return "session";
  return m;
}

function applyCuStatus(next) {
  if (!next || typeof next !== "object") return;
  const hasPending = Object.prototype.hasOwnProperty.call(next, "pending-approvals")
    || Object.prototype.hasOwnProperty.call(next, "pending_approvals");
  const incomingPending = hasPending
    ? (next["pending-approvals"] ?? next.pending_approvals)
    : undefined;
  const {["pending-approvals"]: _pa1, pending_approvals: _pa2, ...statusFields} = next;
  const merged = {...(cuStatus || {}), ...statusFields};
  cuStatus = merged;
  const enabled = Boolean(merged.enabled ?? merged["enabled?"]);
  const killed = Boolean(merged.killed ?? merged["killed?"]);
  const active = Boolean(merged.active ?? merged["active?"]);
  const mode = merged["approval-mode"] ?? merged.approval_mode ?? "ask-mutating";
  if (hasPending && Array.isArray(incomingPending)) {
    cuPendingApprovals = incomingPending.filter(item => item && item.id != null);
    renderCuApprovalBanner();
  }
  if (!enabled && !killed) {
    if (cuStatusPill) cuStatusPill.pill.hidden = true;
    return;
  }
  const ui = ensureCuStatusPill();
  if (!ui) return;
  const stateName = killed ? "killed" : (active ? "active" : "enabled");
  ui.pill.dataset.state = stateName;
  if (killed) {
    ui.label.textContent = "CU Killed";
    ui.pill.title = merged["kill-reason"] || merged.kill_reason
      ? `Computer use killed (${merged["kill-reason"] || merged.kill_reason})`
      : "Computer use kill switch engaged";
    ui.killBtn.textContent = "Reset";
    ui.killBtn.setAttribute("aria-label", "Reset computer use kill switch");
    ui.killBtn.title = "Reset computer use kill switch";
  } else {
    ui.label.textContent = active ? "CU Active" : `CU · ${shortCuMode(mode)}`;
    ui.pill.title = `Computer use ${active ? "active" : "enabled"} (mode: ${String(mode).replace(/^:/, "")})`;
    ui.killBtn.textContent = "Kill";
    ui.killBtn.setAttribute("aria-label", "Engage computer use kill switch");
    ui.killBtn.title = "Engage computer use kill switch";
  }
  const perms = merged.permissions;
  const os = String(merged.os || "").toLowerCase();
  const isMac = !os || os.includes("mac") || os.includes("darwin");
  const missingPerms = [];
  if (perms && typeof perms === "object" && isMac) {
    if (perms.accessibility === false) missingPerms.push("Accessibility");
    if (perms.screen_recording === false || perms["screen-recording"] === false) {
      missingPerms.push("Screen Recording");
    }
  }
  if (enabled && !killed && missingPerms.length > 0) {
    ui.permBtn.hidden = false;
    const permText = `Missing macOS permissions: ${missingPerms.join(", ")}. Click to prompt.`;
    ui.permBtn.title = permText;
    ui.permBtn.setAttribute("aria-label", permText);
  } else {
    ui.permBtn.hidden = true;
  }
  if (!ui.busy) {
    ui.killBtn.disabled = ui.permBtn.disabled = Boolean(offline);
  }
  ui.pill.hidden = false;
}

async function refreshCuStatus(silent = true) {
  if (cuAvailable === false) return;
  const version = cuStatusEventVersion;
  try {
    const res = await apiJson("GET", "/v1/computer-use/status");
    cuAvailable = true;
    if (version === cuStatusEventVersion && res && typeof res === "object") {
      applyCuStatus(res);
    }
  } catch (error) {
    if (error?.status === 404) cuAvailable = false;
    if (!silent) showError(error);
  }
}

async function loadPresentation() {
  await fetchPresentation();
  await applyPresentation(latestPresentation);
}

async function refreshAfterReload() {
  if (latestPresentation) await applyPresentation(latestPresentation);
  else await loadPresentation();
  const nextState = await fetchState();
  applyState(nextState, stale);
  setModel(await fetchModel());
}

function handleServerEvent(eventType, payload = {}) {
  if (eventType === "stream.status") {
    if (payload.connected) {
      if (byId("notice")?.dataset?.streamReconnect === "true") notice("");
    } else if (!offline) {
      notice("Connection lost. Reconnecting…", "waiting");
      if (byId("notice")?.dataset) byId("notice").dataset.streamReconnect = "true";
    }
    return;
  }
  if (eventType === "stream.resync") {
    if (payload.presentation) {
      presentationVersion++;
      latestPresentation = payload.presentation;
      applyPresentation(payload.presentation).catch(showError);
    }
    if (payload.state && !busy && !generating && !uploading) {
      const wsActive = Boolean(workspaceExt?.isActive?.());
      const incomingId = payload.state.thread?.id ?? null;
      const currentId = state.thread?.id ?? null;
      if (wsActive) {
        if (incomingId === currentId) {
          applyState(payload.state, stale);
        }
      } else if (incomingId === currentId) {
        const pane = byId("reading");
        const pos = pane ? pane.scrollTop : 0;
        const following = isFollowingStream;
        applyState(payload.state, stale);
        if (pane) pane.scrollTop = following ? pane.scrollHeight : pos;
      } else if (currentId == null && incomingId != null) {
        selectThread(payload.state);
      } else if (payload.threadDeleted) {
        if (incomingId != null) selectThread(payload.state);
        else openHome();
      }
    }
    if (cuAvailable !== false) refreshCuStatus(true);
    return;
  }
  if (eventType === "computer_use.approval.requested") {
    cuAvailable = true;
    cuStatusEventVersion++;
    const approval = payload.approval || payload;
    if (approval && approval.id != null) enqueueCuApproval(approval);
    return;
  }
  if (eventType === "computer_use.approval.resolved") {
    cuStatusEventVersion++;
    resolveCuApproval(payload.id ?? payload["approval-id"] ?? payload.approval_id);
    return;
  }
  if (eventType === "computer_use.killed") {
    cuAvailable = true;
    cuStatusEventVersion++;
    clearCuApprovals();
    applyCuStatus({
      killed: payload.killed ?? true,
      active: false,
      "kill-reason": payload.reason
    });
    notice(payload.reason
      ? `Computer use kill switch engaged (${payload.reason}).`
      : "Computer use kill switch engaged.", "error");
    return;
  }
  if (eventType === "computer_use.status") {
    cuAvailable = true;
    cuStatusEventVersion++;
    applyCuStatus(payload);
    return;
  }
  if (eventType === "artifact.created") {
    try {
      const detail = payload && typeof payload === "object" ? payload : {};
      const ev = typeof CustomEvent === "function"
        ? new CustomEvent("cordis:artifact-created", {detail})
        : {type: "cordis:artifact-created", detail};
      window.dispatchEvent?.(ev);
    } catch (_) {}
    return;
  }
  if (eventType === "plugin.reloaded") {
    if (reloadingPlugins) return;
    presentationVersion++;
    latestPresentation = payload.presentation ?? null;
    lastReloaded = payload.id;
    if (refreshQueued) return;
    refreshQueued = true;
    whenIdle(() => perform(async () => {
      refreshQueued = false;
      const id = lastReloaded;
      await refreshAfterReload();
      notice(`Reloaded ${id}`);
    }));
  } else if (eventType === "plugin.reload-failed") {
    if (reloadingPlugins) return;
    whenIdle(() => notice(`Reload failed for ${payload.id} (previous version kept): ${payload.message}`, "error"));
  } else if (eventType === "plugin.refresh-failed") {
    if (reloadingPlugins) return;
    whenIdle(() => notice(`Reloaded ${payload.id}, but could not display its presentation: ${payload.message}`, "error"));
  }
}

window.cordisBrowser?.onEvent?.(handleServerEvent);

async function compatHostRequest(command, onEvent) {
  ensureOnline();
  switch (command?.op) {
    case "pick-files": return window.cordisBrowser.pickFiles();
    case "close-source": return window.cordisBrowser.closeSource();
    case "open-source":
    case "cases/open-file": return window.cordisBrowser.openSource(command);
    case "threads/search": return window.cordisBrowser.searchThreads(command, onEvent);
    case "open": return openThreadState(command.id, command["search-anchor"]);
    case "threads": return fetchThreads();
    case "cases/import-files": {
      const uploadedUuids = await window.cordisBrowser.uploadFiles(command, onEvent);
      return apiJson("POST", `/v1/cases/${encodeURIComponent(command["case-id"])}/import`, {attachments: uploadedUuids});
    }
    default: throw new Error(`Unsupported command: ${command?.op}`);
  }
}

window.cordisHost = Object.freeze({
  slots: Object.freeze({
    sidebarHeader: byId("sidebar-header-slot"),
    sidebarNav: byId("sidebar-nav-slot"),
    sidebarFooter: byId("sidebar-footer-slot"),
    headerContext: byId("header-context-slot"),
    headerActions: byId("header-actions-slot"),
    workspaceView: byId("workspace-view-slot"),
    composerScope: byId("composer-scope-slot"),
    composerStatus: byId("composer-status-slot"),
    composerActions: byId("composer-actions-slot"),
    homeBelow: byId("home-below-slot")
  }),
  getState: () => state,
  getThreads: () => threads,
  getPresentation: () => latestPresentation,
  setThreads,
  refreshThreads,
  setThreadsRenderer(fn) {
    threadsRenderer = typeof fn === "function" ? fn : null;
    listThreads();
    return () => {
      if (threadsRenderer === fn) {
        threadsRenderer = null;
        listThreads();
      }
    };
  },
  isBusy: () => busy,
  isGenerating: () => generating,
  getShowToolCalls: showToolCallsEnabled,
  setShowToolCalls,
  openHome,
  isOffline: () => Boolean(offline),
  isMacPlatform: () => isMacPlatform,
  primaryShortcutPressed,
  isHomeEmpty: () => Boolean(homeView) && state.messages.length === 0 && !state.pending,
  byId,
  element,
  status,
  notice,
  showError,
  syncControls,
  request: compatHostRequest,
  apiJson: (method, path, body, extraHeaders, opts) =>
    window.cordisBrowser?.apiJson ? window.cordisBrowser.apiJson(method, path, body, extraHeaders, opts) : null,
  apiBinary: (method, path, bytes, extraHeaders, opts) =>
    window.cordisBrowser?.apiBinary ? window.cordisBrowser.apiBinary(method, path, bytes, extraHeaders, opts) : null,
  hasHttpApi: () => Boolean(window.cordisBrowser?.isBrowserMode && window.cordisBrowser?.apiJson),
  onEvent(listener) {
    if (typeof listener !== "function") return () => {};
    return window.cordisBrowser?.onEvent ? window.cordisBrowser.onEvent(listener) : () => {};
  },
  onStateChange(listener) {
    if (typeof listener !== "function") return () => {};
    stateChangeListeners.add(listener);
    return () => stateChangeListeners.delete(listener);
  },
  onUploadProgress(listener) {
    if (typeof listener !== "function") return () => {};
    uploadProgressListeners.add(listener);
    return () => uploadProgressListeners.delete(listener);
  },
  cuSetPolicy(updates) {
    ensureOnline();
    return window.cordisBrowser?.cuSetPolicy
      ? window.cordisBrowser.cuSetPolicy(updates)
      : apiJson("POST", "/v1/computer-use/policy", updates);
  },
  cuPromptPermissions(opts) {
    ensureOnline();
    return window.cordisBrowser?.cuPromptPermissions
      ? window.cordisBrowser.cuPromptPermissions(opts)
      : apiJson("POST", "/v1/computer-use/permissions/prompt", opts || {});
  },
  getCuStatus: () => cuStatus,
  applyCuStatus,
  refreshCuStatus,
  openExternal(rawUrl) {
    const urlStr = String(rawUrl || "").trim();
    let parsed;
    try { parsed = new URL(urlStr); } catch (_) {
      return Promise.reject(new Error("Expected a valid https URL"));
    }
    if (parsed.protocol !== "https:" || !parsed.hostname || parsed.username || parsed.password) {
      return Promise.reject(new Error("Only https URLs without embedded credentials may be opened externally"));
    }
    if (window.cordisNative?.openExternal) {
      return Promise.resolve(window.cordisNative.openExternal(parsed.toString()));
    }
    window.open(parsed.toString(), "_blank", "noopener,noreferrer");
    return Promise.resolve(true);
  },
  onSyncControls(listener) {
    if (typeof listener !== "function") return () => {};
    syncControlListeners.add(listener);
    return () => syncControlListeners.delete(listener);
  },
  registerBeforeSend(hook) {
    if (typeof hook !== "function") return () => {};
    beforeSendHooks.add(hook);
    return () => beforeSendHooks.delete(hook);
  },
  registerAppLinkHandler(fn) {
    if (typeof fn !== "function") return () => {};
    appLinkHandlers.add(fn);
    return () => appLinkHandlers.delete(fn);
  },
  applyAppLink,
  perform,
  openThread,
  openHome,
  selectThread,
  applyState,
  threadDialog,
  releaseFiles,
  sidebar,
  toolActivity,
  focusDraft: () => byId("draft").focus(),
  onSync(listener) {
    if (typeof listener !== "function") return () => {};
    syncListeners.add(listener);
    try { listener(busy || Boolean(offline)); } catch (_) {}
    return () => { syncListeners.delete(listener); };
  },
  setWorkspaceVisible(visible, title) {
    if (visible) openThreadGen++;
    const main = byId("reading").closest("main");
    main.classList.toggle("with-workspace", visible);
    byId("reading").hidden = visible;
    byId("chat-footer").hidden = visible;
    byId("choose-model").hidden = visible;
    const slot = byId("workspace-view-slot");
    if (slot) slot.hidden = !visible;
    if (visible && title !== undefined) {
      byId("title").textContent = title;
      byId("title").title = title;
      byId("threads").querySelector('[aria-current="true"]')?.setAttribute("aria-current", "false");
      sidebar(false);
    }
    syncControls();
    notifyStateChange();
  },
  setHomeContextControl(node) {
    homeContextControl = node || null;
    syncHome();
  },
  registerWorkspace(extension) {
    workspaceExt = extension;
    applyPlatformShortcuts();
    syncControls();
    return () => {
      if (workspaceExt === extension) {
        workspaceExt = null;
        if (homeContextControl?.parentNode === byId("composer")) homeContextControl.remove();
        homeContextControl = null;
        syncControls();
      }
    };
  }
});

applyPlatformShortcuts();
if (window.cordisNative?.bootstrap) {
  Promise.resolve(window.cordisNative.bootstrap())
    .then(info => { if (info?.platform) setPlatformFromBootstrap(info.platform); })
    .catch(() => {});
}

perform(async () => {
  const version = presentationVersion;
  const [nextThreads, initialState] = await Promise.all([fetchThreads(), fetchState()]);
  if (initialState?.presentation && version === presentationVersion) {
    latestPresentation = initialState.presentation;
    try { await applyPresentation(initialState.presentation); }
    catch (error) { notice(error.message, "error"); }
  } else {
    try { await loadPresentation(); }
    catch (error) { notice(error.message, "error"); }
  }
  threads = nextThreads;
  applyState(initialState);
  if (initialState && Object.prototype.hasOwnProperty.call(initialState, "model")) {
    setModel(initialState.model);
  } else {
    fetchModel().then(nextModel => { if (!model) setModel(nextModel); }).catch(() => {});
  }
  if (initialState?.computer_use_available === false) cuAvailable = false;
  else if (initialState?.computer_use_available === true) cuAvailable = true;
  byId("draft").focus();
  refreshCuStatus(true);
});
window.addEventListener("focus", async () => {
  if (busy || offline) return;
  const version = ++focusVersion;
  try {
    const nextThreads = await fetchThreads();
    if (version !== focusVersion || offline) return;
    threads = nextThreads;
    listThreads();
  } catch (error) {
    if (version === focusVersion && !offline && byId("notice").hidden) showError(error);
  }
});
