// Shared preload bridge injected at document-start by both macOS WKWebView and Windows WebView2.
(() => {
  if (window !== window.top || window.cordisNative) return;
  const wkHandler = window.webkit?.messageHandlers?.cordisNative;
  const wv2 = window.chrome?.webview;
  const post = wkHandler
    ? (msg) => wkHandler.postMessage(msg)
    : wv2
      ? (msg) => wv2.postMessage(msg)
      : null;
  if (!post) return;

  const DEFAULT_INVOKE_TIMEOUT_MS = 15000;
  let acceptsFileDrop = false;
  let dragDepth = 0;
  let nextCallId = 0;
  const calls = new Map();

  function settleCall(id, fn) {
    const entry = calls.get(id);
    if (!entry) return false;
    calls.delete(id);
    if (entry.timer !== null) {
      clearTimeout(entry.timer);
      entry.timer = null;
    }
    fn(entry);
    return true;
  }

  function invoke(method, args = {}, onProgress, timeoutMs = 0) {
    return new Promise((resolve, reject) => {
      const id = ++nextCallId;
      let timer = null;
      if (timeoutMs > 0) {
        timer = setTimeout(() => {
          settleCall(id, (entry) => {
            const err = new Error(`Native bridge call timed out (${method})`);
            err.reason = "timeout";
            entry.reject(err);
          });
        }, timeoutMs);
        if (typeof timer?.unref === "function") timer.unref();
      }
      calls.set(id, {resolve, reject, onProgress, timer});
      try {
        post({id, method, args});
      } catch (error) {
        settleCall(id, (entry) => entry.reject(error));
      }
    });
  }

  function deliver(frame) {
    if (!frame || typeof frame !== "object") return;
    if (frame.push) {
      if (frame.push === "fileDrag") window.chat?.fileDrag?.(Boolean(frame.active));
      else if (frame.push === "addDroppedFiles") window.chat?.addDroppedFiles?.(frame.files || []);
      else if (frame.push === "disconnect") {
        const message = frame.message || "Disconnected from native host.";
        for (const id of Array.from(calls.keys())) {
          settleCall(id, (entry) => {
            const err = new Error(message);
            err.reason = "disconnected";
            entry.reject(err);
          });
        }
        window.chat?.disconnect?.(frame.message);
      }
      else if (frame.push === "reloadPlugins") window.chat?.reloadPlugins?.();
      return;
    }
    const entry = calls.get(frame.id);
    if (!entry) return;
    if (frame.event) {
      entry.onProgress?.(frame.event);
      return;
    }
    settleCall(frame.id, (settled) => {
      if (frame.error) {
        const err = new Error(frame.error.message || "Native bridge error");
        Object.assign(err, frame.error);
        settled.reject(err);
      } else {
        settled.resolve(frame.result);
      }
    });
  }

  window.__cordisNativeDeliver = deliver;
  if (wv2?.addEventListener) {
    wv2.addEventListener("message", (event) => deliver(event.data));
  }

  window.cordisNative = Object.freeze({
    bootstrap() { return invoke("bootstrap", {}, undefined, DEFAULT_INVOKE_TIMEOUT_MS); },
    pickFiles() { return invoke("pickFiles"); },
    releaseFiles(tokens) {
      return invoke("releaseFiles", {tokens: Array.isArray(tokens) ? tokens : []}, undefined, DEFAULT_INVOKE_TIMEOUT_MS);
    },
    clearFiles() { return invoke("clearFiles", {}, undefined, DEFAULT_INVOKE_TIMEOUT_MS); },
    setDropEnabled(enabled) {
      acceptsFileDrop = Boolean(enabled);
      post({id: 0, method: "setDropEnabled", args: {enabled: acceptsFileDrop}});
    },
    stageToken(token, meta, onProgress) {
      return invoke("stageToken", {token, index: meta?.index || 1, count: meta?.count || 1}, onProgress);
    },
    cancelStage() {
      post({id: 0, method: "cancelStage", args: {}});
    },
    setPresentation(presentation) {
      post({id: 0, method: "setPresentation", args: {presentation: presentation || {}}});
    },
    setTheme(theme) {
      post({id: 0, method: "setTheme", args: {theme: theme || {}}});
    },
    reloadPlugins(id) { return invoke("reloadPlugins", id ? {id} : {}, undefined, DEFAULT_INVOKE_TIMEOUT_MS); },
    cuPromptPermissions(options) {
      const body = {};
      if (options && typeof options === "object") {
        if (typeof options.accessibility === "boolean") body.accessibility = options.accessibility;
        const sr = options.screen_recording ?? options["screen-recording"];
        if (typeof sr === "boolean") body.screen_recording = sr;
      }
      return invoke("cuPromptPermissions", {options: body}, undefined, DEFAULT_INVOKE_TIMEOUT_MS);
    },
    cuSetPolicy(updates) {
      const body = (updates && typeof updates === "object" && !Array.isArray(updates)) ? {...updates} : {};
      delete body.op;
      return invoke("cuSetPolicy", {updates: body}, undefined, DEFAULT_INVOKE_TIMEOUT_MS);
    },
    openExternalFile(file) {
      const contentUrl = String(file?.contentUrl || file?.["content-url"] || "");
      const name = String(file?.name || "attachment");
      const open = file?.open !== false;
      // Save dialog blocks on user interaction (like pickFiles), so omit DEFAULT_INVOKE_TIMEOUT_MS.
      return invoke("openExternalFile", {contentUrl, name, open});
    },
    openExternal(url) {
      return invoke("openExternal", {url: String(url || "")}, undefined, DEFAULT_INVOKE_TIMEOUT_MS);
    },
    microphoneStatus() { return invoke("microphoneStatus", {}, undefined, DEFAULT_INVOKE_TIMEOUT_MS); },
    openMicrophoneSettings() { return invoke("openMicrophoneSettings", {}, undefined, DEFAULT_INVOKE_TIMEOUT_MS); }
  });

  // WebView2 file-drop interception (macOS WKWebView handles AppKit file drops natively).
  if (wv2) {
    const isFileDrag = (event) => Array.from(event.dataTransfer?.types || []).includes("Files");
    window.addEventListener("dragenter", (event) => {
      if (!isFileDrag(event)) return;
      event.preventDefault();
      if (!acceptsFileDrop) return;
      if (++dragDepth === 1) window.chat?.fileDrag?.(true);
    }, true);
    window.addEventListener("dragover", (event) => {
      if (!isFileDrag(event)) return;
      event.preventDefault();
      if (event.dataTransfer) {
        event.dataTransfer.dropEffect = acceptsFileDrop ? "copy" : "none";
      }
    }, true);
    window.addEventListener("dragleave", (event) => {
      if (!isFileDrag(event)) return;
      if (dragDepth > 0 && --dragDepth === 0) window.chat?.fileDrag?.(false);
    }, true);
    window.addEventListener("drop", (event) => {
      if (!isFileDrag(event)) return;
      event.preventDefault();
      dragDepth = 0;
      window.chat?.fileDrag?.(false);
      if (!acceptsFileDrop) return;
      if (wv2.postMessageWithAdditionalObjects) {
        event.stopImmediatePropagation();
        const files = Array.from(event.dataTransfer?.files || []);
        if (!files.length) return;
        wv2.postMessageWithAdditionalObjects({id: 0, method: "droppedFiles", args: {}}, files);
      } else {
        window.cordisHost?.notice?.(
          "Drag-and-drop requires Microsoft Edge WebView2 Runtime 126 or newer. Use Attach (Ctrl+O) instead.",
          "error"
        );
      }
    }, true);
  }
})();
