// Startup-only Cordis WebView extension. A scene is data, never a template.
// Keep the host's single authenticated connection and ordinary run machinery.
(() => {
  "use strict";
  const host = window.cordisHost;
  const client = window.cordisBrowser;
  if (!host || !client) return;

  const api = "/v1/live-ui";
  const localModel = "local/live-canvas";
  const reduceMotion = matchMedia("(prefers-reduced-motion: reduce)");

  const el = (tag, cls, text, attrs) => {
    const node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text != null) node.textContent = text;
    if (attrs) {
      for (const [key, val] of Object.entries(attrs)) {
        if (val == null) continue;
        if (typeof val === "boolean" || key === "tabIndex" || key === "maxLength" || key === "rows") {
          node[key] = val;
        } else {
          node.setAttribute(key, String(val));
        }
      }
    }
    return node;
  };

  const paths = {
    chat: "M21 11.4A9 8.4 0 1 1 5.7 5.5 M5.7 5.5A9 8.4 0 0 1 21 11.4 M6 18l-2 3 5-1.75",
    undo: "M9 4 3 10l6 6M4 10h11a5 5 0 0 1 0 10h-2",
    redo: "m15 4 6 6-6 6m5-6H9a5 5 0 0 0 0 10h2",
    grid: "M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z",
    terminal: "m4 5 7 7-7 7m9 0h7",
    source: "m7 7-5 5 5 5m10-10 5 5-5 5M14 4l-4 16",
    close: "M6 6l12 12M6 18 18 6",
    down: "m6 9 6 6 6-6",
    send: "M12 20V4M5 11l7-7 7 7",
    pin: "M20 10c0 5-8 12-8 12S4 15 4 10a8 8 0 1 1 16 0M15 10a3 3 0 1 1-6 0 3 3 0 1 1 6 0",
    sun: "M18 12a6 6 0 1 1-12 0 6 6 0 1 1 12 0M12 1v2m0 18v2M1 12h2m18 0h2M4 4l1.5 1.5m13 13L20 20M4 20l1.5-1.5m13-13L20 4",
    bag: "M4 7h16q2 0 2 2v10q0 2-2 2H4q-2 0-2-2V9q0-2 2-2M8 7V5q0-2 2-2h4q2 0 2 2v2",
    note: "m3 21 1-5L17 3q1.5-1.5 3 0l1 1q1.5 1.5 0 3L8 20zM15 5l4 4",
    train: "M5 16V6q0-4 7-4t7 4v10q0 2-2 2H7q-2 0-2-2M5 11h14M5 6h14M9 14h.1m5.9 0h.1M5 22l4-4m6 0 4 4",
    map: "M2 5l7-3 6 3 7-3v17l-7 3-6-3-7 3zM9 2v17m6-14v17",
    spark: "M12 1Q12 12 1 12q11 0 11 11 0-11 11-11Q12 12 12 1Z",
    check: "m4 12 5 5 11-11",
    clock: "M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M12 6v6l4 2",
    compass: "M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M16 8l-2 6-6 2 2-6Z",
    cloud: "M6 19a5 5 0 1 1 .7-10A7 7 0 0 1 20 11a4 4 0 0 1-1 8Z",
    rain: "M5 15a4 4 0 1 1 .7-8A7 7 0 0 1 19 9a3 3 0 0 1 0 6M9 14l-2 5m7-4-2 5m6-2-2 5",
    play: "M6 3.5v17L20 12z",
    stop: "M5 5h14v14H5z",
    more: "M4 12h.01M12 12h.01M20 12h.01"
  };

  function icon(name) {
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    svg.setAttribute("class", "lc-icon lc-symbol-" + name);
    const path = document.createElementNS(svg.namespaceURI, "path");
    path.setAttribute("d", paths[name] || paths.spark);
    svg.append(path);
    return svg;
  }

  function makeButton(label, symbol, onClick, cls = "", visible = false, attrs = null) {
    const btn = el("button", cls ? "lc-button " + cls : "lc-button", null, {
      type: "button",
      "aria-label": label,
      ...attrs
    });
    if (symbol) btn.append(icon(symbol));
    if (!symbol) btn.append(label);
    else if (visible) btn.append(el("span", "lc-label", label));
    else btn.title = label;
    btn.addEventListener("click", onClick);
    return btn;
  }

  const mark = () => el("span", "lc-mark");
  const menuAttrs = {"aria-expanded": "false", "aria-haspopup": "true"};

  function buildTopBar() {
    const bar = el("div", "lc-bar");
    const badge = el("span", "lc-badge", "Connecting");
    const chat = makeButton("Chat", "chat", showChat, "lc-chat", true);
    const undo = makeButton("Undo", "undo", () => direct({op: "undo"}));
    const redo = makeButton("Redo", "redo", () => direct({op: "redo"}));
    const more = makeButton("Canvas settings", "more", () => menu(more, settingsMenu), "", false, menuAttrs);
    const calls = makeButton("Tool calls", "terminal", () => menu(calls, callsMenu), "lc-calls", false, menuAttrs);
    const callName = el("span", "lc-method", "Tool calls");
    const callPreview = el("span", "lc-preview");
    calls.append(callName, callPreview, icon("down"));
    const source = makeButton("Plugin source", "source", () => inspectCode(sourcePanel.panel.hidden), "lc-source", false, {
      hidden: true,
      "aria-expanded": "false",
      "aria-controls": "lc-program"
    });
    const revision = el("span", "lc-revision");
    source.append(el("span", "lc-source-name", "Plugin"), revision);
    bar.append(
      mark(),
      el("strong", "", "Cordis"),
      el("span", "lc-divider"),
      el("span", "lc-name", "Live canvas"),
      calls,
      badge,
      source,
      chat,
      undo,
      redo,
      more
    );
    return {bar, badge, chat, undo, redo, more, calls, callName, callPreview, source, revision};
  }

  function buildSourcePanel() {
    const panel = el("aside", "lc-program", null, {
      id: "lc-program",
      hidden: true,
      "aria-label": "Plugin source"
    });
    const panelHead = el("div", "lc-program-heading");
    const filename = el("strong");
    panelHead.append(icon("source"), filename, makeButton("Close source", "close", closeSource));
    const versions = el("div", "lc-versions");
    const currentBtn = makeButton("Active source", null, () => displayCode(false));
    const priorBtn = makeButton("Previous source", null, () => displayCode(true));
    versions.append(currentBtn, priorBtn);
    const code = el("pre", "lc-code", null, {tabIndex: 0});
    const info = el("div", "lc-program-info");
    const origin = el("span");
    const digest = el("code");
    info.append(origin, digest);
    panel.append(panelHead, versions, code, info);
    return {panel, filename, currentBtn, priorBtn, code, origin, digest};
  }

  function buildDock() {
    const container = el("div", "lc-dock");
    const cotState = {streaming: false, collapsed: false, dismissed: false};
    const cotBox = el("div", "lc-cot", null, {
      hidden: true,
      role: "region",
      "aria-label": "Agent reasoning"
    });
    const cotHead = el("div", "lc-cot-head");
    const cotLabel = el("span", "lc-cot-label", "Agent reasoning");
    const cotBody = el("div", "lc-cot-body", null, {id: "lc-cot-body", tabIndex: 0});
    const cotToggle = makeButton("Hide reasoning", "down", () => cot.toggleCollapsed(), "lc-cot-toggle", false, {
      "aria-controls": "lc-cot-body",
      "aria-expanded": "true"
    });
    const cotClose = makeButton("Dismiss reasoning", "close", () => cot.dismiss(), "lc-cot-close");
    cotHead.append(icon("spark"), cotLabel, cotToggle, cotClose);
    cotBox.append(cotHead, cotBody);

    const actions = el("div", "lc-actions");
    const statusBar = el("div", "lc-status", null, {role: "status", hidden: true});
    const form = el("form", "lc-form");
    const prompt = el("input", "lc-input", null, {
      placeholder: "Ask Cordis to change this canvas…",
      "aria-label": "Ask Cordis to change this canvas",
      maxLength: 2000,
      autocomplete: "off"
    });
    const send = makeButton("Send", "send", event => {
      if (state.busy) {
        event.preventDefault();
        stopTour();
        client.cancelActive().catch(report);
      }
    }, "lc-send", false, {type: "submit"});
    form.append(mark(), prompt, send);
    container.append(cotBox, actions, statusBar, form);

    const cot = {
      sync() {
        const visible = !cotState.dismissed && (cotState.streaming || cotBody.hasChildNodes());
        cotBox.hidden = !visible;
        cotBox.classList.toggle("lc-cot-live", cotState.streaming);
        cotBox.classList.toggle("lc-cot-collapsed", cotState.collapsed);
        cotLabel.textContent = cotState.streaming ? "Agent reasoning…" : "Agent reasoning";
        const toggleLabel = cotState.collapsed ? "Show reasoning" : "Hide reasoning";
        cotToggle.setAttribute("aria-expanded", String(!cotState.collapsed));
        cotToggle.setAttribute("aria-label", toggleLabel);
        cotToggle.title = toggleLabel;
      },
      beginTurn(keepOpen) {
        const preserveOpen = Boolean(keepOpen && !cotBox.hidden);
        cotState.dismissed = false;
        if (!preserveOpen) cotState.collapsed = false;
        cotState.streaming = preserveOpen;
        cotBody.textContent = "";
        this.sync();
      },
      append(chunk) {
        if (!chunk || cotState.dismissed) return;
        const nearBottom = cotBox.hidden || (cotBody.scrollHeight - cotBody.scrollTop - cotBody.clientHeight < 24);
        cotState.streaming = true;
        cotBody.append(document.createTextNode(chunk));
        this.sync();
        if (nearBottom && !cotState.collapsed) cotBody.scrollTop = cotBody.scrollHeight;
      },
      toggleCollapsed() {
        cotState.collapsed = !cotState.collapsed;
        this.sync();
      },
      dismiss() {
        cotState.dismissed = true;
        cotState.streaming = false;
        cotBody.textContent = "";
        this.sync();
        prompt.focus({preventScroll: true});
      },
      endTurn() {
        cotState.streaming = false;
        this.sync();
      }
    };

    return {dock: container, cot, actions, status: statusBar, form, prompt, send};
  }

  const root = el("section", "lc-root", null, {id: "live-canvas", "aria-label": "Live canvas"});
  const topBar = buildTopBar();
  const sourcePanel = buildSourcePanel();
  const dock = buildDock();

  const workspaceBody = el("div", "lc-body");
  const scroll = el("div", "lc-scroll");
  const page = el("div", "lc-page");
  const controls = el("div", "lc-controls");
  const canvasTitle = el("h1", "lc-title");
  const subheading = el("p", "lc-subheading");
  const caption = el("div", "lc-caption");
  caption.append(canvasTitle, subheading);
  const layoutBtn = makeButton("Layout", "grid", () => menu(layoutBtn, layoutMenu), "lc-layout", true, menuAttrs);
  layoutBtn.append(icon("down"));
  const play = makeButton("Play demo", "play", playDemo, "lc-play-button", true);
  const tools = el("div", "lc-tools", null, {"aria-label": "Canvas buttons", hidden: true});
  controls.append(caption, tools, layoutBtn, play);
  const grid = el("div", "lc-grid");
  const empty = el("div", "lc-empty", "The canvas is empty. Ask for a note or undo the last change.", {hidden: true});
  page.append(controls, grid, empty);
  scroll.append(page);
  workspaceBody.append(scroll, sourcePanel.panel);

  const exits = el("div", "lc-exits", null, {inert: true});
  root.append(topBar.bar, workspaceBody, dock.dock, exits);
  host.slots.workspaceView.append(root);

  const state = {
    scene: null,
    active: false,
    busy: false,
    tour: null,
    local: false,
    pending: false,
    popup: null,
    statusTimeout: null,
    writeChain: Promise.resolve(),
    receipts: [],
    runningCall: null,
    program: null,
    lastHintKey: ""
  };
  const cards = new Map();
  const buttons = new Map();
  const drafts = new Map();

  const profiles = {
    spring: {duration: 780, easing: "cubic-bezier(.32,.07,.18,1.04)"},
    gentle: {duration: 920, easing: "cubic-bezier(.37,.1,.22,1)"},
    crisp:  {duration: 350, easing: "cubic-bezier(.22,.90,.28,1)"}
  };
  const inFlight = new Set();

  function animate(node, frames, options) {
    const anim = node.animate(frames, options);
    inFlight.add(anim);
    anim.onfinish = anim.oncancel = () => inFlight.delete(anim);
    return anim;
  }

  // Measure *visible* geometry before interrupting an earlier transition.
  // Only the painted frame scales. Text, checkboxes and editors translate.
  function measure() {
    const positions = new Map();
    for (const card of cards.values()) {
      const rect = card.surface.getBoundingClientRect();
      const items = new Map();
      // These anchors change inside a card even if its top-left stays still.
      // In particular, a right-aligned icon can travel half the window.
      for (const part of [...card.rows.values(), card.count, card.value, card.sub, card.graphic]) {
        if (!part) continue;
        const r = part.getBoundingClientRect();
        const centered = part === card.graphic;
        items.set(part, {
          x: r.x - rect.x + (centered ? r.width / 2 : 0),
          y: r.y - rect.y + (centered ? r.height / 2 : 0),
          size: centered ? r.width : part === card.value ? r.height : 0
        });
      }
      const coverTitleRect = card.kind === "cover" ? card.name.getBoundingClientRect() : null;
      positions.set(card, {rect, items, coverTitleRect, opacity: getComputedStyle(card.node).opacity});
    }
    return positions;
  }

  function stopMotion() {
    for (const animation of inFlight) animation.cancel();
    inFlight.clear();
    exits.replaceChildren();
  }
  reduceMotion.addEventListener("change", stopMotion);

  const translate = (x, y) => "translate3d(" + x + "px," + y + "px,0)";
  const move = (node, x, y, timing, opacity = "1") => {
    if (Math.abs(x) + Math.abs(y) > .5 || opacity !== "1") {
      animate(node, [{transform: translate(x, y), opacity}, {transform: translate(0, 0), opacity: 1}], timing);
    }
  };

  function glide(before, timing) {
    const after = measure();
    for (const [card, old] of before) {
      if (after.has(card)) continue;
      const {x, y, width, height} = old.rect;
      Object.assign(card.node.style, {
        position: "absolute", left: x + "px", top: y + "px", width: width + "px", height: height + "px"
      });
      exits.append(card.node);
      const flight = animate(
        card.node,
        [{opacity: old.opacity}, {opacity: 0, transform: "translateY(-8px) scale(.95)"}],
        {duration: Math.round(timing.duration * .55), easing: "ease-out", fill: "forwards"}
      );
      flight.finished.then(() => card.node.remove(), () => card.node.remove());
    }
    for (const [card, last] of after) {
      const first = before.get(card);
      if (!first) {
        animate(
          card.node,
          [{opacity: 0, transform: "translateY(18px) scale(.96)"}, {opacity: 1, transform: "none"}],
          {...timing, delay: 90, fill: "backwards"}
        );
        continue;
      }
      const a = first.rect, b = last.rect;
      const dx = a.x - b.x, dy = a.y - b.y;
      if (Math.abs(dx) > 180 && card.node.classList.contains("lc-feature")) {
        // Lift the newly featured card above its neighbours as they trade places.
        animate(card.node, [
          {transform: translate(dx, dy), opacity: first.opacity},
          {transform: translate(dx * .54, dy * .54 - 16), opacity: 1, offset: .46},
          {transform: translate(0, 0), opacity: 1}
        ], timing);
      } else {
        move(card.node, dx, dy, timing, first.opacity);
      }
      if (Math.abs(dx) + Math.abs(dy) > 20) {
        animate(card.surface, [
          {boxShadow: "0 0 0 transparent"},
          {boxShadow: "0 12px 28px #15100720", offset: .47},
          {boxShadow: "0 0 0 transparent"}
        ], timing);
      }
      if (b.width && b.height && (a.width !== b.width || a.height !== b.height)) {
        if (card.kind === "cover") {
          // Recrop the artwork at each size, keeping the sun circular and
          // interpolating the type uniformly while its container changes.
          const size = r => ({width: r.width + "px", height: r.height + "px"});
          animate(card.surface, [size(a), size(b)], timing);
          if (first.coverTitleRect.height && last.coverTitleRect.height) {
            const x = (first.coverTitleRect.x - a.x) - (last.coverTitleRect.x - b.x);
            const y = (first.coverTitleRect.y - a.y) - (last.coverTitleRect.y - b.y);
            animate(card.box, [
              {transform: translate(x, y) + " scale(" + first.coverTitleRect.height / last.coverTitleRect.height + ")"},
              {transform: "none"}
            ], timing);
          }
        } else {
          animate(card.surface, [
            {transform: "scale(" + a.width / b.width + "," + a.height / b.height + ")"},
            {transform: "scale(1)"}
          ], timing);
        }
      }
      for (const [part, pos] of last.items) {
        const prev = first.items.get(part);
        if (!prev) {
          animate(part, [{opacity: 0, transform: "translateY(7px)"}, {opacity: 1, transform: "none"}], timing);
        } else if (pos.size && prev.size && Math.abs(prev.size - pos.size) > .5) {
          const start = translate(prev.x - pos.x, prev.y - pos.y) + " scale(" + prev.size / pos.size + ")";
          animate(part, [{transform: start}, {transform: "none"}], timing);
        } else {
          move(part, prev.x - pos.x, prev.y - pos.y, timing);
        }
      }
    }
  }

  // Keep nodes keyed, including the browser's focused editor. Older WebKit
  // blurs an input when insertBefore moves its ancestor, so move its peers.
  function arrange(container, nodes) {
    const keep = nodes.find(node => node.contains(document.activeElement));
    const pivot = keep ? nodes.indexOf(keep) : -1;
    let next = keep || null;
    for (let i = pivot - 1; i >= 0; --i) {
      if (nodes[i].nextSibling !== next) container.insertBefore(nodes[i], next);
      next = nodes[i];
    }
    next = keep ? keep.nextSibling : container.firstChild;
    for (let i = pivot + 1; i < nodes.length; ++i) {
      if (nodes[i] !== next) container.insertBefore(nodes[i], next);
      next = nodes[i].nextSibling;
    }
  }

  function closeSource() {
    inspectCode(false);
    topBar.source.focus();
  }

  function inspectCode(open) {
    if (!state.program || open === !sourcePanel.panel.hidden) return;
    const before = !reduceMotion.matches && measure();
    stopMotion();
    sourcePanel.panel.hidden = !open;
    root.classList.toggle("lc-inspecting", open);
    topBar.source.setAttribute("aria-expanded", String(open));
    if (open) displayCode(false);
    if (before) {
      glide(before, profiles.crisp);
      if (open) move(sourcePanel.panel, 24, 0, profiles.crisp, "0");
    }
  }

  const clojureTokenRe = /("(?:\\.|[^"\\])*"|:[\w/-]+|\b(?:defn?|assoc|step|require|fn)\b)/g;
  const clojureFormRe = /^(?:defn?|assoc|step|require|fn)$/;

  // Split only compiler output into tokens. All strings, including
  // user-authored titles and notes, are always inert text nodes.
  function tokenizeClojureLine(raw, row) {
    for (const token of raw.split(clojureTokenRe)) {
      if (!token) continue;
      let cls = "";
      if (token.startsWith('"')) cls = "lc-str";
      else if (token.startsWith(":")) cls = "lc-key";
      else if (clojureFormRe.test(token)) cls = "lc-form-name";
      row.append(cls ? el("span", cls, token) : document.createTextNode(token));
    }
  }

  // Only display the exact source the host committed. The WebView never
  // evaluates it. A second tab retains the previous generation for comparison.
  function displayCode(previous) {
    const prog = state.program;
    const text = (previous ? prog.previous_source : prog.source) || "";
    const other = previous ? prog.source : prog.previous_source;
    const hash = (previous ? prog.previous_sha256 : prog.sha256) || "";
    sourcePanel.filename.textContent = prog.id.split("/").at(-1);
    sourcePanel.filename.title = prog.id;
    sourcePanel.origin.textContent = "Clojure · " + prog.origin;
    sourcePanel.digest.textContent = hash ? "SHA-256 " + hash.slice(0, 12) : "";
    sourcePanel.digest.title = hash;
    sourcePanel.currentBtn.textContent = "Active r" + prog.revision;
    sourcePanel.priorBtn.hidden = !prog.previous_source;
    sourcePanel.priorBtn.textContent = "Previous r" + (prog.revision - 1);
    sourcePanel.currentBtn.setAttribute("aria-pressed", String(!previous));
    sourcePanel.priorBtn.setAttribute("aria-pressed", String(previous));
    const comparison = new Set(other?.split("\n"));
    const fragment = document.createDocumentFragment();
    for (const line of text.match(/[^\n]*\n|[^\n]+$/g) || []) {
      const raw = line.endsWith("\n") ? line.slice(0, -1) : line;
      const changed = other && raw.trim() && !comparison.has(raw);
      const row = el("span", "lc-line" + (changed ? " lc-changed" : ""));
      tokenizeClojureLine(raw, row);
      if (raw !== line) row.append("\n");
      fragment.append(row);
    }
    sourcePanel.code.replaceChildren(fragment);
    sourcePanel.code.scrollTop = 0;
  }

  function updateProgram(next, timing) {
    if (!next || state.program?.sha256 === next.sha256) return;
    state.program = next;
    topBar.source.hidden = false;
    topBar.revision.textContent = "r" + next.revision;
    topBar.source.title = next.id + " · " + next.sha256;
    if (!sourcePanel.panel.hidden) {
      displayCode(false);
      if (timing) move(sourcePanel.code, 0, 7, profiles.crisp, ".5");
    }
    if (timing) animate(topBar.revision, [{transform: "scale(1.3)"}, {transform: "scale(1)"}], profiles.crisp);
  }

  // The live preview is from run.tool. Only the authenticated server receipt
  // can add a row to history. A local click never masquerades as a tool call.
  function showCall() {
    const entry = state.runningCall || state.receipts.at(-1);
    topBar.calls.dataset.status = entry?.status || "";
    topBar.callName.textContent = entry?.tool || "Tool calls";
    topBar.callPreview.textContent = entry?.args_preview || (state.runningCall ? state.runningCall.status : "");
    topBar.calls.title = entry
      ? ["Tool calls", entry.tool, entry.status, entry.args_preview].filter(Boolean).join(" · ")
      : "Tool calls";
    if (state.popup?.trigger === topBar.calls) callsMenu(null, state.popup.node);
  }

  function onRunEvent(event) {
    if (event.type === "reasoning-delta" && event.text) {
      dock.cot.append(event.text);
      return;
    }
    if (event.type !== "tool") return;
    state.runningCall = {tool: event.name, status: event.status};
    showCall();
  }

  function callsMenu(_, node) {
    node.classList.add("lc-history");
    node.replaceChildren(el("strong", "", "Tool calls"));
    if (!state.receipts.length && !state.runningCall) {
      node.append(el("p", "lc-subheading", "Requests made by the agent appear here."));
    }
    for (const row of [state.runningCall, ...state.receipts.slice().reverse()].filter(Boolean)) {
      const item = el("div", "lc-receipt");
      const outcome = el("span", "lc-outcome", row.status);
      outcome.dataset.status = row.status;
      const line = el("div", "lc-receipt-head");
      line.append(el("code", "", row.tool));
      if (state.program && row.plugin_revision != null) line.append(el("span", "lc-revision", "r" + row.plugin_revision));
      line.append(outcome);
      item.append(line);
      if (row.args_preview) item.append(el("code", "lc-args", row.args_preview));
      if (row.result_preview) item.append(el("div", "lc-subheading", row.result_preview));
      node.append(item);
    }
  }

  function patchButtons(list, pressed, timing) {
    const before = new Map();
    for (const [id, btn] of buttons) {
      if (!list.some(item => item.id === id)) {
        btn.remove();
        buttons.delete(id);
      } else if (timing) {
        before.set(btn, btn.getBoundingClientRect());
      }
    }
    tools.hidden = !list.length;
    controls.classList.toggle("lc-many", list.length > 1);
    arrange(tools, list.map(item => {
      let btn = buttons.get(item.id);
      if (!btn) {
        btn = makeButton(item.label, null, () => pressButton(item.id), "lc-generated");
        buttons.set(item.id, btn);
      }
      btn.dataset.tone = item.tone;
      btn.title = item.description;
      const iconName = item.icon || "spark";
      const toolName = item.tool_name || "";
      if (btn.dataset.icon !== iconName || btn.dataset.tool !== toolName || btn.getAttribute("aria-label") !== item.label) {
        btn.dataset.icon = iconName;
        btn.dataset.tool = toolName;
        btn.setAttribute("aria-label", item.label);
        const label = el("span", "lc-tool-label", item.label);
        label.append(el("code", "", toolName));
        btn.replaceChildren(icon(iconName), label);
      }
      return btn;
    }));
    if (!timing) return;
    for (const [id, btn] of buttons) {
      const from = before.get(btn), to = btn.getBoundingClientRect();
      if (!from) {
        animate(btn, [{opacity: 0, transform: "translateY(-7px) scale(.92)"}, {opacity: 1, transform: "none"}], timing);
      } else if (pressed === id) {
        animate(btn, [
          {transform: translate(from.x - to.x, from.y - to.y)},
          {transform: "scale(.91)", offset: .25, boxShadow: "inset 0 2px 6px #1113"},
          {transform: "scale(1.035)", offset: .62},
          {transform: "none"}
        ], {duration: 560, easing: "ease-in-out"});
      } else {
        move(btn, from.x - to.x, from.y - to.y, timing);
      }
    }
  }

  function cardNode(data) {
    const node = el("article", "lc-card");
    node.dataset.card = data.id;
    node.dataset.kind = data.kind;
    const surface = el("div", "lc-surface");
    const box = el("div", "lc-content");
    const cardHeading = el("div", "lc-heading");
    const name = el("h2");
    const count = el("span", "lc-count");
    cardHeading.append(name, count);
    const detail = el("div", "lc-detail");
    box.append(cardHeading, detail);
    node.append(surface, box);
    const card = {node, surface, box, heading: cardHeading, name, count, detail, rows: new Map(), kind: data.kind};
    if (data.kind === "note") {
      const input = el("textarea", "lc-editor", null, {maxLength: 2000, rows: 3});
      input.addEventListener("input", event => {
        const existing = drafts.get(data.id);
        const draft = existing || {base: card.saved};
        draft.value = input.value;
        drafts.set(data.id, draft);
        clearTimeout(draft.timer);
        if (!event.isComposing) draft.timer = setTimeout(() => saveNote(data.id), 550);
      });
      input.addEventListener("blur", () => {
        if (node.isConnected && !card.conflict) saveNote(data.id);
      });
      card.input = input;
      detail.append(input);
    } else if (data.kind === "metric") {
      card.value = el("strong", "lc-value");
      card.sub = el("div", "lc-sub");
      card.graphic = el("div", "lc-graphic", null, {"aria-hidden": "true"});
      detail.append(card.value, card.sub, card.graphic);
    }
    return card;
  }

  function patchRows(card, data) {
    const list = data.items || [];
    const checklist = data.kind === "checklist";
    for (const [key, row] of card.rows) {
      if (list.some(item => item.id === key)) continue;
      row.remove();
      card.rows.delete(key);
    }
    arrange(card.detail, list.map(item => {
      let row = card.rows.get(item.id);
      if (!row) {
        row = el(checklist ? "label" : "div", "lc-row");
        row.dataset.item = item.id;
        if (checklist) {
          const check = el("input", "", null, {type: "checkbox"});
          check.onchange = () => direct({op: "toggle_item", card_id: data.id, item_id: item.id, done: check.checked});
          row.append(check);
        } else {
          row.append(el("time"), el("span", "lc-dot"));
        }
        row.append(el("span", "lc-row-text"));
        card.rows.set(item.id, row);
      }
      if (checklist) row.firstChild.checked = item.done;
      else row.firstChild.textContent = item.time || "";
      row.lastChild.textContent = item.text;
      return row;
    }));
    card.count.textContent = checklist ? list.filter(x => x.done).length + "/" + list.length : "";
  }

  function patch(card, data) {
    const {kind, title: cardTitle, icon: symbol, subtitle} = data;
    card.name.textContent = cardTitle;
    card.node.dataset.tone = data.tone || "neutral";
    card.node.dataset.art = data.art || "";
    if (kind !== "cover" && kind !== "metric") {
      if (subtitle) {
        card.subtitle ??= el("div", "lc-subheading");
        card.subtitle.textContent = subtitle;
        if (!card.subtitle.isConnected) card.heading.after(card.subtitle);
      } else {
        card.subtitle?.remove();
      }
    }
    const newIcon = symbol || {timeline: "pin", checklist: "bag", metric: "spark", note: "note", text: "spark"}[kind];
    if (card.symbol !== newIcon) {
      card.heading.querySelector("svg")?.remove();
      if (newIcon) card.heading.prepend(icon(newIcon));
      card.symbol = newIcon;
      if (card.graphic) card.graphic.replaceChildren(newIcon === "sun" ? el("span", "lc-weather") : icon(newIcon));
    }
    if (kind === "checklist" || kind === "timeline") {
      patchRows(card, data);
    } else if (kind === "note") {
      card.saved = data.body || "";
      card.input.setAttribute("aria-label", cardTitle);
      const value = drafts.get(data.id)?.value ?? card.saved;
      if (card.input.value !== value) card.input.value = value;
    } else if (kind === "metric") {
      card.value.textContent = data.value || "";
      card.sub.textContent = subtitle || "";
    } else {
      card.detail.textContent = kind === "cover" ? subtitle || "" : data.body || "";
    }
  }

  function render({scene: next, transition, tool_calls, program: installed}, force = false) {
    if (tool_calls?.length && tool_calls.at(-1).seq > (state.receipts.at(-1)?.seq ?? -1)) {
      state.receipts = tool_calls;
      if (state.runningCall?.tool === state.receipts.at(-1).tool) state.runningCall = null;
      showCall();
    }
    if (!next || (!force && state.scene && next.version <= state.scene.version)) return;
    const before = state.scene && state.active && !reduceMotion.matches && !force ? measure() : null;
    stopMotion();
    state.scene = next;
    root.dataset.version = String(next.version);
    root.dataset.theme = next.theme;
    root.dataset.density = next.density;
    grid.dataset.layout = next.layout;
    canvasTitle.textContent = next.title;
    subheading.hidden = !next.subtitle || next.cards.some(card => card.subtitle === next.subtitle);
    subheading.textContent = next.subtitle || "";
    const timing = before ? profiles[next.motion] || profiles.spring : null;
    updateProgram(installed, timing);
    patchButtons(next.buttons || [], transition?.pressed_button, timing);
    empty.hidden = next.cards.length > 0;
    for (const [key, card] of cards) {
      if (!next.cards.some(c => c.id === key && c.kind === card.kind)) {
        const draft = drafts.get(key);
        if (draft) {
          clearTimeout(draft.timer);
          drafts.delete(key);
        }
        cards.delete(key);
        card.node.remove();
      }
    }
    const ordered = [...next.cards];
    if (next.layout === "focus") {
      const index = ordered.findIndex(c => c.id === next.focus);
      if (index > 0) ordered.unshift(...ordered.splice(index, 1));
    }
    const tiles = ordered.map((data, i) => {
      let card = cards.get(data.id);
      if (!card) {
        card = cardNode(data);
        cards.set(data.id, card);
      }
      patch(card, data);
      card.node.dataset.span = data.span || 1;
      card.node.classList.toggle("lc-feature", next.layout === "focus" && i === 0);
      return card.node;
    });
    arrange(grid, tiles);
    sync();
    hints();
    if (before) glide(before, timing);
  }

  // One authoritative snapshot. Stream messages only carry an invalidation
  // version. Older GETs cannot overwrite a newer POST or an in-progress edit.
  async function refresh(force = false) {
    const result = await host.apiJson("GET", api);
    render(result, force && result.scene.version === state.scene?.version);
    return result;
  }

  function report(error) {
    say(error.message || "Could not reach the canvas.", 8000);
  }

  function say(text, duration = 3300) {
    clearTimeout(state.statusTimeout);
    dock.status.textContent = text;
    dock.status.hidden = !text;
    dock.actions.hidden = !!text;
    if (text && duration) state.statusTimeout = setTimeout(() => say(""), duration);
  }

  function enqueue(work) {
    const job = state.writeChain.then(work);
    state.writeChain = job.catch(report);
    return job;
  }

  async function mutate(operations, buttonId) {
    try {
      const payload = buttonId ? {button_id: buttonId} : {operations};
      const path = buttonId ? "/press-button" : "/mutate";
      const result = await host.apiJson("POST", api + path, {expected_version: state.scene.version, ...payload});
      render(result);
    } catch (error) {
      await refresh(true).catch(() => {});
      throw error;
    }
  }

  function pressButton(id) {
    stopTour();
    closeMenu();
    const btn = buttons.get(id);
    const version = state.scene.version;
    enqueue(async () => {
      if (version !== state.scene.version) throw new Error("Canvas changed. Check the button and try again.");
      await mutate(null, id);
      say("You pressed “" + btn.getAttribute("aria-label") + "”.");
    });
  }

  function direct(op) {
    stopTour();
    closeMenu();
    say("");
    enqueue(() => mutate([op]));
  }

  function saveNote(id) {
    const draft = drafts.get(id);
    if (!draft) return;
    clearTimeout(draft.timer);
    return enqueue(async () => {
      if (drafts.get(id) !== draft) return;
      const card = cards.get(id);
      if (!card?.input) return;
      const value = draft.value;
      const resolve = () => {
        card.conflict?.remove();
        card.conflict = null;
        say("");
      };
      if (card.saved !== value) {
        if (card.saved !== draft.base) {
          // Do not silently replace a concurrently edited note.
          if (card.conflict) return;
          const conflict = el("div", "lc-conflict", "This note also changed elsewhere.", {role: "alert"});
          card.conflict = conflict;
          const useMine = makeButton("Keep mine", null, () => {
            draft.base = card.saved;
            resolve();
            saveNote(id);
          });
          const useRemote = makeButton("Use latest", null, () => {
            drafts.delete(id);
            card.input.value = card.saved;
            resolve();
          });
          conflict.append(useMine, useRemote);
          card.box.append(conflict);
          return;
        }
        await mutate([{op: "update_card", id, patch: {body: value}}]);
        draft.base = value;
      }
      if (card.conflict) resolve();
      if (draft.value === value) drafts.delete(id);
    });
  }

  async function flushDrafts() {
    for (const id of drafts.keys()) await saveNote(id);
    await state.writeChain;
    if (drafts.size) throw new Error("Resolve the note edit before continuing.");
  }

  function sync() {
    const locked = !state.scene || state.busy;
    play.disabled = !state.tour && (locked || state.pending);
    topBar.chat.disabled = state.busy;
    topBar.undo.disabled = locked || !state.scene?.can_undo;
    topBar.redo.disabled = locked || !state.scene?.can_redo;
    layoutBtn.disabled = topBar.more.disabled = locked;
    for (const btn of buttons.values()) btn.disabled = locked;
    dock.send.disabled = !state.scene;
    dock.form.classList.toggle("lc-working", state.busy);
    dock.prompt.disabled = !state.scene;
    const sendLabel = state.busy ? "Stop request" : state.pending ? "Open pending request in Chat" : "Send";
    dock.send.title = sendLabel;
    dock.send.setAttribute("aria-label", sendLabel);
    dock.send.replaceChildren(icon(state.busy ? "stop" : state.pending ? "chat" : "send"));
  }

  function hints() {
    if (!state.scene) return;
    const focus = state.scene.layout === "focus" && state.scene.focus === "route"
      ? "Focus on packing"
      : "Focus on the route";
    const control = state.scene.buttons?.[0];
    const suggestions = [
      control ? "Press " + control.label : "Create a rain plan",
      state.scene.cards.some(c => c.id === "route") ? focus : "Reverse the cards",
      control?.tool_name === "press_itinerary"
        ? "Restore the weekend"
        : state.scene.theme === "midnight" ? "Make it daylight" : "Make it night"
    ];
    const key = suggestions.join("\0");
    if (key === state.lastHintKey) return;
    state.lastHintKey = key;
    dock.actions.replaceChildren(...suggestions.map(text => makeButton(text, null, () => ask(text), "lc-hint")));
  }

  async function ask(text, step) {
    if (state.busy || !state.scene) return false;
    if (state.pending) {
      say("This request is pending. Open Chat to resume it.");
      return false;
    }
    if (!step) stopTour();
    closeMenu();
    state.busy = true;
    dock.cot.beginTurn(Boolean(step));
    sync();
    const version = state.scene.version;
    try {
      await flushDrafts();
      say(step ? step + "  ·  " + text : "Updating the canvas…", 0);
      const result = await client.runTurn(false, {text}, onRunEvent);
      state.pending = !!result.pending;
      host.applyState(result);
      await refresh();
      const last = result.messages.at(-1);
      const response = last?.role === "assistant" && last.content;
      if (state.pending) say("The request is pending. Retry it in Chat.");
      else if (!step || state.scene.version === version) say(response || "Done", response?.length > 60 ? 9000 : 2600);
      return !state.pending;
    } catch (error) {
      const tid = client.getSelectedThreadId();
      if (tid) {
        const threadState = await host.apiJson("GET", "/v1/threads/" + tid).catch(() => null);
        if (threadState) state.pending = threadState.pending;
      }
      if (state.pending) say("The request is pending. Retry it in Chat.", 6500);
      else report(error);
      return false;
    } finally {
      dock.cot.endTurn();
      state.runningCall = null;
      showCall();
      state.busy = false;
      sync();
    }
  }

  dock.prompt.addEventListener("keydown", event => {
    if (state.busy && event.key === "Enter") event.preventDefault();
  });
  dock.form.addEventListener("submit", async event => {
    event.preventDefault();
    if (state.busy) return;
    if (state.pending) return showChat();
    const text = dock.prompt.value.trim();
    if (!text) return;
    dock.prompt.value = "";
    if (!await ask(text) && !dock.prompt.value) dock.prompt.value = text;
  });

  function setPlayButton(running) {
    const label = running ? "Stop demo" : "Play demo";
    play.replaceChildren(icon(running ? "stop" : "play"), el("span", "lc-label", label));
    play.setAttribute("aria-label", label);
  }

  function stopTour() {
    if (!state.tour) return;
    state.tour = null;
    setPlayButton(false);
    say("");
    sync();
  }

  async function playDemo() {
    if (state.tour) return stopTour();
    if (state.busy || !state.local) return;
    const session = state.tour = {};
    setPlayButton(true);
    if (state.program && sourcePanel.panel.hidden && matchMedia("(min-width: 970px)").matches) {
      inspectCode(true);
      if (!reduceMotion.matches) await new Promise(resolve => setTimeout(resolve, 580));
    }
    const steps = [
      "Install Itinerary for rain",
      "Press Itinerary",
      "Rewrite Itinerary for the evening train",
      "Press Itinerary"
    ];
    for (let i = 0; i < steps.length && state.tour === session; i++) {
      if (!await ask(steps[i], (i + 1) + " / " + steps.length)) break;
      if (session !== state.tour) return;
      await new Promise(resolve => setTimeout(resolve, i % 2 ? 2850 : 3600));
    }
    if (state.tour === session) stopTour();
  }

  function closeMenu() {
    if (!state.popup) return;
    state.popup.trigger.setAttribute("aria-expanded", "false");
    state.popup.node.remove();
    state.popup = null;
  }

  function menu(trigger, populate) {
    const open = state.popup?.trigger === trigger;
    closeMenu();
    if (open) return;
    const node = el("div", "lc-menu", null, {
      role: "dialog",
      "aria-label": trigger.getAttribute("aria-label") || "Menu",
      tabIndex: -1
    });
    const group = (label, values, selected, choose) => {
      node.append(el("strong", "", label));
      const line = el("div", "lc-options");
      for (const value of values) {
        const option = makeButton(value, null, () => {
          direct(choose(value));
          trigger.focus({preventScroll: true});
        }, "", false, {"aria-pressed": String(value === selected)});
        line.append(option);
      }
      node.append(line);
    };
    populate(group, node);
    state.popup = {node, trigger};
    trigger.setAttribute("aria-expanded", "true");
    root.append(node);
    const pos = trigger.getBoundingClientRect();
    const right = Math.max(10, Math.min(innerWidth - pos.right, innerWidth - node.offsetWidth - 10));
    let topPos = pos.bottom + 9;
    if (topPos + node.offsetHeight > innerHeight - 10) {
      const above = pos.top - node.offsetHeight - 9;
      topPos = above >= 10 ? above : Math.max(10, innerHeight - node.offsetHeight - 10);
    }
    node.style.top = topPos + "px";
    node.style.right = right + "px";
    (node.querySelector("button") || node).focus({preventScroll: true});
  }

  function layoutMenu(group) {
    group("Layout", ["bento", "focus", "board", "split", "stack"], state.scene.layout,
      choice => ({op: "set_layout", layout: choice}));
    group("Spacing", ["comfortable", "compact"], state.scene.density,
      density => ({op: "set_layout", layout: state.scene.layout, density}));
  }

  function settingsMenu(group, node) {
    group("Theme", ["daylight", "warm", "slate", "midnight"], state.scene.theme,
      theme => ({op: "set_theme", theme}));
    group("Motion", ["spring", "gentle", "crisp"], state.scene.motion,
      motion => ({op: "set_theme", theme: state.scene.theme, motion}));
    node.append(makeButton("Reset canvas", "undo", () => direct({op: "reset"}), "lc-reset", true));
  }

  document.addEventListener("pointerdown", e => {
    if (state.popup && !state.popup.node.contains(e.target) && !state.popup.trigger.contains(e.target)) closeMenu();
  });
  root.addEventListener("keydown", event => {
    if (event.key === "Escape") {
      if (state.popup) {
        state.popup.trigger.focus();
        closeMenu();
      } else if (state.tour) {
        stopTour();
      } else if (!sourcePanel.panel.hidden) {
        closeSource();
      }
    }
  });
  scroll.addEventListener("scroll", closeMenu, {passive: true});
  window.addEventListener("resize", () => { closeMenu(); stopMotion(); });

  function leaveCanvas() {
    stopTour();
    closeMenu();
    state.active = false;
    document.body.classList.remove("lc-open");
    host.setWorkspaceVisible(false);
  }

  async function showChat() {
    if (state.busy) return;
    leaveCanvas();
    const tid = client.getSelectedThreadId();
    if (tid) await host.perform(() => host.openThread(tid));
    host.focusDraft();
  }

  function showCanvas() {
    if (state.active || host.isGenerating()) return;
    state.active = true;
    document.body.classList.add("lc-open");
    host.setWorkspaceVisible(true, "Live canvas");
    state.pending = !!host.getState()?.pending;
    sync();
    refresh().catch(report);
    refreshModel().catch(report);
  }

  host.registerWorkspace({
    isActive: () => state.active,
    showChat: () => { if (state.active && !state.busy) leaveCanvas(); },
    canDrop: () => state.active ? false : undefined
  });

  for (const slot of [host.slots.sidebarNav, host.slots.headerActions]) {
    slot.hidden = false;
    slot.append(makeButton("Live canvas", "grid", showCanvas, "lc-back", true));
  }

  host.onEvent((type, data) => {
    if (type === "integration.live_ui.updated" && (!state.scene || data.version > state.scene.version)) {
      refresh().catch(report);
    }
  });
  window.addEventListener("focus", () => { if (state.active) refresh().catch(report); });

  async function refreshModel() {
    const {model} = await host.apiJson("GET", "/v1/models?catalog=false");
    state.local = model === localModel;
    play.hidden = !state.local;
    topBar.badge.textContent = state.local ? "Local demo" : model || "Choose a model in Chat";
  }

  play.hidden = true;
  showCanvas();
})();
