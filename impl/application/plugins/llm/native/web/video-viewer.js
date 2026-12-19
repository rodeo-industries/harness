(() => {
  const SPEAKER_COLORS = ["#1d4ed8", "#047857", "#9a3412", "#6d28d9", "#b91c1c", "#0e7490", "#a21caf", "#3f6212"];
  const MAX_BACKOFF_MS = 30000;
  const BASE_POLL_MS = 2000;
  const IDLE_POLL_MS = 15000;
  const SEARCH_DEBOUNCE_MS = 120;

  const params = new URLSearchParams(window.location.search);
  const uuid = params.get("uuid") || "";
  const initialTimeMs = Math.max(0, Number(params.get("t")) || 0);
  const viewerGrant = new URLSearchParams(location.hash.slice(1)).get("viewer");
  history.replaceState(null, "", location.pathname + location.search);

  const video = document.getElementById("video");
  const scrubber = document.getElementById("scrubber");
  const diarTrack = document.getElementById("diarization-track");
  const timecodeEl = document.getElementById("timecode");
  const btnPlay = document.getElementById("btn-play");
  const btnBack = document.getElementById("btn-back");
  const btnFwd = document.getElementById("btn-fwd");
  const speedSelect = document.getElementById("speed");
  const statusBanner = document.getElementById("status-banner");
  const statusLabel = document.getElementById("status-label");
  const progressFill = document.getElementById("progress-fill");
  const btnDownload = document.getElementById("btn-download-models");
  const btnRetry = document.getElementById("btn-retry");
  const btnCancel = document.getElementById("btn-cancel");
  const btnClose = document.getElementById("btn-close");
  const searchInput = document.getElementById("search-input");
  const speakerFilter = document.getElementById("speaker-filter");
  const btnFollow = document.getElementById("btn-follow");
  const transcriptList = document.getElementById("transcript-list");

  const state = {
    status: null,
    speakers: new Map(),
    segments: [],
    fileVersion: null,
    transcriptRevision: null,
    hasTranscript: false,
    cues: [],
    activeCue: null,
    followTranscript: true,
    activeCueSeq: -1,
    seeking: false,
    streamKind: null,
    streamVersion: null,
    streamPending: false,
    streamExpiry: 0,
    expiryRetries: 0,
    quarantined: false,
    persistentError: null,
    consecutiveErrors: 0,
    programmaticScroll: false,
    programmaticScrollUntil: 0
  };

  let pollTimer = null;
  let searchDebounceTimer = null;
  let scrubRafId = null;
  let pendingScrubMs = null;
  let programmaticScrollTimer = null;
  let pendingLoadedMetadataHandler = null;

  function isQuarantined(obj) {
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
      : "This media file is quarantined and cannot be viewed.";
  }

  function clearLoadedMetadataListener() {
    if (pendingLoadedMetadataHandler) {
      video.removeEventListener?.("loadedmetadata", pendingLoadedMetadataHandler);
      pendingLoadedMetadataHandler = null;
    }
  }

  function lockQuarantined(message) {
    state.quarantined = true;
    clearLoadedMetadataListener();
    clearTimeout(pollTimer);
    pollTimer = null;
    try { video.pause?.(); } catch {}
    try { video.removeAttribute?.("src"); } catch {}
    try { video.src = ""; } catch {}
    try { video.load?.(); } catch {}
    showError(new Error(message || "This media file is quarantined and cannot be viewed."), "quarantined");
  }

  function applyTheme() {
    const root = document.documentElement;
    if (!root) return;
    const themeProps = [
      "--bg", "--bg-subtle", "--fg", "--fg-muted", "--border", "--accent", "--accent-fg", "--accent-soft", "--focus", "--font-family",
      "--paper", "--surface", "--surface-2", "--line", "--line-soft", "--ink", "--ink-2", "--muted", "--faint",
      "--btn", "--on-btn", "--focus-soft", "--paper-shadow", "--shadow-lg", "--sans", "--mono"
    ];
    try {
      const hostParent = window.parent || (typeof parent !== "undefined" ? parent : null);
      const hostRoot = hostParent && hostParent !== window ? hostParent.document?.documentElement : null;
      if (!hostRoot || typeof getComputedStyle !== "function") throw new Error("standalone");
      const hs = getComputedStyle(hostRoot);
      root.setAttribute("data-theme-source", "host");
      const read = name => hs.getPropertyValue(name).trim();
      const paper = read("--paper");
      const ink = read("--ink");
      const muted = read("--muted");
      const accent = read("--accent");
      const rule = read("--rule");
      const tint = read("--tint");
      const surfaceSubtle = read("--surface-subtle");
      const focus = read("--focus");
      const onButton = read("--on-button");
      const fontFamily = read("font-family") || hs.fontFamily || "";
      const colorScheme = read("color-scheme") || hs.colorScheme || "";

      const setOrClear = (prop, value) => {
        if (value) root.style.setProperty(prop, value);
        else root.style.removeProperty(prop);
      };

      setOrClear("--bg", paper);
      setOrClear("--fg", ink);
      setOrClear("--fg-muted", muted);
      setOrClear("--accent", accent);
      setOrClear("--border", rule);
      setOrClear("--bg-subtle", surfaceSubtle || tint);
      setOrClear("--accent-fg", onButton || (accent ? "#ffffff" : ""));
      setOrClear("--focus", focus || accent);
      setOrClear("--accent-soft", accent ? `color-mix(in srgb, ${accent} 14%, transparent)` : "");
      setOrClear("--font-family", fontFamily);

      setOrClear("--paper", paper);
      setOrClear("--surface", read("--surface") || tint);
      setOrClear("--surface-2", read("--surface-2") || surfaceSubtle);
      setOrClear("--line", read("--line") || rule);
      setOrClear("--line-soft", read("--line-soft") || rule);
      setOrClear("--ink", ink);
      setOrClear("--ink-2", read("--ink-2") || read("--ink-secondary") || ink);
      setOrClear("--muted", muted);
      setOrClear("--faint", read("--faint") || muted);
      setOrClear("--btn", read("--btn") || accent);
      setOrClear("--on-btn", read("--on-btn") || onButton || (accent ? "#ffffff" : ""));
      setOrClear("--focus-soft", read("--focus-soft"));
      setOrClear("--paper-shadow", read("--paper-shadow"));
      setOrClear("--shadow-lg", read("--shadow-lg") || read("--dialog-shadow"));
      setOrClear("--sans", read("--sans") || fontFamily);
      setOrClear("--mono", read("--mono"));

      root.style.colorScheme = colorScheme || "";
    } catch {
      root.setAttribute("data-theme-source", "standalone");
      for (const prop of themeProps) root.style.removeProperty(prop);
      root.style.colorScheme = "";
    }
  }

  applyTheme();
  const colorSchemeQuery = window.matchMedia?.("(prefers-color-scheme: dark)");
  colorSchemeQuery?.addEventListener?.("change", applyTheme);
  window.addEventListener?.("focus", applyTheme);

  function closeViewer() {
    try {
      const hostParent = window.parent || (typeof parent !== "undefined" ? parent : null);
      const dlg = hostParent?.document?.querySelector?.("dialog.video-dialog");
      if (dlg && typeof dlg.close === "function") {
        dlg.close();
        return true;
      }
    } catch {}
    try {
      window.close?.();
    } catch {}
    return false;
  }

  function formatMs(ms) {
    const clamped = Math.max(0, Math.round(ms || 0));
    const h = Math.floor(clamped / 3600000);
    const m = Math.floor((clamped % 3600000) / 60000);
    const s = Math.floor((clamped % 60000) / 1000);
    const rem = clamped % 1000;
    const pad = (n, w = 2) => String(n).padStart(w, "0");
    return `${pad(h)}:${pad(m)}:${pad(s)}.${pad(rem, 3)}`;
  }

  function getDurationMs() {
    return (Number.isFinite(video.duration) ? video.duration * 1000 : state.status?.duration_ms) || 0;
  }

  function syncScrubberRange(durMs) {
    if (durMs > 0) {
      const maxMs = String(Math.max(1, Math.round(durMs)));
      if (scrubber.max !== maxMs) scrubber.max = maxMs;
      if (scrubber.step !== "1") scrubber.step = "1";
    } else {
      scrubber.max = "1000";
      scrubber.step = "0.1";
    }
  }

  async function api(path, opts = {}) {
    const headers = {"Content-Type": "application/json", ...(opts.headers || {})};
    if (viewerGrant) headers["X-Cordis-Viewer"] = viewerGrant;
    const res = await fetch(path, {...opts, headers, credentials: "omit", redirect: "error"});
    if (!res.ok) {
      const error = await res.json().catch(() => ({}));
      const ex = new Error(error.error?.message || error.message || `HTTP ${res.status}`);
      ex.status = res.status;
      ex.reason = error.error?.reason || error.reason || (error.error?.code === "quarantined" ? "quarantined" : undefined);
      ex.quarantined = Boolean(
        error.quarantined
        || error.error?.quarantined
        || ex.reason === "quarantined"
        || isQuarantined(error)
        || isQuarantined(error.error)
      );
      throw ex;
    }
    return res.json();
  }

  function showError(error, kind = "network") {
    const message = error?.message || String(error || "An unexpected error occurred.");
    state.persistentError = {message, kind};
    statusBanner.classList.remove("hidden");
    statusBanner.classList.add("is-error");
    statusLabel.textContent = message;
    btnDownload.classList.add("hidden");
    btnCancel.classList.add("hidden");
    btnRetry.classList.toggle("hidden", kind === "missing-grant" || kind === "quarantined");
    btnClose.classList.remove("hidden");
  }

  function clearError() {
    state.persistentError = null;
    statusBanner.classList.remove("is-error");
  }

  function playbackVersion(useProxy) {
    const st = state.status;
    return useProxy ? `${st?.file_version}/${st?.proxy_generation}` : st?.file_version;
  }

  async function attachVideoStream(useProxy, renew = false) {
    if (state.quarantined || isQuarantined(state.status)) {
      lockQuarantined(quarantineMessage(state.status));
      return;
    }
    const kind = useProxy ? "proxy" : "original";
    const version = playbackVersion(useProxy);
    if (state.streamPending || (!renew && state.streamKind === kind && state.streamVersion === version)) return;
    state.streamPending = true;
    try {
      const tok = await api(`/v1/attachments/${encodeURIComponent(uuid)}/media-token`, {
        method: "POST", body: JSON.stringify({proxy: useProxy})
      });
      if (state.quarantined || isQuarantined(tok)) {
        lockQuarantined(quarantineMessage(tok));
        return;
      }
      if (version !== playbackVersion(useProxy)) return;
      const prevTime = state.streamKind ? video.currentTime : initialTimeMs / 1000;
      const resume = !video.paused;
      state.streamKind = kind;
      state.streamVersion = version;
      state.streamExpiry = Date.parse(tok["expires-at"]);
      clearLoadedMetadataListener();
      const onLoadedMetadata = () => {
        if (pendingLoadedMetadataHandler === onLoadedMetadata) {
          pendingLoadedMetadataHandler = null;
        }
        if (state.quarantined) return;
        state.expiryRetries = 0;
        if (prevTime > 0 && Number.isFinite(video.duration)) video.currentTime = Math.min(prevTime, video.duration);
        video.playbackRate = Number(speedSelect.value);
        updateTimecode();
        renderDiarizationTrack();
        if (resume) video.play().catch(err => showError(err, "playback"));
      };
      pendingLoadedMetadataHandler = onLoadedMetadata;
      video.addEventListener("loadedmetadata", onLoadedMetadata, {once: true});
      video.src = tok.url;
    } catch (err) {
      if (isQuarantined(err) || err?.quarantined || err?.reason === "quarantined") {
        lockQuarantined(err.message);
        return;
      }
      throw err;
    } finally {
      state.streamPending = false;
    }
  }

  video.addEventListener("error", () => {
    if (state.quarantined) return;
    if (Date.now() >= state.streamExpiry && state.streamKind && state.expiryRetries < 1) {
      state.expiryRetries += 1;
      attachVideoStream(state.streamKind === "proxy", true).catch(err => showError(err, "playback"));
    } else {
      showError(new Error("This video could not be played."), "playback");
    }
  });

  function updateTimecode() {
    const curMs = (video.currentTime || 0) * 1000;
    const durMs = getDurationMs();
    syncScrubberRange(durMs);
    timecodeEl.textContent = `${formatMs(curMs)} / ${formatMs(durMs)}`;
    if (!state.seeking && durMs > 0) {
      scrubber.value = String(Math.min(Math.round(durMs), Math.max(0, Math.round(curMs))));
    }
  }

  function renderStatus(st) {
    state.status = st;
    if (!st) return;
    if (isQuarantined(st)) {
      lockQuarantined(quarantineMessage(st));
      return;
    }
    syncScrubberRange(getDurationMs());

    if (!state.persistentError) {
      const isFailureState = ["FAILED", "CANCELLED"].includes(st.state);
      const active = st.diarization_status === "degraded" || !["READY", "NO_AUDIO", "EMPTY_TRANSCRIPT"].includes(st.state);
      statusBanner.classList.toggle("hidden", !active);
      statusBanner.classList.toggle("is-error", isFailureState);
      const labels = {
        READY: "Speaker identification was unavailable. The transcript uses a single speaker.",
        ATTACHED: "Queued for transcription…",
        PROBING: "Inspecting video streams…",
        TRANSCODING_PROXY: "Creating browser-playable video proxy…",
        WAITING_FOR_MODEL: "Preparing local STT & diarization models…",
        BLOCKED_NO_MODEL: st.model_state?.error || "Local transcription models need to be downloaded.",
        EXTRACTING_AUDIO: "Extracting 16 kHz audio track…",
        VAD_SEGMENTING: "Detecting speech segments…",
        TRANSCRIBING: `Transcribing audio (${st.backend || "local"})…`,
        DIARIZING: "Identifying speakers…",
        ALIGNING: "Aligning words and speakers…",
        CANCELLED: "Transcription cancelled.",
        FAILED: `Transcription failed: ${st.error?.message || "Unknown error"}`
      };
      statusLabel.textContent = labels[st.state] || st.state;
      progressFill.style.width = `${Math.round((st.progress || 0) * 100)}%`;

      btnDownload.classList.toggle("hidden", st.state !== "BLOCKED_NO_MODEL");
      btnRetry.classList.toggle("hidden", !isFailureState);
      btnClose.classList.toggle("hidden", !isFailureState);
      btnCancel.classList.toggle("hidden", ["FAILED", "CANCELLED", "READY", "NO_AUDIO", "EMPTY_TRANSCRIPT"].includes(st.state));
    }

    if ((st.playable_direct || st.has_proxy || st.state === "FAILED") && state.persistentError?.kind !== "playback") {
      attachVideoStream(!st.playable_direct && st.has_proxy).catch(err => showError(err, "playback"));
    }
  }

  function renderSpeakerFilter() {
    const prev = speakerFilter.value;
    speakerFilter.innerHTML = '<option value="">All speakers</option>';
    for (const [id, sp] of state.speakers.entries()) {
      const opt = document.createElement("option");
      opt.value = id;
      opt.textContent = sp.display_name;
      speakerFilter.appendChild(opt);
    }
    speakerFilter.value = prev;
  }

  function renderDiarizationTrack() {
    diarTrack.innerHTML = "";
    const durMs = getDurationMs();
    if (durMs <= 0) return;
    for (const seg of state.segments) {
      const sp = state.speakers.get(seg.speaker_id) || {color_index: 0};
      const band = document.createElement("div");
      band.className = "diarization-band";
      band.style.left = `${(seg.start_ms / durMs) * 100}%`;
      band.style.width = `${Math.max(0.3, ((seg.end_ms - seg.start_ms) / durMs) * 100)}%`;
      band.style.background = SPEAKER_COLORS[sp.color_index % SPEAKER_COLORS.length];
      diarTrack.appendChild(band);
    }
  }

  (() => {
    const renameDlg = document.getElementById("rename-speaker");
    if (!renameDlg?.addEventListener) return;
    let downOnBackdrop = false;
    renameDlg.addEventListener("pointerdown", e => { downOnBackdrop = e.target === renameDlg; });
    renameDlg.addEventListener("click", e => {
      if (e.target === renameDlg && downOnBackdrop) renameDlg.close("cancel");
      downOnBackdrop = false;
    });
  })();

  async function renameSpeakerPrompt(speakerId) {
    const revision = state.transcriptRevision;
    const sp = state.speakers.get(speakerId);
    const dialog = document.getElementById("rename-speaker");
    if (!dialog || dialog.open) return;
    const input = document.getElementById("speaker-name");
    input.value = sp?.display_name || speakerId;
    dialog.returnValue = "";
    dialog.showModal();
    input.select();
    const saved = await new Promise(resolve => dialog.addEventListener("close",
      () => resolve(dialog.returnValue === "save"), {once: true}));
    const next = input.value.trim();
    if (!saved || !next) return;
    try {
      await api(`/v1/media/${encodeURIComponent(uuid)}/speakers`, {
        method: "PATCH",
        body: JSON.stringify({transcript_revision: revision, speakers: {[speakerId]: next}})
      });
    } finally {
      if (refreshPromise) await refreshPromise;
      state.hasTranscript = false;
      await refreshAll();
    }
  }

  function matchesFilter(seg, q, spFilter) {
    if (spFilter && seg.speaker_id !== spFilter) return false;
    if (q && !String(seg.text || "").toLowerCase().includes(q)) return false;
    return true;
  }

  function createCueElement(seg) {
    const sp = state.speakers.get(seg.speaker_id) || {display_name: seg.speaker_id, color_index: 0};
    const cue = document.createElement("div");
    cue.className = `cue${seg.is_partial ? " partial" : ""}`;
    cue.tabIndex = 0;
    cue.dataset.seq = String(seg.seq);
    cue.dataset.startMs = String(seg.start_ms);
    cue.dataset.endMs = String(seg.end_ms);

    const header = document.createElement("div");
    header.className = "cue-header";

    const chip = document.createElement("button");
    chip.type = "button";
    chip.className = "speaker-chip";
    chip.dataset.speakerId = seg.speaker_id;
    chip.style.background = SPEAKER_COLORS[sp.color_index % SPEAKER_COLORS.length];
    chip.textContent = sp.display_name;
    chip.disabled = Boolean(seg.is_partial);
    chip.title = seg.is_partial ? "Transcription in progress" : "Click to rename speaker";

    const ts = document.createElement("span");
    ts.className = "cue-time";
    ts.textContent = formatMs(seg.start_ms);

    header.append(chip, ts);

    const textEl = document.createElement("div");
    textEl.className = "cue-text";
    if (Array.isArray(seg.words) && seg.words.length > 0) {
      seg.words.forEach((w, idx) => {
        const span = document.createElement("span");
        span.className = "word";
        span.dataset.startMs = String(w.start_ms);
        span.dataset.endMs = String(w.end_ms);
        span.textContent = (idx > 0 && !/^[,.;:!?)\]}]/.test(w.text) ? " " : "") + w.text;
        textEl.appendChild(span);
      });
    } else {
      textEl.textContent = seg.text;
    }

    cue.append(header, textEl);
    return cue;
  }

  function emptyStateMessage() {
    if (state.status?.state === "NO_AUDIO") return "This video has no audio track.";
    if (state.status?.state === "EMPTY_TRANSCRIPT") return "No speech was detected in this video.";
    return "Transcript will appear here as audio is processed.";
  }

  function renderEmptyState() {
    const empty = document.createElement("div");
    empty.className = "empty-state";
    empty.textContent = emptyStateMessage();
    transcriptList.replaceChildren(empty);
  }

  function markProgrammaticScroll(durationMs = 650) {
    state.programmaticScroll = true;
    state.programmaticScrollUntil = Date.now() + durationMs;
    clearTimeout(programmaticScrollTimer);
    programmaticScrollTimer = setTimeout(() => {
      state.programmaticScroll = false;
    }, durationMs);
  }

  function restoreScrollTop(prevScrollTop) {
    if (prevScrollTop > 0 && transcriptList.scrollTop !== prevScrollTop) {
      markProgrammaticScroll(120);
      transcriptList.scrollTop = prevScrollTop;
    }
  }

  function renderTranscript() {
    const prevScrollTop = transcriptList.scrollTop;
    const q = searchInput.value.trim().toLowerCase();
    const spFilter = speakerFilter.value;
    const list = state.segments;
    state.cues = [];
    state.activeCue = null;

    if (list.length === 0) {
      renderEmptyState();
      return;
    }

    const frag = typeof document.createDocumentFragment === "function" ? document.createDocumentFragment() : null;
    const target = frag || transcriptList;
    if (!frag) transcriptList.replaceChildren();

    for (const seg of list) {
      if (!matchesFilter(seg, q, spFilter)) continue;
      const cue = createCueElement(seg);
      target.appendChild(cue);
      state.cues.push(cue);
    }
    if (frag) transcriptList.replaceChildren(frag);
    restoreScrollTop(prevScrollTop);
    syncActiveCue();
  }

  function mergeTranscriptSegments(incoming) {
    if (!incoming.length) return;
    const seqIndex = new Map();
    state.segments.forEach((seg, idx) => seqIndex.set(seg.seq, idx));
    for (const seg of incoming) {
      if (seqIndex.has(seg.seq)) {
        state.segments[seqIndex.get(seg.seq)] = seg;
      } else {
        seqIndex.set(seg.seq, state.segments.length);
        state.segments.push(seg);
      }
    }

    const prevScrollTop = transcriptList.scrollTop;
    const q = searchInput.value.trim().toLowerCase();
    const spFilter = speakerFilter.value;

    const emptyEl = transcriptList.querySelector?.(".empty-state");
    if (emptyEl) emptyEl.remove();

    const cueIndex = new Map();
    state.cues.forEach((cueEl, idx) => cueIndex.set(Number(cueEl.dataset.seq), idx));

    for (const seg of incoming) {
      const visible = matchesFilter(seg, q, spFilter);
      if (cueIndex.has(seg.seq)) {
        const idx = cueIndex.get(seg.seq);
        const existingCue = state.cues[idx];
        const wasActive = state.activeCue === existingCue;
        if (visible) {
          const newCue = createCueElement(seg);
          if (wasActive) {
            newCue.classList.add("active");
            state.activeCue = newCue;
          }
          existingCue.replaceWith(newCue);
          state.cues[idx] = newCue;
        } else {
          existingCue.remove();
          state.cues.splice(idx, 1);
          if (wasActive) state.activeCue = null;
          cueIndex.clear();
          state.cues.forEach((c, i) => cueIndex.set(Number(c.dataset.seq), i));
        }
      } else if (visible) {
        const newCue = createCueElement(seg);
        transcriptList.appendChild(newCue);
        cueIndex.set(seg.seq, state.cues.length);
        state.cues.push(newCue);
      }
    }

    if (state.segments.length === 0) {
      renderEmptyState();
      return;
    }

    restoreScrollTop(prevScrollTop);
    syncActiveCue();
  }

  function seekToMs(ms) {
    if (Number.isFinite(video.duration)) {
      video.currentTime = Math.max(0, Math.min(video.duration, ms / 1000));
    } else {
      video.currentTime = Math.max(0, ms / 1000);
    }
    updateTimecode();
    syncActiveCue();
  }

  function syncActiveCue() {
    const curMs = (video.currentTime || 0) * 1000;
    let lo = 0, hi = state.cues.length;
    while (lo < hi) {
      const mid = Math.floor((lo + hi) / 2);
      if (+state.cues[mid].dataset.startMs <= curMs) lo = mid + 1;
      else hi = mid;
    }
    const cue = state.cues[lo - 1];
    const activeEl = cue && curMs < +cue.dataset.endMs ? cue : null;
    if (state.activeCue !== activeEl) {
      state.activeCue?.classList.remove("active");
      state.activeCue?.querySelectorAll(".active-word").forEach(w => w.classList.remove("active-word"));
      activeEl?.classList.add("active");
      state.activeCue = activeEl;
    }
    activeEl?.querySelectorAll(".word").forEach(w =>
      w.classList.toggle("active-word", curMs >= +w.dataset.startMs && curMs < +w.dataset.endMs));
    if (activeEl && state.followTranscript) {
      const seq = Number(activeEl.dataset.seq);
      if (seq !== state.activeCueSeq) {
        state.activeCueSeq = seq;
        markProgrammaticScroll(650);
        activeEl.scrollIntoView({block: "nearest", behavior: "smooth"});
      }
    }
  }

  let refreshPromise;
  function refreshAll() {
    return refreshPromise ||= refresh().finally(() => { refreshPromise = null; });
  }

  async function fetchPages(path, initialAfterSeq, expectedVersion, expectedRevision) {
    const firstUrl = initialAfterSeq != null ? `${path}?after_seq=${initialAfterSeq}` : path;
    const first = await api(firstUrl);
    if (expectedVersion !== undefined &&
        (first.status?.file_version !== expectedVersion || first.status?.transcript_revision !== expectedRevision)) {
      return {aborted: true};
    }
    const segments = [...(first.segments || [])];
    let after = first.next_after_seq;
    while (after != null) {
      const page = await api(`${path}?after_seq=${after}`);
      if (page.status && first.status &&
          (page.status.state !== first.status.state ||
           page.status.file_version !== first.status.file_version ||
           page.status.transcript_revision !== first.status.transcript_revision)) {
        return {aborted: true};
      }
      segments.push(...(page.segments || []));
      after = page.next_after_seq;
    }
    return {aborted: false, first, segments};
  }

  async function refresh() {
    if (!viewerGrant) {
      showError(new Error("Missing viewer access grant. Reopen the video from its thread or case."), "missing-grant");
      return;
    }
    if (!uuid) {
      showError(new Error("Missing video identifier. Reopen the video from its thread or case."), "missing-grant");
      return;
    }
    try {
      const st = await api(`/v1/media/${encodeURIComponent(uuid)}/status`);
      const previous = state.status;
      renderStatus(st);
      if (state.quarantined) return;

      const restarted = ["FAILED", "CANCELLED"].includes(previous?.state) && !["FAILED", "CANCELLED"].includes(st.state);
      const canIncremental =
        state.hasTranscript &&
        !restarted &&
        state.fileVersion === st.file_version &&
        state.transcriptRevision === st.transcript_revision;

      if (canIncremental && previous && previous.updated_at === st.updated_at && previous.state === st.state) {
        state.consecutiveErrors = 0;
        return;
      }

      const path = `/v1/media/${encodeURIComponent(uuid)}/transcript`;
      if (canIncremental && state.segments.length > 0) {
        const lastSeq = state.segments.at(-1).seq;
        const inc = await fetchPages(path, lastSeq, st.file_version, st.transcript_revision);
        if (inc.aborted) {
          state.hasTranscript = false;
          state.consecutiveErrors = 0;
          return;
        }
        if (Array.isArray(inc.first.speakers) && inc.first.speakers.length > 0) {
          state.speakers.clear();
          for (const sp of inc.first.speakers) state.speakers.set(sp.speaker_id, sp);
          renderSpeakerFilter();
        }
        if (inc.first.status) renderStatus(inc.first.status);
        if (state.quarantined) return;
        mergeTranscriptSegments(inc.segments);
        if (inc.segments.length > 0) renderDiarizationTrack();
        state.consecutiveErrors = 0;
        return;
      }

      const full = await fetchPages(path, null);
      if (full.aborted) {
        state.hasTranscript = false;
        state.consecutiveErrors = 0;
        return;
      }
      const tr = full.first;
      state.speakers.clear();
      for (const sp of tr.speakers || []) state.speakers.set(sp.speaker_id, sp);
      state.segments = full.segments;
      state.fileVersion = tr.status?.file_version ?? st.file_version;
      state.transcriptRevision = tr.status?.transcript_revision ?? st.transcript_revision;
      state.hasTranscript = true;
      state.consecutiveErrors = 0;
      if (tr.status) renderStatus(tr.status);
      if (state.quarantined) return;
      renderSpeakerFilter();
      renderDiarizationTrack();
      renderTranscript();
    } catch (err) {
      state.consecutiveErrors += 1;
      const quarantinedErr = state.quarantined || isQuarantined(err) || err?.quarantined || err?.reason === "quarantined";
      if (quarantinedErr) {
        lockQuarantined(err?.message);
        return;
      }
      const noFallback = err?.status === 401 || err?.status === 403 || err?.status === 404;
      showError(err);
      if (!noFallback && !state.streamKind) {
        attachVideoStream(false).catch(e => showError(e, "playback"));
      }
    }
  }

  btnPlay.addEventListener("click", () => {
    if (video.paused) video.play().catch(err => showError(err, "playback"));
    else video.pause();
  });
  video.addEventListener("play", () => { btnPlay.textContent = "Pause"; });
  video.addEventListener("pause", () => { btnPlay.textContent = "Play"; });
  video.addEventListener("timeupdate", () => { updateTimecode(); syncActiveCue(); });

  btnBack.addEventListener("click", () => seekToMs((video.currentTime - 5) * 1000));
  btnFwd.addEventListener("click", () => seekToMs((video.currentTime + 5) * 1000));
  speedSelect.addEventListener("change", () => { video.playbackRate = Number(speedSelect.value) || 1; });

  function flushScrubSeek() {
    scrubRafId = null;
    if (pendingScrubMs == null) return;
    const ms = pendingScrubMs;
    pendingScrubMs = null;
    seekToMs(ms);
  }

  function scrubValueToMs(durMs) {
    const maxVal = Number(scrubber.max) || 1000;
    const raw = Number(scrubber.value) || 0;
    if (Math.abs(maxVal - Math.round(durMs)) <= 1) {
      return Math.max(0, Math.min(durMs, raw));
    }
    return Math.max(0, Math.min(durMs, (raw / maxVal) * durMs));
  }

  scrubber.addEventListener("input", () => {
    state.seeking = true;
    const durMs = getDurationMs();
    if (durMs <= 0) return;
    const ms = scrubValueToMs(durMs);
    pendingScrubMs = ms;
    timecodeEl.textContent = `${formatMs(ms)} / ${formatMs(durMs)}`;
    if (scrubRafId == null) {
      const raf = typeof requestAnimationFrame === "function"
        ? requestAnimationFrame
        : (fn => setTimeout(fn, 16));
      scrubRafId = raf(flushScrubSeek);
    }
  });

  scrubber.addEventListener("change", () => {
    state.seeking = false;
    if (scrubRafId != null) {
      const cancelRaf = typeof cancelAnimationFrame === "function"
        ? cancelAnimationFrame
        : clearTimeout;
      cancelRaf(scrubRafId);
      scrubRafId = null;
    }
    if (pendingScrubMs != null) {
      const ms = pendingScrubMs;
      pendingScrubMs = null;
      seekToMs(ms);
    } else {
      const durMs = getDurationMs();
      if (durMs > 0) seekToMs(scrubValueToMs(durMs));
    }
  });

  function disableFollow() {
    if (!state.followTranscript) return;
    state.followTranscript = false;
    btnFollow.classList.remove("hidden");
  }

  function cancelProgrammaticScrollGuard() {
    state.programmaticScroll = false;
    state.programmaticScrollUntil = 0;
    clearTimeout(programmaticScrollTimer);
  }

  transcriptList.addEventListener("wheel", () => {
    cancelProgrammaticScrollGuard();
    disableFollow();
  }, {passive: true});

  transcriptList.addEventListener("touchstart", () => {
    cancelProgrammaticScrollGuard();
    disableFollow();
  }, {passive: true});

  transcriptList.addEventListener("pointerdown", () => {
    cancelProgrammaticScrollGuard();
    disableFollow();
  }, {passive: true});

  transcriptList.addEventListener("scroll", () => {
    if (state.programmaticScroll && Date.now() < state.programmaticScrollUntil) return;
    disableFollow();
  }, {passive: true});

  transcriptList.addEventListener("scrollend", () => {
    cancelProgrammaticScrollGuard();
  }, {passive: true});

  transcriptList.addEventListener("click", e => {
    const chip = e.target.closest?.(".speaker-chip");
    if (chip && transcriptList.contains(chip)) {
      const cue = chip.closest?.(".cue");
      if (!cue || cue.classList.contains("partial") || chip.disabled) return;
      renameSpeakerPrompt(chip.dataset.speakerId).catch(showError);
      return;
    }
    const word = e.target.closest?.(".word");
    if (word && transcriptList.contains(word)) {
      seekToMs(Number(word.dataset.startMs));
      return;
    }
    const cue = e.target.closest?.(".cue");
    if (cue && transcriptList.contains(cue)) {
      seekToMs(Number(cue.dataset.startMs));
    }
  });

  transcriptList.addEventListener("keydown", e => {
    if (["ArrowUp", "ArrowDown", "PageUp", "PageDown", "Home", "End"].includes(e.key)) {
      cancelProgrammaticScrollGuard();
      disableFollow();
      return;
    }
    if (e.metaKey || e.ctrlKey || e.altKey) return;
    if (e.key !== "Enter" && e.key !== " " && e.code !== "Space") return;
    if (e.target.closest?.("button")) return;
    const cue = e.target.closest?.(".cue");
    if (!cue || !transcriptList.contains(cue)) return;
    e.preventDefault();
    seekToMs(Number(cue.dataset.startMs));
  });

  btnFollow.addEventListener("click", () => {
    state.followTranscript = true;
    state.activeCueSeq = -1;
    btnFollow.classList.add("hidden");
    syncActiveCue();
  });

  searchInput.addEventListener("input", () => {
    clearTimeout(searchDebounceTimer);
    searchDebounceTimer = setTimeout(() => {
      searchDebounceTimer = null;
      renderTranscript();
    }, SEARCH_DEBOUNCE_MS);
  });
  speakerFilter.addEventListener("change", renderTranscript);

  btnDownload.addEventListener("click", () => {
    api(`/v1/media/${encodeURIComponent(uuid)}/download-models`, {method: "POST", body: "{}"})
      .then(refreshAll)
      .catch(showError);
  });
  btnRetry.addEventListener("click", () => {
    if (state.quarantined) return;
    const errKind = state.persistentError?.kind;
    clearError();
    state.consecutiveErrors = 0;
    state.expiryRetries = 0;
    if (errKind === "playback") {
      attachVideoStream(state.streamKind === "proxy", true).catch(err => showError(err, "playback"));
      return;
    }
    if (["FAILED", "CANCELLED"].includes(state.status?.state)) {
      api(`/v1/media/${encodeURIComponent(uuid)}/retry`, {method: "POST", body: "{}"})
        .then(() => {
          state.hasTranscript = false;
          return refreshAll();
        })
        .catch(showError);
      return;
    }
    refreshAll().catch(showError);
  });
  btnCancel.addEventListener("click", () => {
    api(`/v1/media/${encodeURIComponent(uuid)}/cancel`, {method: "POST", body: "{}"})
      .then(refreshAll)
      .catch(showError);
  });
  btnClose.addEventListener("click", closeViewer);

  window.addEventListener("keydown", e => {
    if (e.metaKey || e.ctrlKey || e.altKey) return;
    if (document.querySelector("dialog[open]")) return;
    const target = e.target;
    if (target && (["INPUT", "TEXTAREA", "SELECT"].includes(target.tagName) || target.isContentEditable)) return;
    if (target?.closest?.("button, a, summary, [role='button']") && (e.code === "Space" || e.key === " ")) return;
    if (target?.closest?.("#transcript-list .cue") && (e.code === "Space" || e.key === " " || e.key === "Enter")) return;
    if (e.code === "Space" || e.key === " ") { e.preventDefault(); btnPlay.click(); }
    else if (e.key === "j" || e.key === "ArrowLeft") { e.preventDefault(); btnBack.click(); }
    else if (e.key === "l" || e.key === "ArrowRight") { e.preventDefault(); btnFwd.click(); }
    else if (e.key === "k") { e.preventDefault(); btnPlay.click(); }
  });

  function nextPollDelay() {
    if (state.consecutiveErrors > 0) {
      return Math.min(MAX_BACKOFF_MS, BASE_POLL_MS * (2 ** (state.consecutiveErrors - 1)));
    }
    const terminal = ["READY", "NO_AUDIO", "EMPTY_TRANSCRIPT", "FAILED", "CANCELLED"].includes(state.status?.state);
    return terminal && state.hasTranscript ? IDLE_POLL_MS : BASE_POLL_MS;
  }

  function schedulePoll(delay = nextPollDelay()) {
    clearTimeout(pollTimer);
    pollTimer = null;
    if (state.quarantined || document.hidden || !uuid || !viewerGrant) return;
    pollTimer = setTimeout(() => {
      pollTimer = null;
      poll();
    }, delay);
  }

  let pollInFlight = false;
  async function poll() {
    if (state.quarantined || document.hidden || pollInFlight) return;
    pollInFlight = true;
    try {
      await refreshAll();
    } finally {
      pollInFlight = false;
    }
    if (state.quarantined || !uuid || !viewerGrant || document.hidden) return;
    schedulePoll();
  }

  document.addEventListener?.("visibilitychange", () => {
    if (document.hidden) {
      clearTimeout(pollTimer);
      pollTimer = null;
    } else if (!state.quarantined && uuid && viewerGrant && !pollTimer && !pollInFlight) {
      poll();
    }
  });

  if (!document.hidden) {
    poll();
  }
})();
