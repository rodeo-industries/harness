"use strict";
// Authenticated HTTP/1.1 + SSE client transport for Cordis (browser + native desktop shells).
// Security invariants:
//   - Exchanges single-use #ticket via POST /auth/pair after stripping fragment via history.replaceState,
//     or receives a non-expiring :client desktop-token from window.cordisNative.bootstrap()
//   - Holds scoped Bearer token ONLY in closure memory (never cookies, never localStorage/sessionStorage)
//   - Uses ONE multiplexed authenticated fetch() SSE stream on /v1/events (not EventSource)
//   - Disables native stageToken for non-loopback origins
(() => {
  const selectedFiles = new Map();
  let sourceDialog = null;
  let sourceGeneration = 0;
  let bearerToken = null;
  let nativeHasToken = false;
  let nativeCanStage = false;
  let nativeCanReload = false;
  let rejectedNativeToken = null;
  let selectedThreadId = null;
  let activeRunId = null;
  let lastCursor = 0;
  let initialCursor = null;
  let sseController = null;
  let uploadController = null;
  let sessionGeneration = 0;
  let cursorReadyGeneration = 0;
  let reconnectTimer = null;
  let resyncPromise = null;
  let reconcileTimer = null;
  let reconcileBackoffMs = 1000;
  const SSE_RECONNECT_BASE_MS = 1500;
  const SSE_RECONNECT_LOOPBACK_BASE_MS = 250;
  const SSE_RECONNECT_MAX_MS = 30000;
  const SSE_RECONNECT_JITTER = 0.2;
  const SSE_IDLE_TIMEOUT_MS = 45000;
  let sseBackoffMs = null;
  let streamConnected = null;
  const pendingReconcileRuns = new Set();
  const runListeners = new Map(); // runId -> {onEvent, resolve, reject, threadId, prompted, prompting}
  const searchListeners = new Map(); // requestId -> onEvent
  const eventListeners = new Set(); // (eventType, payload) => void
  const pendingRunEvents = new Map(); // runId -> {expiresAt, events: [{eventType, ev}]}
  const PENDING_RUN_TTL_MS = 15000;
  const MAX_PENDING_RUNS = 16;
  const MAX_PENDING_EVENTS_PER_RUN = 256;
  const DEFAULT_API_TIMEOUT_MS = 30000;
  const SEARCH_API_TIMEOUT_MS = 65000;
  const UPLOAD_TIMEOUT_MS = 300000;
  const SOURCE_DOWNLOAD_TIMEOUT_MS = 60000;

  function canUseNativeDrop() {
    return Boolean(window.cordisNative && nativeHasToken && nativeCanStage);
  }

  function isQuarantined(obj) {
    if (!obj || typeof obj !== "object") return false;
    if (obj.quarantined === true) return true;
    const st = String(obj["quarantine-state"] ?? obj.quarantine_state ?? obj.quarantineState ?? "").toLowerCase();
    if (st === "quarantined") return true;
    if (String(obj.state || "").toUpperCase() === "QUARANTINED") return true;
    if (String(obj.reason || "").toLowerCase() === "quarantined") return true;
    return false;
  }

  function quarantineError(obj) {
    const reason = obj?.["quarantine-reason"] || obj?.quarantine_reason || obj?.quarantineReason;
    const msg = reason
      ? `Restricted by media quarantine policy: ${reason}`
      : "This file is quarantined and cannot be viewed or downloaded.";
    const ex = new Error(msg);
    ex.status = 403;
    ex.reason = "quarantined";
    ex.quarantined = true;
    return ex;
  }

  function isLoopbackOrigin() {
    const host = (window.location?.hostname || "").toLowerCase();
    return host === "127.0.0.1" || host === "localhost" || host === "::1" || host === "[::1]";
  }

  function sseReconnectBaseMs() {
    return isLoopbackOrigin() ? SSE_RECONNECT_LOOPBACK_BASE_MS : SSE_RECONNECT_BASE_MS;
  }

  function resetNativeSessionCapabilities() {
    nativeHasToken = false;
    nativeCanStage = false;
    nativeCanReload = false;
    selectedFiles.clear();
    try { window.cordisNative?.setDropEnabled?.(false); } catch (_) {}
    try { Promise.resolve(window.cordisNative?.clearFiles?.()).catch(() => {}); } catch (_) {}
  }

  function clearReconcileTimer() {
    if (reconcileTimer !== null) {
      if (typeof clearTimeout === "function") clearTimeout(reconcileTimer);
      reconcileTimer = null;
    }
  }

  function clearReconnectTimer() {
    if (reconnectTimer !== null) {
      if (typeof clearTimeout === "function") clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
  }

  function resetSession({rejectRuns = false, resetNative = false, rejectNativeToken = null} = {}) {
    sessionGeneration++;
    clearReconnectTimer();
    clearReconcileTimer();
    pendingReconcileRuns.clear();
    reconcileBackoffMs = 1000;
    sseBackoffMs = sseReconnectBaseMs();
    streamConnected = null;
    if (rejectNativeToken) rejectedNativeToken = rejectNativeToken;
    if (resetNative) resetNativeSessionCapabilities();
    sseController?.abort();
    sseController = null;
    if (rejectRuns) {
      uploadController?.abort("expired");
      uploadController = null;
      activeRunId = null;
      for (const listener of runListeners.values()) listener.reject(new Error("Browser pairing expired."));
      runListeners.clear();
    }
    initialCursor = null;
    cursorReadyGeneration = 0;
    lastCursor = 0;
    pendingRunEvents.clear();
    searchListeners.clear();
  }

  function emitEvent(eventType, payload) {
    for (const listener of eventListeners) {
      try { listener(eventType, payload); } catch (_) {}
    }
  }

  function combineSignalWithTimeout(callerSignal, timeoutMs) {
    if (!(timeoutMs > 0) || typeof AbortController !== "function") {
      return {signal: callerSignal, cleanup: () => {}, isTimeout: () => false};
    }
    const ctrl = new AbortController();
    let timedOut = false;
    const onCallerAbort = () => ctrl.abort(callerSignal?.reason);
    if (callerSignal) {
      if (callerSignal.aborted) {
        ctrl.abort(callerSignal.reason);
      } else {
        callerSignal.addEventListener("abort", onCallerAbort, {once: true});
      }
    }
    const timer = setTimeout(() => {
      timedOut = true;
      ctrl.abort(new Error("Request timed out"));
    }, timeoutMs);
    if (typeof timer?.unref === "function") timer.unref();
    return {
      signal: ctrl.signal,
      isTimeout: () => timedOut,
      cleanup: () => {
        clearTimeout(timer);
        if (callerSignal) callerSignal.removeEventListener("abort", onCallerAbort);
      }
    };
  }

  function selectFiles(files) {
    return Array.from(files, file => {
      const token = crypto.randomUUID
        ? crypto.randomUUID()
        : Array.from(crypto.getRandomValues(new Uint32Array(4)), n => n.toString(16).padStart(8, "0")).join("");
      selectedFiles.set(token, file);
      return {name: file.name, size: file.size, token};
    });
  }

  let dragDepth = 0;
  if (typeof document.addEventListener === "function") {
    const isFileDrag = (event) => {
      const types = event.dataTransfer?.types;
      return types
        ? (typeof types.includes === "function" ? types.includes("Files") : Array.from(types).includes("Files"))
        : false;
    };
    const nativeHandlesDrop = () => Boolean(window.cordisNative?.setDropEnabled && canUseNativeDrop());
    document.addEventListener("dragenter", event => {
      if (!isFileDrag(event)) return;
      event.preventDefault();
      if (nativeHandlesDrop()) return;
      if (++dragDepth === 1) window.chat?.fileDrag?.(true);
    });
    document.addEventListener("dragover", event => {
      if (!isFileDrag(event)) return;
      event.preventDefault();
    });
    document.addEventListener("dragleave", event => {
      if (!isFileDrag(event) || nativeHandlesDrop()) return;
      if (dragDepth > 0 && --dragDepth === 0) window.chat?.fileDrag?.(false);
    });
    document.addEventListener("drop", event => {
      if (!isFileDrag(event)) return;
      event.preventDefault();
      if (nativeHandlesDrop()) return;
      dragDepth = 0;
      window.chat?.fileDrag?.(false);
      window.chat?.addDroppedFiles?.(selectFiles(event.dataTransfer.files || []));
    });
  }

  function bufferPendingRunEvent(rid, eventType, ev) {
    const now = Date.now();
    for (const [key, entry] of pendingRunEvents) {
      if (entry.expiresAt <= now) pendingRunEvents.delete(key);
    }
    let entry = pendingRunEvents.get(rid);
    if (!entry) {
      if (pendingRunEvents.size >= MAX_PENDING_RUNS) {
        const oldest = pendingRunEvents.keys().next().value;
        if (oldest !== undefined) pendingRunEvents.delete(oldest);
      }
      entry = {expiresAt: now + PENDING_RUN_TTL_MS, events: []};
      pendingRunEvents.set(rid, entry);
    } else {
      entry.expiresAt = now + PENDING_RUN_TTL_MS;
    }
    const isPriority = eventType === "run.prompt" || eventType === "run.completed"
      || eventType === "run.stopped" || eventType === "run.failed";
    if (entry.events.length < MAX_PENDING_EVENTS_PER_RUN || isPriority) {
      entry.events.push({eventType, ev});
    }
  }

  function startSessionEvents() {
    if (initialCursor) return initialCursor;
    const gen = sessionGeneration;
    const token = bearerToken;
    const pending = apiJson("GET", "/v1/health").then(health => {
      if (gen !== sessionGeneration || token !== bearerToken) throw new Error("Browser pairing expired.");
      if (!Number.isSafeInteger(health?.cursor) || health.cursor < 0) throw new Error("Invalid event cursor.");
      lastCursor = health.cursor;
      cursorReadyGeneration = gen;
      startEventStream(gen);
    }).catch(error => {
      if (initialCursor === pending) initialCursor = null;
      throw error;
    });
    initialCursor = pending;
    return pending;
  }

  async function authenticatedFetch(path, init = {}) {
    const token = bearerToken;
    const headers = {...init.headers};
    if (token) headers.Authorization = `Bearer ${token}`;
    const response = await fetch(path, {...init, headers, credentials: "omit", mode: "same-origin", referrerPolicy: "same-origin", redirect: "error"});
    if (response.status === 401 && token && bearerToken === token) {
      const rejectNative = nativeHasToken ? token : null;
      bearerToken = null;
      resetSession({rejectRuns: true, resetNative: true, rejectNativeToken: rejectNative});
    }
    return response;
  }

  async function fetchJsonWithTimeout(path, init, {
    timeoutMs = DEFAULT_API_TIMEOUT_MS,
    signal: callerSignal,
    authenticated = true,
    timeoutMessage,
    fallbackError = status => `HTTP ${status}`
  } = {}) {
    const {signal, isTimeout, cleanup} = combineSignalWithTimeout(callerSignal, timeoutMs);
    const reqInit = {...init, ...(signal ? {signal} : {})};
    try {
      const resp = authenticated
        ? await authenticatedFetch(path, reqInit)
        : await fetch(path, {...reqInit, credentials: "omit", mode: "same-origin", referrerPolicy: "same-origin", redirect: "error"});
      let parsed = null;
      try {
        if (typeof resp.text === "function") {
          const text = await resp.text();
          parsed = text ? JSON.parse(text) : null;
        } else if (typeof resp.json === "function") {
          parsed = await resp.json();
        }
      } catch (parseErr) {
        if (isTimeout() || signal?.aborted || parseErr?.name === "AbortError") throw parseErr;
        parsed = null;
      }
      if (!resp.ok) {
        const err = parsed?.error || {};
        const ex = new Error(err.message || fallbackError(resp.status));
        Object.assign(ex, err, {status: resp.status});
        throw ex;
      }
      return parsed;
    } catch (error) {
      if (isTimeout()) {
        const ex = new Error(timeoutMessage || `Request timed out (${init.method || "GET"} ${path})`);
        ex.reason = "timeout";
        throw ex;
      }
      throw error;
    } finally {
      cleanup();
    }
  }

  function apiJson(method, path, body, extraHeaders = {}, opts = {}) {
    const init = {
      method,
      headers: body !== undefined ? {"Content-Type": "application/json", ...extraHeaders} : extraHeaders
    };
    if (body !== undefined) init.body = typeof body === "string" ? body : JSON.stringify(body);
    return fetchJsonWithTimeout(path, init, {
      timeoutMs: opts.timeoutMs ?? DEFAULT_API_TIMEOUT_MS,
      signal: opts.signal,
      timeoutMessage: `Request timed out (${method} ${path})`
    });
  }

  async function pairWithTicket(ticket) {
    const data = await fetchJsonWithTimeout("/auth/pair", {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify({ticket: ticket.trim()})
    }, {
      authenticated: false,
      timeoutMessage: "Pairing request timed out.",
      fallbackError: () => "Invalid or expired pairing ticket."
    });
    if (!data?.token) {
      throw new Error(data?.error?.message || "Invalid or expired pairing ticket.");
    }
    resetSession({resetNative: true});
    bearerToken = data.token;
    return data;
  }

  function bindDialogBackdropClose(dialog, onBackdropClose) {
    if (!dialog?.addEventListener) return;
    let downOnBackdrop = false;
    dialog.addEventListener("pointerdown", event => { downOnBackdrop = event.target === dialog; });
    dialog.addEventListener("click", event => {
      if (event.target === dialog && downOnBackdrop) {
        if (typeof onBackdropClose === "function") onBackdropClose();
        else dialog.close?.();
      }
      downOnBackdrop = false;
    });
  }

  function showPairingDialog() {
    return new Promise((resolve, reject) => {
      let dlg = document.getElementById("pair-dialog");
      if (!dlg) {
        dlg = document.createElement("dialog");
        dlg.id = "pair-dialog";
        dlg.tabIndex = -1;
        dlg.setAttribute("aria-label", "Pair browser with Cordis server");
        const form = document.createElement("form");
        const h2 = document.createElement("h2");
        h2.textContent = "Connect to Cordis";
        const p = document.createElement("p");
        p.textContent = "Browser tokens live only in memory. Paste a one-time pairing ticket or reopen from the server pairing URL.";
        const label = document.createElement("label");
        label.htmlFor = "pair-ticket-input";
        label.setAttribute?.("for", "pair-ticket-input");
        label.textContent = "One-time pairing ticket";
        const input = document.createElement("input");
        input.id = "pair-ticket-input";
        input.type = "password";
        input.placeholder = "One-time pairing ticket";
        input.autocomplete = "off";
        input.required = true;
        const errEl = document.createElement("p");
        errEl.id = "pair-error";
        errEl.style.color = "var(--danger, #b3352c)";
        errEl.hidden = true;
        const btns = document.createElement("div");
        btns.className = "buttons";
        const submit = document.createElement("button");
        submit.className = "primary";
        submit.type = "submit";
        submit.textContent = "Connect";
        btns.append(submit);
        form.append(h2, p, label, input, errEl, btns);
        dlg.append(form);
        document.body.append(dlg);
        bindDialogBackdropClose(dlg, () => {
          dlg.close?.();
          dlg.oncancel?.();
        });
        form.onsubmit = async (ev) => {
          ev.preventDefault();
          errEl.hidden = true;
          try {
            await pairWithTicket(input.value);
            input.value = "";
            dlg.close();
            dlg.remove();
            resolve();
          } catch (e) {
            errEl.textContent = e.message;
            errEl.hidden = false;
          }
        };
      }
      dlg.oncancel = () => { dlg.remove(); reject(new Error("Browser pairing was cancelled.")); };
      if (!dlg.open) {
        dlg.showModal();
        document.getElementById("pair-ticket-input")?.focus?.({preventScroll: true});
      }
    });
  }

  let authReadyPromise = null;
  function ensureAuthenticated() {
    if (bearerToken) return Promise.resolve();
    if (authReadyPromise) return authReadyPromise;
    authReadyPromise = (async () => {
      if (window.cordisNative?.bootstrap) {
        const info = await window.cordisNative.bootstrap();
        if (info?.token && info.token !== rejectedNativeToken) {
          const caps = info.capabilities ?? info;
          resetSession();
          bearerToken = info.token;
          rejectedNativeToken = null;
          nativeHasToken = true;
          nativeCanStage = Boolean(caps?.nativeStaging) && isLoopbackOrigin();
          nativeCanReload = Boolean(caps?.nativeReload);
          if (!nativeCanStage) {
            try { window.cordisNative?.setDropEnabled?.(false); } catch (_) {}
          }
          return;
        }
        resetNativeSessionCapabilities();
      }
      const hash = window.location.hash || "";
      const match = hash.match(/[#&]ticket=([^&]+)/);
      if (match) {
        // Strip single-use ticket from URL bar & browser history immediately.
        history.replaceState(null, "", window.location.pathname + window.location.search);
        try {
          await pairWithTicket(decodeURIComponent(match[1]));
          return;
        } catch (_) {
          // Fall through to pairing dialog if ticket expired or already redeemed.
        }
      }
      await showPairingDialog();
    })().finally(() => { authReadyPromise = null; });
    return authReadyPromise;
  }

  async function ensureReady() {
    await ensureAuthenticated();
    await startSessionEvents();
  }

  async function reconcilePendingRuns(expectedGen) {
    if (expectedGen !== sessionGeneration || !bearerToken) return;
    let anyFailed = false;
    for (const rid of Array.from(pendingReconcileRuns)) {
      if (!runListeners.has(rid)) {
        pendingReconcileRuns.delete(rid);
        continue;
      }
      try {
        const {run} = await apiJson("GET", `/v1/runs/${rid}`);
        if (expectedGen !== sessionGeneration) return;
        pendingReconcileRuns.delete(rid);
        if (run?.status && ["completed", "stopped", "failed"].includes(run.status)) {
          handleEvent("run." + run.status, {"run-id": rid, payload: run});
        }
      } catch (_) {
        if (expectedGen !== sessionGeneration) return;
        if (runListeners.has(rid)) anyFailed = true;
        else pendingReconcileRuns.delete(rid);
      }
    }
    if (anyFailed && pendingReconcileRuns.size > 0 && expectedGen === sessionGeneration && bearerToken) {
      clearReconcileTimer();
      const delay = reconcileBackoffMs;
      reconcileBackoffMs = Math.min(10000, reconcileBackoffMs * 2);
      reconcileTimer = setTimeout(() => {
        reconcileTimer = null;
        reconcilePendingRuns(expectedGen);
      }, delay);
      if (typeof reconcileTimer?.unref === "function") reconcileTimer.unref();
    } else if (pendingReconcileRuns.size === 0) {
      clearReconcileTimer();
      reconcileBackoffMs = 1000;
    }
  }

  async function resyncAfterEviction(expectedGen) {
    if (resyncPromise) return resyncPromise;
    resyncPromise = (async () => {
      try {
        if (expectedGen !== sessionGeneration || !bearerToken) return;
        const health = await apiJson("GET", "/v1/health").catch(() => null);
        if (expectedGen !== sessionGeneration) return;
        if (Number.isSafeInteger(health?.cursor) && health.cursor > lastCursor) {
          lastCursor = health.cursor;
        }
        const targetTid = selectedThreadId;
        let threadDeleted = false;
        const [st, pres] = await Promise.all([
          targetTid
            ? apiJson("GET", `/v1/threads/${targetTid}`).catch(err => {
                if (err?.status === 404) {
                  if (selectedThreadId !== targetTid) return null;
                  threadDeleted = true;
                  selectedThreadId = null;
                  return apiJson("GET", "/v1/state").catch(() => null);
                }
                return null;
              })
            : apiJson("GET", "/v1/state").catch(() => null),
          apiJson("GET", "/v1/presentation").catch(() => null)
        ]);
        if (expectedGen !== sessionGeneration) return;
        const threadDrifted = threadDeleted
          ? selectedThreadId !== null
          : selectedThreadId !== targetTid;
        const safeState = threadDrifted ? null : st;
        if (threadDeleted && !threadDrifted && safeState?.thread?.id != null) {
          selectedThreadId = safeState.thread.id;
        }
        if (Number.isSafeInteger(safeState?.cursor) && safeState.cursor > lastCursor) {
          lastCursor = safeState.cursor;
        }
        for (const [rid] of Array.from(runListeners.entries())) {
          pendingReconcileRuns.add(rid);
        }
        await reconcilePendingRuns(expectedGen);
        if (expectedGen !== sessionGeneration) return;
        if (safeState || pres) {
          emitEvent("stream.resync", {state: safeState, presentation: pres, threadDeleted});
        }
      } finally {
        resyncPromise = null;
        if (expectedGen === sessionGeneration && cursorReadyGeneration === expectedGen && bearerToken) {
          const prev = sseController;
          sseController = null;
          prev?.abort();
          clearReconnectTimer();
          startEventStream(expectedGen);
        }
      }
    })();
    return resyncPromise;
  }

  function handleSseEvent(eventType, rawData) {
    let ev;
    try { ev = JSON.parse(rawData); } catch (_) { return; }
    sseBackoffMs = sseReconnectBaseMs();
    handleEvent(eventType, ev);
  }

  function handleEvent(eventType, ev) {
    if (typeof ev.seq === "number" && ev.seq > lastCursor) lastCursor = ev.seq;
    const payload = ev.payload || {};
    const rid = ev["run-id"] || payload["run-id"];

    if (eventType === "stream.evicted" || eventType === "bus-closed") {
      const nextCursor = ev.cursor ?? payload.cursor;
      if (Number.isSafeInteger(nextCursor) && nextCursor > lastCursor) lastCursor = nextCursor;
      resyncAfterEviction(sessionGeneration);
      return;
    }
    if (eventType === "search.progress") {
      const reqId = payload["request-id"] || payload.request_id || ev["request-id"];
      const onProgress = reqId && searchListeners.get(reqId);
      if (onProgress) onProgress(payload.event || payload);
      emitEvent(eventType, {
        ...payload,
        ...(reqId != null ? {"request-id": reqId} : {})
      });
      return;
    }
    if (eventType && eventType.startsWith("media.")) {
      window.dispatchEvent(new CustomEvent("cordis:media-event", {detail: {type: eventType, payload}}));
      emitEvent(eventType, payload);
      return;
    }
    if (eventType && !eventType.startsWith("run.")) {
      emitEvent(eventType, payload);
      return;
    }

    const listener = rid && runListeners.get(rid);
    if (eventType === "run.queued"
        || eventType === "run.running"
        || eventType === "run.delta"
        || eventType === "run.tool"
        || eventType === "run.tool-preparing"
        || eventType === "run.completed"
        || eventType === "run.failed"
        || eventType === "run.stopped") {
      emitEvent(eventType, {
        ...payload,
        ...(rid != null ? {"run-id": rid} : {}),
        "thread-id": ev["thread-id"] ?? payload["thread-id"] ?? listener?.threadId
      });
    }
    if (!listener) {
      if (rid && eventType && eventType.startsWith("run.")) {
        bufferPendingRunEvent(rid, eventType, ev);
      }
      return;
    }
    if (eventType === "run.delta") {
      listener.onEvent({type: "delta", text: payload.text || ""});
    } else if (eventType === "run.reasoning-delta") {
      listener.onEvent({type: "reasoning-delta", text: payload.text || ""});
    } else if (eventType === "run.prompt") {
      if (listener.prompted) return;
      listener.prompted = true;
      listener.prompting = false;
      listener.onEvent({...payload, type: "prompt"});
    } else if (eventType === "run.queued" || eventType === "run.running") {
      if (!listener.prompted && !listener.prompting) {
        listener.prompting = true;
        const expectedGen = sessionGeneration;
        apiJson("GET", `/v1/threads/${listener.threadId}`).then(view => {
          if (expectedGen !== sessionGeneration || runListeners.get(rid) !== listener || listener.prompted) return;
          listener.prompted = true;
          listener.onEvent({type: "prompt", thread: view.thread, messages: view.messages, pending: true});
        }).catch(() => {}).finally(() => {
          listener.prompting = false;
        });
      }
    } else if (eventType === "run.tool") {
      listener.onEvent({...payload, type: "tool"});
    } else if (eventType === "run.tool-preparing") {
      listener.onEvent({type: "tool-preparing"});
    } else if (eventType === "run.completed") {
      runListeners.delete(rid);
      if (activeRunId === rid) activeRunId = null;
      apiJson("GET", `/v1/threads/${listener.threadId}`).then(listener.resolve, listener.reject);
    } else if (eventType === "run.stopped") {
      runListeners.delete(rid);
      if (activeRunId === rid) activeRunId = null;
      const err = new Error("Turn stopped");
      err.reason = "stopped";
      err.id = listener.threadId;
      err.pending = true;
      listener.reject(err);
    } else if (eventType === "run.failed") {
      runListeners.delete(rid);
      if (activeRunId === rid) activeRunId = null;
      const info = payload.error || {};
      const err = new Error(info.message || "Run failed");
      err.reason = info.reason || "failed";
      err.id = listener.threadId;
      err.pending = true;
      listener.reject(err);
    }
  }

  function nextSseReconnectDelayMs() {
    const baseDelay = sseBackoffMs ?? sseReconnectBaseMs();
    sseBackoffMs = Math.min(SSE_RECONNECT_MAX_MS, baseDelay * 2);
    const jitter = 1 + (Math.random() * 2 - 1) * SSE_RECONNECT_JITTER;
    return Math.max(0, Math.round(baseDelay * jitter));
  }

  function createSseLineParser() {
    let buf = "";
    let curEvent = "message";
    let dataLines = [];
    return function feed(chunk) {
      if (!chunk) return;
      buf += chunk;
      let pos = 0;
      let nl;
      while ((nl = buf.indexOf("\n", pos)) >= 0) {
        const end = nl > pos && buf.charCodeAt(nl - 1) === 13 ? nl - 1 : nl;
        const line = buf.slice(pos, end);
        pos = nl + 1;
        if (line === "") {
          if (dataLines.length) {
            handleSseEvent(curEvent, dataLines.join("\n"));
            dataLines = [];
          }
          curEvent = "message";
        } else if (line.startsWith("event:")) {
          curEvent = line.slice(6).trim();
        } else if (line.startsWith("data:")) {
          dataLines.push(line.slice(5).trimStart());
        }
      }
      if (pos > 0) buf = buf.slice(pos);
    };
  }

  function isWebKitShell() {
    return typeof window.webkit?.messageHandlers === "object"
      && window.webkit.messageHandlers !== null
      && typeof XMLHttpRequest === "function";
  }

  const XHR_SSE_ROTATE_CHARS = 4 * 1024 * 1024;

  function streamSseWithXhr(url, token, ctrl, gen, onConnected, resetWatchdog, feed) {
    return new Promise(resolve => {
      const xhr = new XMLHttpRequest();
      let consumed = 0;
      let connected = false;
      let rotated = false;
      let settled = false;
      const finish = () => {
        if (settled) return;
        settled = true;
        ctrl.signal.removeEventListener("abort", abortXhr);
        resolve({rotated});
      };
      const abortXhr = () => {
        try { xhr.abort(); } catch (_) {}
        finish();
      };
      const drain = () => {
        if (ctrl.signal.aborted || gen !== sessionGeneration) return;
        const text = xhr.responseText || "";
        if (text.length > consumed) {
          const delta = text.slice(consumed);
          consumed = text.length;
          resetWatchdog();
          feed(delta);
          if (consumed >= XHR_SSE_ROTATE_CHARS && !ctrl.signal.aborted && gen === sessionGeneration) {
            rotated = true;
            try { xhr.abort(); } catch (_) {}
            finish();
          }
        }
      };
      ctrl.signal.addEventListener("abort", abortXhr, {once: true});
      xhr.open("GET", url, true);
      xhr.withCredentials = false;
      xhr.responseType = "text";
      xhr.setRequestHeader("Accept", "text/event-stream");
      if (token) xhr.setRequestHeader("Authorization", `Bearer ${token}`);
      xhr.onreadystatechange = () => {
        if (ctrl.signal.aborted || gen !== sessionGeneration) return;
        if (xhr.readyState >= 2 && !connected) {
          if (xhr.status === 401 && token && bearerToken === token) {
            const rejectNative = nativeHasToken ? token : null;
            bearerToken = null;
            resetSession({rejectRuns: true, resetNative: true, rejectNativeToken: rejectNative});
            abortXhr();
            return;
          }
          if (xhr.status !== 200) {
            abortXhr();
            return;
          }
          if (xhr.responseURL) {
            try {
              const target = new URL(xhr.responseURL, window.location.href);
              if (target.origin !== window.location.origin || target.pathname !== "/v1/events") {
                abortXhr();
                return;
              }
            } catch (_) {
              abortXhr();
              return;
            }
          }
          connected = true;
          onConnected();
          resetWatchdog();
        }
        if (xhr.readyState === 3 || xhr.readyState === 4) {
          drain();
        }
        if (xhr.readyState === 4) {
          finish();
        }
      };
      xhr.onprogress = drain;
      xhr.onerror = finish;
      xhr.onabort = finish;
      try {
        xhr.send();
      } catch (_) {
        finish();
      }
    });
  }

  async function startEventStream(expectedGen = sessionGeneration) {
    if (expectedGen !== sessionGeneration || cursorReadyGeneration !== expectedGen || sseController || !bearerToken) return;
    clearReconnectTimer();
    const gen = expectedGen;
    const ctrl = new AbortController();
    sseController = ctrl;
    let watchdogTimer = null;
    let idleTimedOut = false;
    let rotated = false;
    let reader = null;
    const clearWatchdog = () => {
      if (watchdogTimer !== null) {
        if (typeof clearTimeout === "function") clearTimeout(watchdogTimer);
        watchdogTimer = null;
      }
    };
    const resetWatchdog = () => {
      clearWatchdog();
      watchdogTimer = setTimeout(() => {
        watchdogTimer = null;
        if (ctrl.signal.aborted || gen !== sessionGeneration) return;
        idleTimedOut = true;
        ctrl.abort(new Error("SSE idle timeout"));
      }, SSE_IDLE_TIMEOUT_MS);
      if (typeof watchdogTimer?.unref === "function") watchdogTimer.unref();
    };
    const onAbort = () => {
      if (reader) {
        try { Promise.resolve(reader.cancel()).catch(() => {}); } catch (_) {}
      }
    };
    const onConnected = () => {
      if (streamConnected !== true) {
        streamConnected = true;
        emitEvent("stream.status", {connected: true});
      }
      if (pendingReconcileRuns.size > 0) {
        reconcileBackoffMs = 1000;
        reconcilePendingRuns(gen);
      }
    };
    ctrl.signal.addEventListener("abort", onAbort, {once: true});
    const url = `/v1/events?after=${lastCursor}&local_ui=true`;
    const feed = createSseLineParser();
    try {
      if (isWebKitShell()) {
        // WKWebView's fetch() ReadableStream can buffer small chunked SSE frames
        // indefinitely across NetworkProcess IPC; XHR onprogress delivers each chunk immediately.
        const res = await streamSseWithXhr(url, bearerToken, ctrl, gen, onConnected, resetWatchdog, feed);
        rotated = Boolean(res?.rotated);
      } else {
        const resp = await authenticatedFetch(url, {
          method: "GET",
          headers: {"Accept": "text/event-stream"},
          cache: "no-store",
          signal: ctrl.signal
        });
        if (!resp.ok || !resp.body || ctrl.signal.aborted || gen !== sessionGeneration) return;
        onConnected();
        reader = resp.body.getReader();
        resetWatchdog();
        const decoder = new TextDecoder();
        for (;;) {
          const {done, value} = await reader.read();
          if (done || ctrl.signal.aborted || gen !== sessionGeneration) break;
          if (value?.byteLength) resetWatchdog();
          feed(decoder.decode(value, {stream: true}));
        }
      }
    } catch (_) {
      // Transient drop or abort; reconnect if still authenticated in the same session.
    } finally {
      clearWatchdog();
      ctrl.signal.removeEventListener("abort", onAbort);
      if (sseController === ctrl) sseController = null;
      if (gen === sessionGeneration && cursorReadyGeneration === gen && bearerToken && (!ctrl.signal.aborted || idleTimedOut || rotated) && !resyncPromise) {
        clearReconnectTimer();
        if (rotated) {
          startEventStream(gen);
        } else {
          const retryInMs = nextSseReconnectDelayMs();
          streamConnected = false;
          emitEvent("stream.status", {connected: false, retryInMs});
          reconnectTimer = setTimeout(() => {
            reconnectTimer = null;
            startEventStream(gen);
          }, retryInMs);
        }
      }
    }
  }

  function makeOpenExternalButton(preview) {
    if (isQuarantined(preview) || !preview?.["content-url"] || !nativeHasToken || typeof window.cordisNative?.openExternalFile !== "function") {
      return null;
    }
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "source-open-external";
    btn.textContent = "Open externally";
    btn.onclick = async () => {
      btn.disabled = true;
      try {
        await window.cordisNative.openExternalFile({
          contentUrl: preview["content-url"],
          name: preview.name || "attachment",
          open: true
        });
      } catch (error) {
        window.cordisHost?.showError?.(error);
      } finally {
        btn.disabled = false;
      }
    };
    return btn;
  }

  function showVideo(preview) {
    if (isQuarantined(preview)) return false;
    const path = preview?.["video-viewer-url"];
    if (!path?.startsWith("/video-viewer.html?")) return false;
    sourceDialog?.close();
    const dialog = document.createElement("dialog");
    sourceDialog = dialog;
    dialog.className = "video-dialog";
    dialog.tabIndex = -1;
    if (preview.uuid) dialog.setAttribute("data-uuid", String(preview.uuid));
    dialog.setAttribute("data-kind", "video");
    dialog.setAttribute("aria-label", preview.name || "Video");
    const close = document.createElement("button");
    close.type = "button";
    close.textContent = "Close";
    close.onclick = () => dialog.close();
    const save = document.createElement("button");
    save.type = "button";
    save.textContent = "Save original";
    save.onclick = async () => {
      save.disabled = true;
      try {
        if (isQuarantined(preview)) throw quarantineError(preview);
        const baseOrigin = (typeof location !== "undefined" && location?.origin) || window.location?.origin || "http://127.0.0.1";
        const hashParams = new URLSearchParams(new URL(path, baseOrigin).hash.slice(1));
        const grant = hashParams.get("viewer") || "";
        const media = await fetch(`/v1/attachments/${encodeURIComponent(preview.uuid)}/media-token`, {
          method: "POST", credentials: "omit", mode: "same-origin", redirect: "error",
          headers: {"X-Cordis-Viewer": grant, "Content-Type": "application/json"}, body: "{}"
        });
        if (!media.ok) throw new Error("Could not download this attachment");
        const data = await media.json();
        if (isQuarantined(data)) throw quarantineError(data);
        const link = document.createElement("a");
        link.download = preview.name;
        link.rel = "noopener noreferrer";
        link.href = data.url;
        if (link.style) link.style.display = "none";
        document.body?.append?.(link);
        link.click?.();
        link.remove?.();
      } catch (error) {
        save.textContent = "Save original";
        window.cordisHost?.showError?.(error);
      } finally { save.disabled = false; }
    };
    const openExt = makeOpenExternalButton(preview);
    const frame = document.createElement("iframe");
    frame.title = preview.name || "Video";
    frame.src = path;
    dialog.append(...[close, save, openExt, frame].filter(Boolean));
    document.body.append(dialog);
    bindDialogBackdropClose(dialog);
    dialog.onclose = () => {
      dialog.remove();
      if (sourceDialog === dialog) sourceDialog = null;
      window.cordisHost?.syncControls?.();
    };
    dialog.showModal();
    dialog.focus?.({preventScroll: true});
    window.cordisHost?.syncControls?.();
    return true;
  }

  async function uploadBrowserFile(file, onEvent, index = 1, count = 1, signal) {
    if (onEvent) onEvent({type: "upload", name: file.name, index, count, bytes: 0, size: file.size});
    const data = await fetchJsonWithTimeout(
      "/v1/workspace/files?filename=" + encodeURIComponent(file.name),
      {
        method: "POST",
        headers: {"Content-Type": "application/octet-stream"},
        body: file
      },
      {
        timeoutMs: UPLOAD_TIMEOUT_MS,
        signal,
        timeoutMessage: `Upload timed out for ${file.name}`,
        fallbackError: status => `Upload failed (HTTP ${status})`
      }
    );
    const fileUuid = typeof data?.uuid === "string" ? data.uuid.trim() : "";
    if (!fileUuid) throw new Error(`Upload failed for ${file.name}: missing uuid`);
    if (!signal?.aborted && onEvent) onEvent({type: "upload", name: file.name, index, count, bytes: file.size, size: file.size});
    return fileUuid;
  }

  function filesFor(params) {
    if (params.browserFiles) return params.browserFiles;
    return (params.tokens || []).map(token => {
      const file = selectedFiles.get(token);
      if (!file) throw new Error("Select the attachments again.");
      return file;
    });
  }

  function pickBrowserFiles() {
    return new Promise(resolve => {
      const input = document.createElement("input");
      input.type = "file";
      input.multiple = true;
      const supportsCancel = "oncancel" in input;
      let settled = false;
      let focusTimer = null;
      const cleanup = () => {
        if (focusTimer !== null) {
          clearTimeout(focusTimer);
          focusTimer = null;
        }
        if (typeof window.removeEventListener === "function") {
          window.removeEventListener("focus", onFocus);
        }
      };
      const finish = files => {
        if (settled) return;
        settled = true;
        cleanup();
        resolve(files);
      };
      const onFocus = () => {
        if (settled || focusTimer !== null) return;
        focusTimer = setTimeout(() => {
          focusTimer = null;
          finish([]);
        }, 300);
        if (typeof focusTimer?.unref === "function") focusTimer.unref();
      };
      input.oncancel = () => finish([]);
      input.onchange = () => finish(selectFiles(input.files));
      if (!supportsCancel && typeof window.addEventListener === "function") {
        window.addEventListener("focus", onFocus, {once: true});
      }
      input.click();
    });
  }

  function cancelledUploadError() {
    const stopped = new Error("Upload cancelled");
    stopped.reason = "stopped";
    return stopped;
  }

  const UPLOAD_CONCURRENCY = 4;
  const UPLOAD_FAILED_REASON = Symbol("upload-failed");

  function checkUploadAbort(signal) {
    if (!signal.aborted) return;
    if (signal.reason === UPLOAD_FAILED_REASON) return;
    if (signal.reason === "user") throw cancelledUploadError();
    throw new Error("Browser pairing expired.");
  }

  async function runUploadSequence(items, uploadOne, concurrency = UPLOAD_CONCURRENCY, opts = {}) {
    const uploadedUuids = new Array(items.length);
    if (!items.length) return uploadedUuids;
    const {prioritize, onItemUploaded, signal: callerSignal} = opts || {};
    const order = items.map((_, i) => i);
    if (typeof prioritize === "function") {
      order.sort((a, b) => {
        const pa = Number(prioritize(items[a], a)) || 0;
        const pb = Number(prioritize(items[b], b)) || 0;
        return pa !== pb ? pa - pb : a - b;
      });
    } else if (Array.isArray(prioritize) && prioritize.length === items.length) {
      const seen = new Set();
      const valid = prioritize.every(idx => Number.isInteger(idx) && idx >= 0 && idx < items.length && !seen.has(idx) && (seen.add(idx), true));
      if (valid) {
        for (let k = 0; k < order.length; k++) order[k] = prioritize[k];
      }
    }
    const ctrl = new AbortController();
    const trackGlobal = !callerSignal;
    if (trackGlobal) uploadController = ctrl;
    const onCallerAbort = () => {
      if (!ctrl.signal.aborted) ctrl.abort(callerSignal.reason ?? "user");
    };
    if (callerSignal) {
      if (callerSignal.aborted) onCallerAbort();
      else callerSignal.addEventListener("abort", onCallerAbort, {once: true});
    }
    let firstError = null;
    let nextPos = 0;
    const workerCount = Math.max(1, Math.min(Number(concurrency) || 1, items.length));

    async function worker() {
      while (!firstError) {
        checkUploadAbort(ctrl.signal);
        const pos = nextPos++;
        if (pos >= order.length) return;
        const origIdx = order[pos];
        try {
          const uuid = await uploadOne(items[origIdx], pos + 1, items.length, ctrl.signal);
          checkUploadAbort(ctrl.signal);
          uploadedUuids[origIdx] = uuid;
          if (typeof onItemUploaded === "function") {
            try { onItemUploaded(uuid, items[origIdx], origIdx); } catch (_) {}
          }
        } catch (err) {
          if (!firstError) {
            firstError = err;
            if (!ctrl.signal.aborted) ctrl.abort(UPLOAD_FAILED_REASON);
          }
          throw err;
        }
      }
    }

    try {
      await Promise.all(Array.from({length: workerCount}, () => worker()));
      checkUploadAbort(ctrl.signal);
      return uploadedUuids;
    } catch (error) {
      const err = firstError || error;
      if (ctrl.signal.aborted && ctrl.signal.reason !== UPLOAD_FAILED_REASON) {
        if (ctrl.signal.reason === "user") throw cancelledUploadError();
        if (err === ctrl.signal.reason || err?.name === "AbortError"
            || error === ctrl.signal.reason || error?.name === "AbortError") {
          throw new Error("Browser pairing expired.");
        }
      }
      throw err;
    } finally {
      if (callerSignal) callerSignal.removeEventListener("abort", onCallerAbort);
      if (uploadController === ctrl) uploadController = null;
    }
  }

  async function uploadCommandFiles(params, onEvent, opts = {}) {
    const concurrency = opts.concurrency ?? params?.concurrency ?? UPLOAD_CONCURRENCY;
    const seqOpts = {
      prioritize: opts.prioritize ?? params?.prioritize,
      onItemUploaded: opts.onItemUploaded ?? params?.onItemUploaded,
      signal: opts.signal ?? params?.signal
    };
    if (params?.browserFiles) {
      return runUploadSequence(params.browserFiles, (file, index, count, signal) =>
        uploadBrowserFile(file, onEvent, index, count, signal), concurrency, seqOpts);
    }
    const tokens = params?.tokens || [];
    if (!tokens.length) return [];
    if (tokens.every(t => selectedFiles.has(t))) {
      return runUploadSequence(filesFor(params), (file, index, count, signal) =>
        uploadBrowserFile(file, onEvent, index, count, signal), concurrency, seqOpts);
    }
    if (window.cordisNative?.stageToken) {
      if (!isLoopbackOrigin()) {
        throw new Error("Native file upload is disabled for non-loopback origins.");
      }
      return runUploadSequence(tokens, async (token, index, count, signal) => {
        const res = await window.cordisNative.stageToken(token, {index, count}, ev => {
          if (!signal.aborted && onEvent) onEvent(ev);
        });
        const fileUuid = typeof res === "string" ? res : (res?.uuid || res?.["stage-id"] || res?.stageId);
        if (!fileUuid) throw new Error("Failed to upload attachment.");
        return fileUuid;
      }, concurrency, seqOpts);
    }
    throw new Error("Select the attachments again.");
  }

  async function runTurn(retry, params = {}, onEvent = () => {}) {
    await ensureReady();
    let tid = selectedThreadId;
    if (!tid) {
      if (retry) throw new Error("Open a thread before retrying.");
      const created = await apiJson("POST", "/v1/threads", {title: "New conversation"});
      tid = created.thread.id;
      selectedThreadId = tid;
      onEvent({type: "thread", thread: created.thread});
    }
    const before = await apiJson("GET", `/v1/threads/${tid}`);
    const runTurnConcurrency = params?.concurrency ?? 1;
    const uploadedUuids = retry ? [] : await uploadCommandFiles(params, onEvent, {concurrency: runTurnConcurrency});
    const idem = (crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + "-" + Math.random());
    const path = retry ? `/v1/threads/${tid}/retry` : `/v1/threads/${tid}/runs`;
    const body = retry
      ? {"expected-head": before.head ?? null}
      : {prompt: params.text || "", "expected-head": before.head ?? null,
         ...(uploadedUuids.length ? {attachments: uploadedUuids} : {})};
    const admitted = await apiJson("POST", path, body, {"Idempotency-Key": idem});
    const runId = admitted.run.id;
    activeRunId = runId;
    return await new Promise((resolve, reject) => {
      const listener = {onEvent, resolve, reject, threadId: tid, prompted: false, prompting: false};
      runListeners.set(runId, listener);
      const buffered = pendingRunEvents.get(runId);
      if (buffered) {
        pendingRunEvents.delete(runId);
        for (const item of buffered.events) {
          handleEvent(item.eventType, item.ev);
        }
      }
      if (runListeners.get(runId) !== listener) return;
      // The stream can deliver a terminal or prompt event before the admission response arrives.
      apiJson("GET", `/v1/runs/${runId}`).then(({run}) => {
        if (run?.status) handleEvent("run." + run.status, {"run-id": runId, payload: run});
      }).catch(error => {
        if (runListeners.delete(runId)) {
          if (activeRunId === runId) activeRunId = null;
          reject(error);
        }
      });
    });
  }

  async function cancelActive() {
    await ensureReady();
    if (uploadController) {
      uploadController.abort("user");
      uploadController = null;
      window.cordisNative?.cancelStage?.();
      return true;
    }
    if (!activeRunId) return false;
    await apiJson("POST", `/v1/runs/${activeRunId}/cancel`, {});
    return true;
  }

  async function pickFiles() {
    await ensureReady();
    return (window.cordisNative?.pickFiles && nativeHasToken && nativeCanStage)
      ? await window.cordisNative.pickFiles()
      : pickBrowserFiles();
  }

  async function releaseFiles(tokens = []) {
    await ensureReady();
    for (const token of tokens) selectedFiles.delete(token);
    if (window.cordisNative?.releaseFiles) await window.cordisNative.releaseFiles(tokens);
    return true;
  }

  async function closeSource() {
    await ensureReady();
    ++sourceGeneration;
    sourceDialog?.close();
    return true;
  }

  async function openSource(params = {}) {
    await ensureReady();
    if (isQuarantined(params)) throw quarantineError(params);
    let path;
    if (params.op === "cases/open-file") {
      if (params["case-id"] == null) throw new Error("Open a case first.");
      path = `/v1/cases/${params["case-id"]}/sources/open`;
    } else if (params["case-id"] != null) {
      path = `/v1/cases/${params["case-id"]}/sources/open`;
    } else {
      const tid = params["thread-id"] ?? selectedThreadId;
      path = tid != null ? `/v1/threads/${tid}/sources/open` : "/v1/workspace/sources/open";
    }
    const generation = ++sourceGeneration;
    const preview = await apiJson("POST", path, params);
    if (sourceGeneration !== generation) return preview;
    if (isQuarantined(preview)) throw quarantineError(preview);
    if (showVideo(preview)) return preview;
    const inlineText = preview["passage-text"] ?? preview.text;
    const hasInlineText = typeof inlineText === "string";
    const figureImg = typeof preview["figure-image"] === "string"
      && /^data:image\/(png|jpeg|webp|gif);base64,/i.test(preview["figure-image"])
      ? preview["figure-image"]
      : null;
    if (!preview["content-url"] && !hasInlineText && !figureImg) return preview;

    let canPreview = false;
    let pdf = false;
    let previewUrl = null;
    let downloadUrl = null;
    if (preview["content-url"]) {
      const {signal, isTimeout, cleanup} = combineSignalWithTimeout(null, SOURCE_DOWNLOAD_TIMEOUT_MS);
      let blob;
      try {
        const resp = await authenticatedFetch(preview["content-url"], signal ? {signal} : {});
        if (!resp.ok) throw new Error(`Could not download attachment (HTTP ${resp.status})`);
        blob = await resp.blob();
      } catch (error) {
        if (isTimeout()) {
          const ex = new Error(`Timed out downloading ${preview.name || "attachment"}`);
          ex.reason = "timeout";
          throw ex;
        }
        throw error;
      } finally {
        cleanup();
      }
      const type = blob.type.split(";")[0];
      pdf = type === "application/pdf" && await blob.slice(0, 5).text() === "%PDF-";
      if (sourceGeneration !== generation) return preview;
      canPreview = pdf || /^image\/(png|jpeg|gif|webp|bmp)$/.test(type);
      previewUrl = canPreview ? URL.createObjectURL(blob) : null;
      const downloadBlob = typeof Blob === "function"
        ? new Blob([blob], {type: "application/octet-stream"})
        : blob.slice(0, blob.size, "application/octet-stream");
      downloadUrl = URL.createObjectURL(downloadBlob);
    }

    sourceDialog?.close();
    const dialog = document.createElement("dialog");
    sourceDialog = dialog;
    dialog.className = "browser-source";
    dialog.tabIndex = -1;
    if (preview.uuid) dialog.setAttribute("data-uuid", String(preview.uuid));
    if (preview.kind) dialog.setAttribute("data-kind", String(preview.kind));
    dialog.setAttribute("aria-label", preview.name || "Source");
    const title = document.createElement("h2");
    title.textContent = preview.name || "Source";
    dialog.append(title);
    if (typeof preview.quote === "string" && preview.quote.trim()) {
      const quote = document.createElement("p");
      quote.className = "source-quote";
      quote.textContent = preview.quote.trim();
      dialog.append(quote);
    }
    if (canPreview) {
      const view = document.createElement(pdf ? "iframe" : "img");
      view.title = title.textContent;
      view.src = pdf ? previewUrl + "#page=" + (Number(preview.page) || 1) : previewUrl;
      dialog.append(view);
    } else {
      if (figureImg) {
        const fig = document.createElement("img");
        fig.className = "source-figure";
        fig.title = title.textContent;
        fig.src = figureImg;
        dialog.append(fig);
      }
      if (hasInlineText) {
        const text = document.createElement("pre");
        text.textContent = inlineText;
        dialog.append(text);
      }
    }
    if (preview["next-offset"] != null && preview.uuid) {
      const nextBtn = document.createElement("button");
      nextBtn.type = "button";
      nextBtn.className = "source-next-chunk";
      nextBtn.textContent = "Next chunk";
      nextBtn.onclick = () => window.chat?.openSourceChunk?.(preview.uuid, preview.kind || "text", preview["next-offset"]);
      dialog.append(nextBtn);
    }
    if (downloadUrl) {
      const link = document.createElement("a");
      link.href = downloadUrl;
      link.download = preview.name || "attachment";
      link.rel = "noopener noreferrer";
      link.textContent = "Save copy";
      dialog.append(link);
    }
    const openExt = makeOpenExternalButton(preview);
    if (openExt) dialog.append(openExt);
    const close = document.createElement("button");
    close.type = "button";
    close.className = "source-close";
    close.textContent = "Close";
    close.title = "Close";
    close.setAttribute("aria-label", "Close");
    close.onclick = () => dialog.close();
    dialog.append(close);
    document.body.append(dialog);
    bindDialogBackdropClose(dialog);
    dialog.onclose = () => {
      if (downloadUrl) URL.revokeObjectURL(downloadUrl);
      if (previewUrl) URL.revokeObjectURL(previewUrl);
      dialog.remove();
      if (sourceDialog === dialog) sourceDialog = null;
      window.cordisHost?.syncControls?.();
    };
    dialog.showModal();
    dialog.focus?.({preventScroll: true});
    window.cordisHost?.syncControls?.();
    return preview;
  }

  async function searchThreads(params = {}, onEvent) {
    await ensureReady();
    const reqId = params["request-id"] || (crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + "-" + Math.random());
    if (typeof onEvent === "function") searchListeners.set(reqId, onEvent);
    try {
      return await apiJson("POST", "/v1/search/threads", {...params, "request-id": reqId}, {}, {timeoutMs: SEARCH_API_TIMEOUT_MS});
    } finally {
      searchListeners.delete(reqId);
    }
  }

  async function reloadPlugins(id) {
    await ensureReady();
    if (nativeCanReload && window.cordisNative?.reloadPlugins) {
      return await window.cordisNative.reloadPlugins(id ?? null);
    }
    return await apiJson("POST", "/v1/plugins/reload", id ? {id} : {});
  }

  async function cuPromptPermissions(rawOpts = {}) {
    await ensureReady();
    const opts = {};
    if (typeof rawOpts?.accessibility === "boolean") opts.accessibility = rawOpts.accessibility;
    const sr = rawOpts?.screen_recording ?? rawOpts?.["screen-recording"];
    if (typeof sr === "boolean") opts.screen_recording = sr;
    if (nativeCanReload && window.cordisNative?.cuPromptPermissions) {
      return await window.cordisNative.cuPromptPermissions(opts);
    }
    return await apiJson("POST", "/v1/computer-use/permissions/prompt", opts);
  }

  async function cuSetPolicy(updates = {}) {
    await ensureReady();
    const body = (updates && typeof updates === "object" && !Array.isArray(updates)) ? {...updates} : {};
    delete body.op;
    if (nativeCanReload && window.cordisNative?.cuSetPolicy) {
      return await window.cordisNative.cuSetPolicy(body);
    }
    return await apiJson("POST", "/v1/computer-use/policy", body);
  }

  async function authenticatedApiJson(method, path, body, extraHeaders = {}, opts = {}) {
    await ensureReady();
    return apiJson(method, path, body, extraHeaders, opts);
  }

  async function authenticatedApiBinary(method, path, bytes, extraHeaders = {}, opts = {}) {
    await ensureReady();
    const init = {
      method,
      headers: {"Content-Type": "application/octet-stream", ...extraHeaders},
      ...(bytes !== undefined && bytes !== null ? {body: bytes} : {})
    };
    return fetchJsonWithTimeout(path, init, {
      timeoutMs: opts.timeoutMs ?? DEFAULT_API_TIMEOUT_MS,
      signal: opts.signal,
      timeoutMessage: `Request timed out (${method} ${path})`
    });
  }

  async function downloadFile(uuidOrOpts, filenameArg) {
    await ensureReady();
    const isObj = uuidOrOpts && typeof uuidOrOpts === "object";
    if (isObj && isQuarantined(uuidOrOpts)) throw quarantineError(uuidOrOpts);
    const uuid = isObj ? uuidOrOpts.uuid : uuidOrOpts;
    const rawUrl = isObj
      ? (uuidOrOpts["content-url"] || uuidOrOpts.contentUrl || uuidOrOpts["download-url"] || uuidOrOpts.downloadUrl)
      : null;
    const filename = (isObj ? (uuidOrOpts.name || uuidOrOpts.filename) : filenameArg) || "download";
    if (!uuid && !rawUrl) throw new Error("Missing file identifier.");
    const path = rawUrl && typeof rawUrl === "string" && rawUrl.startsWith("/")
      ? rawUrl
      : `/v1/workspace/files/${encodeURIComponent(uuid)}/content`;
    const {signal, isTimeout, cleanup} = combineSignalWithTimeout(null, SOURCE_DOWNLOAD_TIMEOUT_MS);
    let blob;
    try {
      const resp = await authenticatedFetch(path, signal ? {signal} : {});
      if (!resp.ok) throw new Error(`Could not download ${filename} (HTTP ${resp.status})`);
      blob = await resp.blob();
    } catch (error) {
      if (isTimeout()) {
        const ex = new Error(`Timed out downloading ${filename}`);
        ex.reason = "timeout";
        throw ex;
      }
      throw error;
    } finally {
      cleanup();
    }
    const downloadBlob = typeof Blob === "function"
      ? new Blob([blob], {type: "application/octet-stream"})
      : blob.slice(0, blob.size, "application/octet-stream");
    const href = URL.createObjectURL(downloadBlob);
    const anchor = document.createElement("a");
    anchor.href = href;
    anchor.download = filename;
    anchor.rel = "noopener noreferrer";
    if (anchor.style) anchor.style.display = "none";
    document.body?.append?.(anchor);
    anchor.click?.();
    anchor.remove?.();
    const timer = setTimeout(() => URL.revokeObjectURL(href), 2000);
    if (typeof timer?.unref === "function") timer.unref();
    return true;
  }

  async function fetchBlob(path, opts = {}) {
    await ensureReady();
    if (typeof path !== "string" || !path.startsWith("/") || path.startsWith("//")) {
      throw new Error("Expected a relative API path.");
    }
    const {signal, isTimeout, cleanup} = combineSignalWithTimeout(opts.signal, opts.timeoutMs ?? SOURCE_DOWNLOAD_TIMEOUT_MS);
    try {
      const resp = await authenticatedFetch(path, signal ? {signal} : {});
      if (!resp.ok) {
        const ex = new Error(`HTTP ${resp.status}`);
        ex.status = resp.status;
        throw ex;
      }
      return await resp.blob();
    } catch (error) {
      if (isTimeout()) {
        const ex = new Error(`Timed out fetching ${path}`);
        ex.reason = "timeout";
        throw ex;
      }
      throw error;
    } finally {
      cleanup();
    }
  }

  async function uploadFiles(params, onEvent, opts = {}) {
    await ensureReady();
    return uploadCommandFiles(params, onEvent, opts);
  }

  window.cordisBrowser = {
    isBrowserMode: true,
    apiJson: authenticatedApiJson,
    apiBinary: authenticatedApiBinary,
    fetchBlob,
    downloadFile,
    uploadFile: uploadBrowserFile,
    uploadFiles,
    pickFiles,
    releaseFiles,
    openSource,
    closeSource,
    runTurn,
    cancelActive,
    searchThreads,
    reloadPlugins,
    cuPromptPermissions,
    cuSetPolicy,
    onEvent(listener) {
      if (typeof listener !== "function") return () => {};
      eventListeners.add(listener);
      return () => eventListeners.delete(listener);
    },
    getSelectedThreadId: () => selectedThreadId,
    setSelectedThreadId: id => { selectedThreadId = id ?? null; },
    canUseNativeDrop,
    isQuarantined
  };
})();
