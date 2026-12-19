import assert from "node:assert/strict";
import {webcrypto} from "node:crypto";
import {readFile} from "node:fs/promises";
import test from "node:test";
import vm from "node:vm";

const script = await readFile(new URL("../native/web/browser-client.js", import.meta.url), "utf8");
const chatScript = await readFile(new URL("../native/web/chat.js", import.meta.url), "utf8");

function client(handle, {onEvents, health = () => Response.json({cursor: 0})} = {}) {
  const window = {
    location: {hash: "#ticket=first", pathname: "/", search: ""},
    dispatchEvent() {}
  };
  const dialogs = [];
  const events = [];
  const timers = [];
  const clearedTimers = new Set();
  const createdBlobs = [];
  const revokedUrls = [];
  const document = {
    createElement(tag) {
      return {
        tag, children: [], append(...nodes) { this.children.push(...nodes); },
        setAttribute() {}, showModal() { dialogs.push(this); },
        close() { this.onclose(); }, remove() {}
      };
    },
    body: {append() {}}
  };
  const history = {replaceState() { window.location.hash = ""; }};
  const fetch = async (path, options) => {
    if (path === "/auth/pair") {
      assert.equal(window.location.hash, "");
      return Response.json({token: JSON.parse(options.body).ticket});
    }
    assert.equal(options.mode, "same-origin");
    assert.equal(options.redirect, "error");
    if (path === "/v1/health") return health(options);
    if (path.startsWith("/v1/events?")) {
      events.push(path);
      return onEvents ? onEvents(path, options) : new Promise(() => {});
    }
    return handle(path, options);
  };
  let nextTimerId = 0;
  const schedule = (fn, delay) => {
    const id = ++nextTimerId;
    timers.push({id, fn, delay});
    return id;
  };
  const cancelTimer = id => {
    clearedTimers.add(id);
    const idx = timers.findIndex(t => t.id === id);
    if (idx >= 0) timers.splice(idx, 1);
  };
  const TestURL = class extends URL {
    static createObjectURL(blob) {
      const url = `blob:test/${createdBlobs.length + 1}`;
      createdBlobs.push({url, blob, type: blob.type});
      return url;
    }
    static revokeObjectURL(url) {
      revokedUrls.push(url);
    }
  };
  vm.runInNewContext(script, {
    window, history, document, fetch, crypto: webcrypto, AbortController,
    URL: TestURL, URLSearchParams, Blob, TextDecoder, setTimeout: schedule, clearTimeout: cancelTimer
  });
  return {
    browser: window.cordisBrowser,
    uploadFile: window.cordisBrowser.uploadFile,
    apiJson: window.cordisBrowser.apiJson,
    window, document, dialogs, events,
    timers: new Proxy(timers, {
      get(target, prop) {
        if (prop === "shift") return () => target.shift()?.fn;
        if (typeof prop === "string" && /^\d+$/.test(prop)) return target[Number(prop)]?.fn;
        return Reflect.get(target, prop);
      }
    }),
    rawTimers: timers,
    clearedTimers,
    createdBlobs,
    revokedUrls
  };
}

function makeMiniDom() {
  const voidTags = new Set(["BR", "HR", "IMG", "INPUT", "META", "LINK", "SOURCE", "AREA", "BASE", "COL", "EMBED", "PARAM", "TRACK", "WBR"]);

  function decodeEntities(s) {
    return String(s)
      .replace(/&nbsp;/g, "\u00a0")
      .replace(/&middot;/g, "·")
      .replace(/&amp;/g, "&")
      .replace(/&lt;/g, "<")
      .replace(/&gt;/g, ">")
      .replace(/&quot;/g, '"')
      .replace(/&#39;/g, "'");
  }

  function parseHtmlInto(parent, html) {
    parent.children = [];
    parent._text = "";
    const src = String(html || "");
    const tokenRe = /<!--[\s\S]*?-->|<\/([a-zA-Z0-9_-]+)\s*>|<([a-zA-Z0-9_-]+)((?:\s+[^<>]*?)?)(\/?)>|([^<]+)/g;
    const stack = [parent];
    let m;
    while ((m = tokenRe.exec(src)) !== null) {
      const cur = stack[stack.length - 1];
      if (m[5] != null) {
        cur.append(makeNode("#text", decodeEntities(m[5])));
        continue;
      }
      if (m[1]) {
        const closeTag = m[1].toUpperCase();
        for (let i = stack.length - 1; i >= 1; i--) {
          if (stack[i].tagName === closeTag) {
            stack.length = i;
            break;
          }
        }
        continue;
      }
      if (m[2]) {
        const tag = m[2].toUpperCase();
        const node = makeNode(tag);
        const attrSrc = m[3] || "";
        const attrRe = /([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?/g;
        let am;
        while ((am = attrRe.exec(attrSrc)) !== null) {
          const k = am[1];
          const v = am[2] ?? am[3] ?? am[4] ?? "";
          if (k === "class") node.className = v;
          else if (k === "id") node.id = v;
          else if (k === "type") node.type = v;
          else if (k === "value") node.value = decodeEntities(v);
          else if (k === "href") node.href = decodeEntities(v);
          else if (k === "title") node.title = decodeEntities(v);
          else if (k === "hidden") node.hidden = true;
          else if (k === "disabled") node.disabled = true;
          else if (k === "checked") node.checked = true;
          node.setAttribute(k, decodeEntities(v));
        }
        cur.append(node);
        if (!m[4] && !voidTags.has(tag)) stack.push(node);
      }
    }
  }

  function serializeNode(n) {
    if (n.nodeType === 3) return n._text;
    const tag = n.tagName.toLowerCase();
    const parts = [];
    if (n.id) parts.push(`id="${n.id}"`);
    if (n.className) parts.push(`class="${n.className}"`);
    for (const [k, v] of Object.entries(n._attrs)) {
      if (k === "id" || k === "class") continue;
      parts.push(`${k}="${String(v).replace(/"/g, "&quot;")}"`);
    }
    const open = parts.length ? `<${tag} ${parts.join(" ")}>` : `<${tag}>`;
    if (voidTags.has(n.tagName)) return open;
    return `${open}${n.children.map(serializeNode).join("")}</${tag}>`;
  }

  function matchesPart(el, part) {
    if (el.nodeType !== 1) return false;
    let rest = part.trim();
    if (!rest) return false;
    const attrMatches = [];
    rest = rest.replace(/\[([^\]]+)\]/g, (_, expr) => {
      attrMatches.push(expr);
      return "";
    });
    const idMatch = rest.match(/#([a-zA-Z0-9_-]+)/);
    if (idMatch) {
      if (el.id !== idMatch[1]) return false;
      rest = rest.replace(idMatch[0], "");
    }
    const classes = [];
    rest = rest.replace(/\.([a-zA-Z0-9_-]+)/g, (_, c) => {
      classes.push(c);
      return "";
    });
    const tag = rest.trim().toUpperCase();
    if (tag && tag !== "*" && el.tagName !== tag) return false;
    for (const c of classes) if (!el.classList.contains(c)) return false;
    for (const expr of attrMatches) {
      const eqIdx = expr.indexOf("=");
      if (eqIdx < 0) {
        const k = expr.trim();
        if (k === "hidden") { if (!el.hidden) return false; }
        else if (k === "disabled") { if (!el.disabled) return false; }
        else if (el.getAttribute(k) == null) return false;
      } else {
        const k = expr.slice(0, eqIdx).trim();
        const v = expr.slice(eqIdx + 1).trim().replace(/^["']|["']$/g, "");
        const actual = k === "type" ? el.type : el.getAttribute(k);
        if (actual !== v) return false;
      }
    }
    return true;
  }

  function matchesSelector(el, selector) {
    return selector.split(",").some(group => {
      const parts = group.trim().split(/\s+/).filter(Boolean);
      if (!parts.length || !matchesPart(el, parts[parts.length - 1])) return false;
      let cur = el.parentNode;
      for (let i = parts.length - 2; i >= 0; i--) {
        let matched = false;
        while (cur && cur.nodeType === 1) {
          if (matchesPart(cur, parts[i])) { matched = true; cur = cur.parentNode; break; }
          cur = cur.parentNode;
        }
        if (!matched) return false;
      }
      return true;
    });
  }

  function makeNode(tag, text = "") {
    const isText = tag === "#text";
    const classSet = new Set();
    const attrs = {};
    const listeners = new Map();
    const node = {
      nodeType: isText ? 3 : 1,
      tagName: isText ? "#TEXT" : tag.toUpperCase(),
      id: "",
      type: "",
      name: "",
      value: "",
      href: "",
      title: "",
      hidden: false,
      disabled: false,
      checked: false,
      tabIndex: 0,
      get contentEditable() { return attrs.contenteditable ?? "inherit"; },
      set contentEditable(v) { attrs.contenteditable = String(v); },
      spellcheck: false,
      scrollTop: 0,
      scrollHeight: 1000,
      clientHeight: 500,
      offsetWidth: 220,
      offsetHeight: 38,
      dataset: {},
      style: {
        setProperty(k, v) { this[k] = String(v); },
        removeProperty(k) { delete this[k]; }
      },
      children: [],
      parentNode: null,
      _attrs: attrs,
      _text: String(text ?? ""),
      get attributes() { return Object.entries(attrs).map(([name, value]) => ({name, value})); },
      get nodeValue() { return isText ? this._text : null; },
      set nodeValue(v) { if (isText) this._text = String(v ?? ""); },
      get childNodes() { return this.children; },
      get firstChild() { return this.children[0] || null; },
      get firstElementChild() { return this.children.find(c => c.nodeType === 1) || null; },
      get parentElement() { return this.parentNode?.nodeType === 1 ? this.parentNode : null; },
      after(...nodes) {
        if (!this.parentNode) return;
        const arr = this.parentNode.children;
        const idx = arr.indexOf(this);
        if (idx < 0) return;
        const wrapped = nodes.map(n => typeof n === "string" ? makeNode("#text", n) : n);
        for (const w of wrapped) w.parentNode = this.parentNode;
        arr.splice(idx + 1, 0, ...wrapped);
      },
      before(...nodes) {
        if (!this.parentNode) return;
        const arr = this.parentNode.children;
        const idx = arr.indexOf(this);
        if (idx < 0) return;
        const wrapped = nodes.map(n => typeof n === "string" ? makeNode("#text", n) : n);
        for (const w of wrapped) w.parentNode = this.parentNode;
        arr.splice(idx, 0, ...wrapped);
      },
      get isConnected() {
        let p = this;
        while (p) { if (p === body) return true; p = p.parentNode; }
        return false;
      },
      get className() { return Array.from(classSet).join(" "); },
      set className(val) {
        classSet.clear();
        for (const c of String(val || "").split(/\s+/).filter(Boolean)) classSet.add(c);
      },
      classList: {
        add(...cs) { for (const c of cs) classSet.add(c); },
        remove(...cs) { for (const c of cs) classSet.delete(c); },
        contains(c) { return classSet.has(c); },
        toggle(c, force) {
          const on = force === undefined ? !classSet.has(c) : Boolean(force);
          if (on) classSet.add(c); else classSet.delete(c);
          return on;
        }
      },
      get textContent() {
        if (isText) return this._text;
        return this.children.length ? this.children.map(c => c.textContent).join("") : this._text;
      },
      set textContent(v) {
        this._text = String(v ?? "");
        if (!isText) this.children = [];
      },
      get innerText() { return this.textContent; },
      get innerHTML() {
        return this.children.map(serializeNode).join("");
      },
      set innerHTML(html) {
        parseHtmlInto(this, html);
      },
      get content() { return this; },
      setAttribute(k, v) {
        attrs[k] = String(v);
        if (k === "id") this.id = String(v);
        else if (k === "class") this.className = String(v);
        else if (k === "type") this.type = String(v);
        else if (k.startsWith("data-")) {
          const camel = k.slice(5).replace(/-([a-z])/g, (_, ch) => ch.toUpperCase());
          this.dataset[camel] = String(v);
        }
      },
      getAttribute(k) {
        if (k === "id") return this.id || null;
        if (k === "class") return this.className || null;
        if (k.startsWith("data-")) {
          const camel = k.slice(5).replace(/-([a-z])/g, (_, ch) => ch.toUpperCase());
          if (this.dataset[camel] !== undefined) return String(this.dataset[camel]);
        }
        return Object.prototype.hasOwnProperty.call(attrs, k) ? attrs[k] : null;
      },
      hasAttribute(k) { return this.getAttribute(k) !== null; },
      removeAttribute(k) { delete attrs[k]; },
      append(...nodes) {
        for (const n of nodes) {
          if (n == null) continue;
          if (n.nodeType === 11) {
            this.append(...n.children);
            n.children = [];
            continue;
          }
          const child = typeof n === "string" ? makeNode("#text", n) : n;
          if (child.parentNode && child.parentNode !== this) {
            const idx = child.parentNode.children.indexOf(child);
            if (idx >= 0) child.parentNode.children.splice(idx, 1);
          }
          child.parentNode = this;
          this.children.push(child);
        }
      },
      prepend(...nodes) {
        for (const n of [...nodes].reverse()) {
          if (n == null) continue;
          const child = typeof n === "string" ? makeNode("#text", n) : n;
          child.parentNode = this;
          this.children.unshift(child);
        }
      },
      replaceChildren(...nodes) {
        this.children = [];
        this.append(...nodes);
      },
      replaceWith(...nodes) {
        if (!this.parentNode) return;
        const arr = this.parentNode.children;
        const idx = arr.indexOf(this);
        if (idx < 0) return;
        const wrapped = nodes.map(n => typeof n === "string" ? makeNode("#text", n) : n);
        for (const w of wrapped) w.parentNode = this.parentNode;
        arr.splice(idx, 1, ...wrapped);
        this.parentNode = null;
      },
      remove() {
        if (!this.parentNode) return;
        const idx = this.parentNode.children.indexOf(this);
        if (idx >= 0) this.parentNode.children.splice(idx, 1);
        this.parentNode = null;
      },
      contains(other) {
        let cur = other;
        while (cur) { if (cur === this) return true; cur = cur.parentNode; }
        return false;
      },
      closest(sel) {
        let cur = this;
        while (cur && cur.nodeType === 1) {
          if (matchesSelector(cur, sel)) return cur;
          cur = cur.parentNode;
        }
        return null;
      },
      querySelectorAll(sel) {
        const out = [];
        const walk = el => {
          for (const c of el.children) {
            if (c.nodeType !== 1) continue;
            if (matchesSelector(c, sel)) out.push(c);
            walk(c);
          }
        };
        walk(this);
        return out;
      },
      querySelector(sel) { return this.querySelectorAll(sel)[0] || null; },
      addEventListener(type, fn) {
        if (!listeners.has(type)) listeners.set(type, new Set());
        listeners.get(type).add(fn);
      },
      removeEventListener(type, fn) { listeners.get(type)?.delete(fn); },
      dispatchEvent(ev) {
        ev.target = ev.target || this;
        let cur = this;
        while (cur) {
          const set = cur._listeners?.get(ev.type);
          if (set) for (const fn of set) fn(ev);
          if (!ev.bubbles) break;
          cur = cur.parentNode;
        }
        return true;
      },
      _listeners: listeners,
      getBoundingClientRect() { return {left: 420, top: 180, right: 640, bottom: 210, width: 220, height: 30}; },
      focus() {},
      scrollIntoView() {},
      click() { if (typeof this.onclick === "function") this.onclick({preventDefault() {}, stopPropagation() {}, detail: 1}); }
    };
    return node;
  }

  const body = makeNode("body");
  const documentElement = {clientWidth: 1440, scrollWidth: 1440};
  const docListeners = new Map();
  const document = {
    body,
    documentElement,
    activeElement: null,
    createElement: tag => makeNode(tag),
    createTextNode: text => makeNode("#text", text),
    createDocumentFragment: () => {
      const f = makeNode("#fragment");
      f.nodeType = 11;
      return f;
    },
    getElementById: id => body.querySelector(`#${id}`),
    querySelector: sel => body.querySelector(sel),
    querySelectorAll: sel => body.querySelectorAll(sel),
    addEventListener(type, fn) {
      if (!docListeners.has(type)) docListeners.set(type, new Set());
      docListeners.get(type).add(fn);
    },
    removeEventListener(type, fn) { docListeners.get(type)?.delete(fn); },
    dispatchEvent(ev) {
      const set = docListeners.get(ev.type);
      if (set) for (const fn of set) fn(ev);
    },
    execCommand() { return true; },
    queryCommandState() { return false; }
  };
  return {document, body, makeNode};
}


test("a terminal run before listener registration reconciles to its transcript", async () => {
  let reads = 0;
  const {browser} = client((path, options) => {
    assert.equal(options.headers.Authorization, "Bearer first");
    if (path === "/v1/threads") return Response.json({thread: {id: 1}});
    if (path === "/v1/threads/1") return Response.json({head: ++reads});
    if (path === "/v1/threads/1/runs") return Response.json({run: {id: "fast"}});
    if (path === "/v1/runs/fast") return Response.json({run: {status: "completed"}});
    assert.fail(path);
  });
  assert.equal((await browser.runTurn(false, {text: "hello"})).head, 2);
});

test("a rejected bearer can pair again and writes are issued once", async () => {
  const auth = [];
  const {window, apiJson} = client((path, options) => {
    auth.push(options.headers.Authorization);
    return auth.length === 1 ? new Response("", {status: 401}) : Response.json({threads: []});
  });
  await assert.rejects(apiJson("POST", "/v1/threads", {title: "first"}), /401/);
  window.location.hash = "#ticket=second";
  await apiJson("GET", "/v1/threads");
  assert.deepEqual(auth, ["Bearer first", "Bearer second"]);
});

test("previews validate PDF bytes and closing a pending source keeps the viewer closed", async () => {
  let finish;
  let bytes = "not a PDF";
  const {browser, dialogs} = client(path => {
    if (path === "/v1/threads/1") return Response.json({thread: {id: 1}});
    if (path === "/v1/threads/1/sources/open") return Response.json({name: "sample.pdf", "content-url": "/file"});
    assert.equal(path, "/file");
    return bytes === null ? new Promise(resolve => { finish = resolve; })
                          : new Response(bytes, {headers: {"Content-Type": "application/pdf"}});
  });
  await assert.rejects(browser.openSource({op: "cases/open-file"}), /Open a case first/);
  browser.setSelectedThreadId(1);
  await browser.openSource({});
  assert.equal(dialogs[0].children.some(el => el.tag === "iframe"), false);
  bytes = "%PDF-1.7";
  await browser.openSource({});
  assert.ok(dialogs[1].children.some(el => el.tag === "iframe"));
  bytes = null;
  const pending = browser.openSource({});
  while (!finish) await new Promise(resolve => setImmediate(resolve));
  await browser.closeSource();
  finish(new Response("%PDF-1.7", {headers: {"Content-Type": "application/pdf"}}));
  await pending;
  assert.equal(dialogs.length, 2);
});

test("initial SSE cursor precedes snapshots and stays fixed across reconnects", async () => {
  let stateCalls = 0;
  let closeFirstStream;
  const {apiJson, events, timers, rawTimers} = client(
    path => {
      if (path === "/v1/state") {
        stateCalls++;
        return Response.json({thread: null, messages: [], cursor: stateCalls === 1 ? 65 : 999});
      }
      assert.fail(path);
    },
    {
      health: () => Response.json({cursor: 42}),
      onEvents() {
        if (events.length === 1) {
          const stream = new ReadableStream({
            start(controller) {
              closeFirstStream = () => controller.close();
            }
          });
          return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
        }
        return new Promise(() => {});
      }
    }
  );
  await apiJson("GET", "/v1/state");
  assert.deepEqual(events, ["/v1/events?after=42&local_ui=true"]);
  // Subsequent state fetch with higher cursor must never jump lastCursor mid-stream.
  await apiJson("GET", "/v1/state");
  closeFirstStream();
  while (!rawTimers.some(t => t.delay < 45000)) await new Promise(resolve => setImmediate(resolve));
  timers.shift()();
  while (events.length < 2) await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(events, ["/v1/events?after=42&local_ui=true", "/v1/events?after=42&local_ui=true"]);
});

test("concurrent initial commands wait for one cursor and a fresh pairing starts at its own zero", async () => {
  const calls = [];
  let seed;
  let healthCalls = 0;
  const {apiJson, window, events} = client((path, options) => {
    calls.push(path);
    if (path === "/v1/threads" && options.headers.Authorization === "Bearer first") {
      return new Response("", {status: 401});
    }
    return Response.json({});
  }, {health: () => ++healthCalls === 1 ? new Promise(resolve => { seed = resolve; })
                                       : Response.json({cursor: 0})});
  const first = [apiJson("GET", "/v1/presentation"), apiJson("GET", "/v1/state")];
  while (!seed) await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(calls, []);
  assert.deepEqual(events, []);
  seed(Response.json({cursor: 68}));
  await Promise.all(first);
  assert.equal(healthCalls, 1);
  assert.deepEqual(events, ["/v1/events?after=68&local_ui=true"]);
  await assert.rejects(apiJson("GET", "/v1/threads"), /401/);
  window.location.hash = "#ticket=second";
  await apiJson("GET", "/v1/presentation");
  assert.deepEqual(events, ["/v1/events?after=68&local_ui=true", "/v1/events?after=0&local_ui=true"]);
});

test("a failed health read does not replay old events and the next command retries", async () => {
  let reads = 0;
  const {apiJson, events} = client(() => Response.json({}), {
    health: () => ++reads === 1 ? new Response("", {status: 503}) : Response.json({cursor: 7})
  });
  await assert.rejects(apiJson("GET", "/v1/presentation"), /503/);
  assert.deepEqual(events, []);
  await apiJson("GET", "/v1/presentation");
  assert.deepEqual(events, ["/v1/events?after=7&local_ui=true"]);
});

test("run.prompt arriving over SSE before HTTP 202 is buffered and delivered once without duplication", async () => {
  let pushSse;
  let resolveAdmit;
  const encoder = new TextEncoder();
  const {browser} = client(
    (path, options) => {
      if (path === "/v1/threads" && options.method === "POST") return Response.json({thread: {id: 1, title: "T"}});
      if (path === "/v1/threads/1") return Response.json({thread: {id: 1, title: "T"}, head: 2, messages: [{role: "user", content: "hi", turn: 1}]});
      if (path === "/v1/threads/1/runs") return new Promise(resolve => { resolveAdmit = resolve; });
      if (path === "/v1/runs/race-1") return Response.json({run: {id: "race-1", status: "running"}});
      assert.fail(path);
    },
    {
      onEvents() {
        const stream = new ReadableStream({
          start(controller) {
            pushSse = (eventName, payload) => {
              controller.enqueue(encoder.encode(`event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`));
            };
          }
        });
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );
  const received = [];
  const turn = browser.runTurn(false, {text: "hi"}, ev => received.push(ev));
  while (!resolveAdmit || !pushSse) await new Promise(resolve => setImmediate(resolve));
  // Deliver run.prompt and an early delta BEFORE POST /runs responds 202.
  pushSse("run.prompt", {"run-id": "race-1", payload: {thread: {id: 1, title: "T"}, turn: 1, message: {role: "user", content: "hi"}}});
  pushSse("run.delta", {"run-id": "race-1", payload: {text: "Hello"}});
  await new Promise(resolve => setTimeout(resolve, 10));
  resolveAdmit(Response.json({run: {id: "race-1", status: "queued"}}, {status: 202}));
  await new Promise(resolve => setTimeout(resolve, 15));
  pushSse("run.completed", {"run-id": "race-1", payload: {}});
  const result = await turn;
  assert.equal(result.head, 2);
  assert.deepEqual(received.map(e => e.type), ["thread", "prompt", "delta"]);
  assert.equal(received[1].message.content, "hi");
  assert.equal(received[2].text, "Hello");
});

test("missed run.prompt is synthesized when GET /v1/runs/:id reports running and late SSE prompt is deduplicated", async () => {
  let pushSse;
  let threadReads = 0;
  const encoder = new TextEncoder();
  const {browser} = client(
    path => {
      if (path === "/v1/threads/3") {
        threadReads++;
        if (threadReads === 1) return Response.json({thread: {id: 3, title: "Existing"}, head: 1, messages: []});
        return Response.json({
          thread: {id: 3, title: "Existing"},
          head: 2,
          messages: [{role: "user", content: "hello", turn: 1}],
          pending: true
        });
      }
      if (path === "/v1/threads/3/runs") return Response.json({run: {id: "synth-1", status: "queued"}}, {status: 202});
      if (path === "/v1/runs/synth-1") return Response.json({run: {id: "synth-1", status: "running"}});
      assert.fail(path);
    },
    {
      onEvents() {
        const stream = new ReadableStream({
          start(controller) {
            pushSse = (eventName, payload) => {
              controller.enqueue(encoder.encode(`event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`));
            };
          }
        });
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );
  browser.setSelectedThreadId(3);
  const received = [];
  const turn = browser.runTurn(false, {text: "hello"}, ev => received.push(ev));
  while (!received.some(e => e.type === "prompt")) await new Promise(resolve => setImmediate(resolve));
  const promptEvent = received.find(e => e.type === "prompt");
  assert.equal(promptEvent.pending, true);
  assert.equal(promptEvent.messages.length, 1);
  // A late SSE run.prompt must not emit a duplicate prompt event.
  pushSse("run.prompt", {"run-id": "synth-1", payload: {thread: {id: 3, title: "Existing"}, turn: 1, message: {role: "user", content: "hello"}}});
  pushSse("run.completed", {"run-id": "synth-1", payload: {}});
  await turn;
  assert.equal(received.filter(e => e.type === "prompt").length, 1);
});

test("stale SSE reconnect timer after 401 cannot reuse old cursor and selectedThreadId stays synced", async () => {
  let closeFirstStream;
  let healthCalls = 0;
  let resolveSecondHealth;
  const requestedPaths = [];
  const {browser, apiJson, window, events, rawTimers, clearedTimers} = client(
    (path, options) => {
      requestedPaths.push(path);
      if (path === "/v1/threads/7" && options.headers.Authorization === "Bearer first") {
        return Response.json({thread: {id: 7, title: "Saved"}, head: 1, messages: []});
      }
      if (path === "/v1/threads" && options.headers.Authorization === "Bearer first") {
        return new Response("", {status: 401});
      }
      if (path === "/v1/threads/7" && options.headers.Authorization === "Bearer second") {
        return Response.json({thread: {id: 7, title: "Saved"}, head: 1, messages: []});
      }
      if (path === "/v1/state") return Response.json({thread: null, messages: []});
      return Response.json({threads: []});
    },
    {
      health() {
        healthCalls++;
        if (healthCalls === 1) return Response.json({cursor: 900});
        return new Promise(resolve => { resolveSecondHealth = resolve; });
      },
      onEvents() {
        if (events.length === 1) {
          const stream = new ReadableStream({
            start(controller) { closeFirstStream = () => controller.close(); }
          });
          return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
        }
        return new Promise(() => {});
      }
    }
  );
  browser.setSelectedThreadId(7);
  await apiJson("GET", "/v1/threads/7");
  assert.deepEqual(events, ["/v1/events?after=900&local_ui=true"]);
  closeFirstStream();
  while (!rawTimers.some(t => t.delay < 45000)) await new Promise(resolve => setImmediate(resolve));
  const staleTimer = rawTimers[0];
  await assert.rejects(apiJson("GET", "/v1/threads"), /401/);
  assert.ok(clearedTimers.has(staleTimer.id), "401 must cancel pending reconnect timer");
  window.location.hash = "#ticket=second";
  const secondState = apiJson("GET", `/v1/threads/${browser.getSelectedThreadId()}`);
  while (!resolveSecondHealth) await new Promise(resolve => setImmediate(resolve));
  // Even if the stale timer callback runs before /v1/health resolves, it must be ignored.
  staleTimer.fn();
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(events, ["/v1/events?after=900&local_ui=true"]);
  resolveSecondHealth(Response.json({cursor: 5}));
  const stateResult = await secondState;
  assert.equal(stateResult.thread.id, 7, "selectedThreadId stays preserved across 401 re-pairing");
  assert.deepEqual(events, ["/v1/events?after=900&local_ui=true", "/v1/events?after=5&local_ui=true"]);
});

test("Save copy uses application/octet-stream blob with noopener noreferrer and revokes all URLs", async () => {
  let contentType = "application/xml; charset=utf-8";
  let body = "<root><script>alert(1)</script></root>";
  let filename = "note.xml";
  const {browser, dialogs, createdBlobs, revokedUrls} = client(path => {
    if (path === "/v1/threads/1/sources/open") return Response.json({name: filename, "content-url": "/file", page: 2});
    if (path === "/file") return new Response(body, {headers: {"Content-Type": contentType}});
    assert.fail(path);
  });
  browser.setSelectedThreadId(1);
  await browser.openSource({});
  const xmlDialog = dialogs[0];
  const xmlLink = xmlDialog.children.find(el => el.tag === "a");
  assert.equal(xmlLink.download, "note.xml");
  assert.equal(xmlLink.rel, "noopener noreferrer");
  assert.equal(createdBlobs.length, 1, "active XML content must not get an application/xml blob URL");
  assert.equal(createdBlobs[0].type, "application/octet-stream");
  assert.equal(xmlLink.href, createdBlobs[0].url);
  assert.equal(xmlDialog.children.some(el => el.tag === "iframe" || el.tag === "img"), false);
  xmlDialog.close();
  assert.deepEqual(revokedUrls, [createdBlobs[0].url]);

  // Valid PDF creates a separate preview URL and octet-stream Save copy URL, and revokes both on close.
  contentType = "application/pdf";
  body = "%PDF-1.7";
  filename = "doc.pdf";
  await browser.openSource({});
  const pdfDialog = dialogs[1];
  const pdfLink = pdfDialog.children.find(el => el.tag === "a");
  const pdfFrame = pdfDialog.children.find(el => el.tag === "iframe");
  assert.equal(createdBlobs.length, 3);
  assert.equal(createdBlobs[1].type, "application/pdf");
  assert.equal(createdBlobs[2].type, "application/octet-stream");
  assert.equal(pdfFrame.src, createdBlobs[1].url + "#page=2");
  assert.equal(pdfLink.href, createdBlobs[2].url);
  assert.equal(pdfLink.rel, "noopener noreferrer");
  pdfDialog.close();
  assert.ok(revokedUrls.includes(createdBlobs[1].url));
  assert.ok(revokedUrls.includes(createdBlobs[2].url));
});

test("uploadBrowserFile reports index/count, sends attachments UUIDs, and stop aborts in-flight uploads", async () => {
  let uploadSignal = null;
  let hangUpload = false;
  let uploadedCount = 0;
  let lastRunBody = null;
  const {browser} = client((path, options) => {
    if (path === "/v1/threads/1") return Response.json({thread: {id: 1}, head: 1});
    if (path.startsWith("/v1/workspace/files?")) {
      uploadSignal = options.signal;
      if (hangUpload) {
        return new Promise((_, reject) => {
          options.signal.addEventListener("abort", () => reject(new DOMException("Aborted", "AbortError")));
        });
      }
      return Response.json({uuid: `u-${++uploadedCount}`}, {status: 201});
    }
    if (path === "/v1/threads/1/runs") {
      lastRunBody = JSON.parse(options.body);
      return Response.json({run: {id: "u-1"}});
    }
    if (path === "/v1/runs/u-1") return Response.json({run: {status: "completed"}});
    assert.fail(path);
  });
  browser.setSelectedThreadId(1);
  const uploads = [];
  const files = [
    {name: "a.txt", size: 10},
    {name: "b.txt", size: 20}
  ];
  await browser.runTurn(false, {text: "with files", browserFiles: files}, ev => {
    if (ev.type === "upload") uploads.push(ev);
  });
  assert.deepEqual(lastRunBody.attachments, ["u-1", "u-2"]);
  assert.equal("staged-attachments" in lastRunBody, false);
  assert.equal(uploads.length, 4);
  assert.deepEqual(uploads.map(u => ({...u})), [
    {type: "upload", name: "a.txt", index: 1, count: 2, bytes: 0, size: 10},
    {type: "upload", name: "a.txt", index: 1, count: 2, bytes: 10, size: 10},
    {type: "upload", name: "b.txt", index: 2, count: 2, bytes: 0, size: 20},
    {type: "upload", name: "b.txt", index: 2, count: 2, bytes: 20, size: 20}
  ]);

  hangUpload = true;
  uploadSignal = null;
  const sending = browser.runTurn(false, {text: "cancel upload", browserFiles: [{name: "big.bin", size: 1000}]});
  while (!uploadSignal) await new Promise(resolve => setImmediate(resolve));
  const stopped = await browser.cancelActive();
  assert.equal(stopped, true);
  assert.equal(uploadSignal.aborted, true);
  await assert.rejects(sending, err => err.reason === "stopped" && /cancelled/i.test(err.message));
});

test("uploadFiles uploads via /v1/workspace/files for case import", async () => {
  let uploadedCount = 0;
  let importReq = null;
  const {browser, apiJson} = client((path, options) => {
    if (path.startsWith("/v1/workspace/files?filename=")) {
      return Response.json({uuid: `case-u-${++uploadedCount}`}, {status: 201});
    }
    if (path === "/v1/cases/42/import") {
      importReq = {method: options.method, body: JSON.parse(options.body)};
      return Response.json({imported: [{uuid: "case-u-1", name: "doc.pdf", path: "doc.pdf"}]});
    }
    assert.fail(path);
  });
  const uuids = await browser.uploadFiles({browserFiles: [{name: "doc.pdf", size: 123}]});
  const res = await apiJson("POST", "/v1/cases/42/import", {attachments: uuids});
  assert.equal(importReq.method, "POST");
  assert.deepEqual(importReq.body, {attachments: ["case-u-1"]});
  assert.equal(res.imported.length, 1);
});

test("structured server error fields (reason, pending, id, status) are preserved", async () => {
  const {browser} = client(path => {
    if (path === "/v1/threads/4") return Response.json({thread: {id: 4}, head: 1});
    if (path === "/v1/threads/4/runs") {
      return new Response(
        JSON.stringify({error: {message: "Thread changed", reason: "thread-advanced", pending: true, id: 4}}),
        {status: 409, headers: {"Content-Type": "application/json"}}
      );
    }
    assert.fail(path);
  });
  browser.setSelectedThreadId(4);
  await assert.rejects(
    browser.runTurn(false, {text: "stale"}),
    err => err.message === "Thread changed"
      && err.reason === "thread-advanced"
      && err.pending === true
      && err.id === 4
      && err.status === 409
  );
});

test("chat.js validates web-sources URLs, opens links in new tab with noopener noreferrer, and guards prompt race", () => {
  // Extract safeWebUrl from chat.js and test it directly.
  const fnMatch = chatScript.match(/function safeWebUrl\([\s\S]*?\n\}/);
  assert.ok(fnMatch, "chat.js must define safeWebUrl");
  const safeWebUrl = vm.runInNewContext(`(${fnMatch[0]})`, {URL});
  assert.equal(safeWebUrl("https://example.org/docs"), "https://example.org/docs");
  assert.equal(safeWebUrl("http://example.org/a?b=1"), "http://example.org/a?b=1");
  assert.equal(safeWebUrl("javascript:alert(1)"), null);
  assert.equal(safeWebUrl("data:text/html,<script>alert(1)</script>"), null);
  assert.equal(safeWebUrl("file:///etc/passwd"), null);
  assert.equal(safeWebUrl("https://user:pass@example.org/"), null);
  assert.equal(safeWebUrl("/relative/path"), null);
  // Both Markdown links and web-sources links use target="_blank" and rel="noopener noreferrer".
  assert.equal((chatScript.match(/link\.target = "_blank";/g) || []).length, 2);
  assert.equal((chatScript.match(/link\.rel = "noopener noreferrer";/g) || []).length, 2);
  assert.ok(chatScript.includes("const safe = safeWebUrl(url);"));
  // Prompt race fallbacks in chat.js.
  assert.ok(chatScript.includes("Array.isArray(event.messages)"));
  assert.ok(chatScript.includes("beginGenerating();"));
  assert.ok(chatScript.includes("clearDraft();"));
});

test("run.stopped sets pending: true for SQLite reconciliation while upload-abort omits pending", async () => {
  let pushSse;
  const encoder = new TextEncoder();
  let uploadSignal = null;
  const {browser} = client(
    (path, options) => {
      if (path === "/v1/threads/2") return Response.json({thread: {id: 2, title: "Stop test"}, head: 1, messages: []});
      if (path === "/v1/threads/2/runs") return Response.json({run: {id: "stop-1", status: "queued"}}, {status: 202});
      if (path === "/v1/runs/stop-1") return Response.json({run: {id: "stop-1", status: "running"}});
      if (path === "/v1/runs/stop-1/cancel") return Response.json({cancelled: true});
      if (path.startsWith("/v1/workspace/files?")) {
        uploadSignal = options.signal;
        return new Promise((_, reject) => {
          options.signal.addEventListener("abort", () => reject(new DOMException("Aborted", "AbortError")));
        });
      }
      assert.fail(path);
    },
    {
      onEvents() {
        const stream = new ReadableStream({
          start(controller) {
            pushSse = (eventName, payload) => {
              controller.enqueue(encoder.encode(`event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`));
            };
          }
        });
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );
  browser.setSelectedThreadId(2);
  const deltas = [];
  const running = browser.runTurn(false, {text: "stream then stop"}, ev => {
    if (ev.type === "delta") deltas.push(ev.text);
  });
  while (!pushSse) await new Promise(resolve => setImmediate(resolve));
  await new Promise(resolve => setTimeout(resolve, 10));
  pushSse("run.delta", {"run-id": "stop-1", payload: {text: "partial"}});
  pushSse("run.stopped", {"run-id": "stop-1", payload: {}});
  await assert.rejects(
    running,
    err => err.reason === "stopped" && err.pending === true && err.id === 2
  );
  assert.deepEqual(deltas, ["partial"]);

  // Upload cancellation must NOT set pending: true since nothing was committed yet.
  uploadSignal = null;
  const uploading = browser.runTurn(false, {text: "cancel upload", browserFiles: [{name: "a.bin", size: 100}]});
  while (!uploadSignal) await new Promise(resolve => setImmediate(resolve));
  await browser.cancelActive();
  await assert.rejects(
    uploading,
    err => err.reason === "stopped" && err.pending === undefined && /cancelled/i.test(err.message)
  );
});

test("upload 401 expiry is not misreported as Upload cancelled and post-final-file stop blocks run submission", async () => {
  // (a) Direct 401 from /v1/workspace/files must preserve the 401 auth error, not "Upload cancelled".
  {
    const {browser} = client(path => {
      if (path === "/v1/threads/1") return Response.json({thread: {id: 1}, head: 1});
      if (path.startsWith("/v1/workspace/files?")) {
        return new Response(JSON.stringify({error: {message: "Unauthorized"}}), {
          status: 401,
          headers: {"Content-Type": "application/json"}
        });
      }
      assert.fail(path);
    });
    browser.setSelectedThreadId(1);
    await assert.rejects(
      browser.runTurn(false, {text: "file", browserFiles: [{name: "a.txt", size: 5}]}),
      err => err.reason !== "stopped" && /Unauthorized|401/i.test(err.message)
    );
  }

  // (b) Concurrent 401 while upload is in-flight must report pairing expiry, not "Upload cancelled".
  {
    let uploadSignal = null;
    const {browser, apiJson} = client((path, options) => {
      if (path === "/v1/threads/1") return Response.json({thread: {id: 1}, head: 1});
      if (path === "/v1/threads") return new Response("", {status: 401});
      if (path.startsWith("/v1/workspace/files?")) {
        uploadSignal = options.signal;
        return new Promise((_, reject) => {
          options.signal.addEventListener("abort", () => reject(options.signal.reason));
        });
      }
      assert.fail(path);
    });
    browser.setSelectedThreadId(1);
    const uploading = browser.runTurn(false, {text: "file", browserFiles: [{name: "a.txt", size: 5}]});
    while (!uploadSignal) await new Promise(resolve => setImmediate(resolve));
    await assert.rejects(apiJson("GET", "/v1/threads"), /401/);
    await assert.rejects(
      uploading,
      err => err.reason !== "stopped" && /expired/i.test(err.message)
    );
  }

  // (c) Stop arriving right after final file upload resolves json() must still abort before POST /runs.
  {
    let resolveJson;
    let runSubmitted = false;
    const {browser} = client(path => {
      if (path === "/v1/threads/1") return Response.json({thread: {id: 1}, head: 1});
      if (path.startsWith("/v1/workspace/files?")) {
        return {
          ok: true,
          status: 201,
          json: () => new Promise(resolve => { resolveJson = resolve; })
        };
      }
      if (path === "/v1/threads/1/runs") {
        runSubmitted = true;
        return Response.json({run: {id: "should-not-happen"}});
      }
      assert.fail(path);
    });
    browser.setSelectedThreadId(1);
    const uploading = browser.runTurn(false, {text: "late cancel", browserFiles: [{name: "last.txt", size: 12}]});
    while (!resolveJson) await new Promise(resolve => setImmediate(resolve));
    const stopped = await browser.cancelActive();
    assert.equal(stopped, true);
    resolveJson({uuid: "u-last"});
    await assert.rejects(
      uploading,
      err => err.reason === "stopped" && err.pending === undefined && /cancelled/i.test(err.message)
    );
    assert.equal(runSubmitted, false, "POST /runs must not be submitted after post-upload cancel");
  }
});

test("chat.js applies presentation CSS via CSP-safe data: URL without breaking baseline :root variables", () => {
  // applyPresentationNow must pass baseline/presentation CSS through intact (not wrapped in @scope (body)),
  // use strict-CSP-safe data:text/css URLs (never blob: URLs which violate style-src 'self' data:;),
  // skip redundant #presentation-style injection, and send only {name} over the native bridge.
  const applyPresMatch = chatScript.match(/async function applyPresentationNow\([\s\S]*?\n\}/);
  assert.ok(applyPresMatch, "chat.js must define applyPresentationNow");
  assert.ok(applyPresMatch[0].includes('"data:text/css;charset=utf-8," + encodeURIComponent(css)'), "must use CSP-safe data:text/css URL");
  assert.equal(applyPresMatch[0].includes("createObjectURL"), false, "must NOT create blob: stylesheets under style-src 'self' data:;");
  assert.ok(applyPresMatch[0].includes('byId("presentation-style")'), "must detect pre-injected #presentation-style");
  assert.ok(applyPresMatch[0].includes("setPresentation?.(name ? {name} : {})"), "must strip css from native setPresentation");
  assert.equal(applyPresMatch[0].includes("@scope"), false);
});

test("native reloadPlugins uses native bridge when nativeReload=true, and ticket-only falls back to HTTP", async () => {
  const {window, browser} = client((path) => {
    if (path === "/v1/plugins/reload") return Response.json({reloaded: ["client-route"]});
    return Response.json({});
  });
  window.location = {hostname: "127.0.0.1", hash: "", pathname: "/", search: ""};
  window.cordisNative = {
    bootstrap: async () => ({
      platform: "macos",
      capabilities: {nativePicker: true, nativeSourcePreview: true, nativeReload: true, nativeStaging: true},
      token: "desk-tok"
    }),
    reloadPlugins: async () => ({reloaded: ["native-route"]}),
    clearFiles: async () => true,
    setDropEnabled: () => {}
  };
  assert.deepEqual((await browser.reloadPlugins()).reloaded, ["native-route"]);
  assert.equal(window.cordisBrowser.canUseNativeDrop(), true);

  // Ticket-only / non-admin native session (no token, nativeReload: false) falls back cleanly to HTTP client routes & browser drop.
  const ticketClient = client((path) => {
    if (path === "/v1/plugins/reload") return Response.json({reloaded: ["client-fallback"]});
    return Response.json({});
  });
  ticketClient.window.location = {hostname: "127.0.0.1", hash: "#ticket=t1", pathname: "/", search: ""};
  ticketClient.window.cordisNative = {
    bootstrap: async () => ({
      platform: "macos",
      capabilities: {nativePicker: true, nativeSourcePreview: true, nativeReload: false, nativeStaging: true}
    }),
    reloadPlugins: async () => { throw new Error("must not invoke native reloadPlugins when nativeReload=false"); },
    clearFiles: async () => true,
    setDropEnabled: () => {}
  };
  assert.deepEqual(Array.from((await ticketClient.browser.reloadPlugins()).reloaded), ["client-fallback"]);
  assert.equal(ticketClient.window.cordisBrowser.canUseNativeDrop(), false);
});

test("rejected native token on 401 does not block #ticket= pairing recovery", async () => {
  const seenAuth = [];
  const {window, apiJson} = client((path, options) => {
    seenAuth.push(options.headers.Authorization);
    if (options.headers.Authorization === "Bearer stale-native") {
      return new Response("", {status: 401});
    }
    return Response.json({threads: []});
  });
  window.location = {hostname: "127.0.0.1", hash: "", pathname: "/", search: ""};
  window.cordisNative = {
    bootstrap: async () => ({
      platform: "macos",
      capabilities: {nativePicker: true, nativeSourcePreview: true, nativeReload: true, nativeStaging: true},
      token: "stale-native"
    }),
    clearFiles: async () => true,
    setDropEnabled: () => {}
  };
  await assert.rejects(apiJson("GET", "/v1/threads"), /401/);
  window.location.hash = "#ticket=recovered-ticket";
  const res = await apiJson("GET", "/v1/threads");
  assert.deepEqual(Array.from(res.threads), []);
  assert.deepEqual(seenAuth, ["Bearer stale-native", "Bearer recovered-ticket"]);
});

test("uploadBrowserFile propagates body-read AbortError and rejects missing uuid without emitting completion", async () => {
  const events1 = [];
  const abortErr = Object.assign(new Error("aborted"), {name: "AbortError"});
  const c1 = client((path) => {
    if (path.startsWith("/v1/workspace/files")) {
      return {ok: true, status: 201, json: async () => { throw abortErr; }};
    }
    return Response.json({});
  });
  await c1.apiJson("GET", "/v1/presentation");
  await assert.rejects(
    c1.uploadFile({name: "a.txt", size: 5}, ev => events1.push(ev)),
    /aborted/
  );
  assert.equal(events1.length, 1, "Must only emit initial 0-byte progress before abort");

  const events2 = [];
  const c2 = client((path) => {
    if (path.startsWith("/v1/workspace/files")) {
      return Response.json({});
    }
    return Response.json({});
  });
  await c2.apiJson("GET", "/v1/presentation");
  await assert.rejects(
    c2.uploadFile({name: "b.txt", size: 5}, ev => events2.push(ev)),
    /missing uuid/
  );
  assert.equal(events2.length, 1, "Must not emit completion when uuid is missing");
});

test("stream.evicted retries failed run-status reconciliation on reconnect until authoritative status settles", async () => {
  const controllers = [];
  let runStatusAttempts = 0;
  const {browser} = client(
    (path, options) => {
      if (path === "/v1/threads" && options.method === "POST") return Response.json({thread: {id: 7, title: "Evict Retry"}});
      if (path === "/v1/threads/7") {
        return Response.json({thread: {id: 7, title: "Evict Retry"}, head: 1, messages: [{role: "assistant", content: "Done"}]});
      }
      if (path === "/v1/threads/7/runs" && options.method === "POST") return Response.json({run: {id: "run-evict", status: "queued"}});
      if (path === "/v1/presentation") return Response.json({name: "Cordis"});
      if (path === "/v1/runs/run-evict") {
        runStatusAttempts++;
        if (runStatusAttempts === 1) return Response.json({run: {id: "run-evict", status: "running"}});
        if (runStatusAttempts === 2) return new Response(JSON.stringify({error: {message: "transient"}}), {status: 503});
        return Response.json({run: {id: "run-evict", status: "completed"}});
      }
      return Response.json({});
    },
    {
      health: () => Response.json({cursor: 1}),
      onEvents() {
        const stream = new ReadableStream({
          start(controller) { controllers.push(controller); }
        });
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );
  const turn = browser.runTurn(false, {text: "Hello"});
  while (controllers.length < 1 || runStatusAttempts < 1) {
    await new Promise(r => setImmediate(r));
  }
  const enc = new TextEncoder();
  controllers[0].enqueue(enc.encode("event: stream.evicted\ndata: " + JSON.stringify({reason: "cursor-pruned", cursor: 5}) + "\n\n"));
  const result = await turn;
  assert.equal(result.thread.id, 7);
  assert.ok(runStatusAttempts >= 3, `Expected retry after 503, saw ${runStatusAttempts} attempts`);
});

test("open-source without a selected thread or case dispatches POST /v1/workspace/sources/open", async () => {
  const calls = [];
  const {browser, dialogs} = client((path, options) => {
    calls.push({method: options.method, path, body: options.body ? JSON.parse(options.body) : null});
    if (path === "/v1/workspace/sources/open") {
      return Response.json({
        uuid: "u-global",
        name: "memo.txt",
        kind: "text",
        text: "Global memo content",
        "content-url": "/v1/workspace/files/u-global/content"
      });
    }
    if (path === "/v1/workspace/files/u-global/content") {
      return new Response("Global memo content", {headers: {"Content-Type": "text/plain; charset=utf-8"}});
    }
    assert.fail(`Unexpected request: ${options.method} ${path}`);
  });
  const preview = await browser.openSource({uuid: "u-global"});
  assert.equal(preview.uuid, "u-global");
  assert.equal(calls[0].method, "POST");
  assert.equal(calls[0].path, "/v1/workspace/sources/open");
  assert.equal(calls[1].path, "/v1/workspace/files/u-global/content");
  assert.equal(dialogs.length, 1);
});

test("computer_use SSE events deliver directly to onEvent listeners with native SSE names", async () => {
  let pushSse;
  const encoder = new TextEncoder();
  const received = [];
  const {browser, apiJson} = client(
    () => Response.json({}),
    {
      onEvents() {
        const stream = new ReadableStream({
          start(controller) {
            pushSse = (eventName, payload) => {
              controller.enqueue(encoder.encode(`event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`));
            };
          }
        });
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );
  browser.onEvent((eventType, payload) => {
    if (eventType.startsWith("computer_use.")) received.push({eventType, payload});
  });
  await apiJson("GET", "/v1/presentation");
  while (!pushSse) await new Promise(r => setImmediate(r));

  pushSse("computer_use.approval.requested", {
    seq: 10,
    payload: {
      approval: {
        id: "apr-1",
        "tool-name": "computer_act",
        action: "ax_press",
        summary: "Press Send in Mail",
        target: {app_name: "Mail", title: "Compose"},
        "expires-at": "2026-11-29T12:05:00Z"
      }
    }
  });
  pushSse("computer_use.approval.resolved", {
    seq: 11,
    payload: {id: "apr-1", decision: "approve_once", "resolved-at": "2026-11-29T12:03:10Z"}
  });
  pushSse("computer_use.status", {
    seq: 12,
    payload: {enabled: true, "approval-mode": "ask-mutating", killed: false, active: true}
  });
  pushSse("computer_use.killed", {
    seq: 13,
    payload: {killed: true, reason: "hotkey", source: "macos-helper"}
  });

  while (received.length < 4) await new Promise(r => setImmediate(r));

  assert.equal(received[0].eventType, "computer_use.approval.requested");
  assert.equal(received[0].payload.approval.id, "apr-1");
  assert.equal(received[0].payload.approval.summary, "Press Send in Mail");

  assert.equal(received[1].eventType, "computer_use.approval.resolved");
  assert.equal(received[1].payload.id, "apr-1");
  assert.equal(received[1].payload.decision, "approve_once");

  assert.equal(received[2].eventType, "computer_use.status");
  assert.equal(received[2].payload.enabled, true);
  assert.equal(received[2].payload.active, true);

  assert.equal(received[3].eventType, "computer_use.killed");
  assert.equal(received[3].payload.killed, true);
  assert.equal(received[3].payload.reason, "hotkey");
});

test("cu methods and direct apiJson dispatch to /v1/computer-use/* HTTP routes", async () => {
  const calls = [];
  const {browser, apiJson} = client((path, options) => {
    const body = options.body ? JSON.parse(options.body) : null;
    calls.push({method: options.method, path, body});
    if (path === "/v1/computer-use/status") {
      return Response.json({enabled: true, "approval-mode": "ask-mutating", killed: false});
    }
    if (path === "/v1/computer-use/policy") {
      return Response.json({enabled: true, "approval-mode": body["approval-mode"]});
    }
    if (path === "/v1/computer-use/permissions/prompt") {
      return Response.json({permissions: {accessibility: true, screen_recording: true}});
    }
    if (path === "/v1/computer-use/approvals") {
      return Response.json({approvals: [{id: "apr/42"}]});
    }
    if (path === "/v1/computer-use/approvals/apr%2F42/decide") {
      return Response.json({id: "apr/42", decision: body.decision});
    }
    if (path === "/v1/computer-use/kill") {
      return Response.json({killed: true, reason: body.reason});
    }
    if (path === "/v1/computer-use/reset-kill") {
      return Response.json({killed: false, enabled: true});
    }
    assert.fail(`Unexpected route: ${options.method} ${path}`);
  });

  const st = await apiJson("GET", "/v1/computer-use/status");
  assert.equal(st.enabled, true);

  const pol = await apiJson("POST", "/v1/computer-use/policy", {enabled: true, "approval-mode": "ask-sensitive"});
  assert.equal(pol["approval-mode"], "ask-sensitive");

  const perms = await browser.cuPromptPermissions({accessibility: true, screen_recording: false});
  assert.equal(perms.permissions.accessibility, true);

  const approvals = await apiJson("GET", "/v1/computer-use/approvals");
  assert.equal(approvals.approvals[0].id, "apr/42");

  const decided = await apiJson("POST", `/v1/computer-use/approvals/${encodeURIComponent("apr/42")}/decide`, {decision: "approve_app_session"});
  assert.equal(decided.decision, "approve_app_session");

  const killed = await apiJson("POST", "/v1/computer-use/kill", {reason: "ui-pill"});
  assert.equal(killed.killed, true);

  const reset = await apiJson("POST", "/v1/computer-use/reset-kill", {});
  assert.equal(reset.killed, false);

  assert.deepEqual(
    calls.map(c => `${c.method} ${c.path}`),
    [
      "GET /v1/computer-use/status",
      "POST /v1/computer-use/policy",
      "POST /v1/computer-use/permissions/prompt",
      "GET /v1/computer-use/approvals",
      "POST /v1/computer-use/approvals/apr%2F42/decide",
      "POST /v1/computer-use/kill",
      "POST /v1/computer-use/reset-kill"
    ]
  );
  assert.deepEqual(calls[1].body, {enabled: true, "approval-mode": "ask-sensitive"});
  assert.deepEqual(calls[2].body, {accessibility: true, screen_recording: false});
  assert.deepEqual(calls[4].body, {decision: "approve_app_session"});
  assert.deepEqual(calls[5].body, {reason: "ui-pill"});
});

test("chat.js renders computer-use approval banner, status pill controls, and formats targets cleanly", () => {
  assert.ok(chatScript.includes("const CU_APPROVAL_BANNER_CSS = `"));
  assert.ok(chatScript.includes('document.createElement("cordis-cu-approval-banner")'));
  assert.ok(chatScript.includes('host.id = "cu-approval-banner-host"'));
  assert.ok(chatScript.includes('decideCurrent("approve_once")'));
  assert.ok(chatScript.includes('decideCurrent("approve_app_session")'));
  assert.ok(chatScript.includes('decideCurrent("deny")'));
  assert.ok(chatScript.includes('"/v1/computer-use/kill"'));
  assert.ok(chatScript.includes('"/v1/computer-use/reset-kill"'));
  assert.ok(chatScript.includes("window.cordisBrowser.cuPromptPermissions()"));
  assert.ok(chatScript.includes("if (error?.status === 404) cuAvailable = false;"));

  const targetMatch = chatScript.match(/function formatCuTarget\([\s\S]*?\n\}/);
  assert.ok(targetMatch, "chat.js must define formatCuTarget");
  const formatCuTarget = vm.runInNewContext(`(${targetMatch[0]})`);
  assert.equal(formatCuTarget({app_name: "Safari", title: "Inbox"}), "Safari · Inbox");
  assert.equal(formatCuTarget({"app-name": "Notes", title: "Notes"}), "Notes");
  assert.equal(formatCuTarget("Finder"), "Finder");
  assert.equal(formatCuTarget(null), "");

  // Allow App (Session) hiding & partial status / version guards.
  assert.ok(chatScript.includes("button[hidden] {\n  display: none !important;\n}"));
  assert.ok(chatScript.includes("ui.allowAppBtn.hidden = !allowApp;"));
  assert.ok(chatScript.includes('if (decision === "approve_app_session" && !canAllowCuApp(current)) return;'));

  const canAllowMatch = chatScript.match(/function canAllowCuApp\([\s\S]*?\n\}/);
  assert.ok(canAllowMatch, "chat.js must define canAllowCuApp");
  const canAllowCuApp = vm.runInNewContext(`(${canAllowMatch[0]})`);
  assert.equal(canAllowCuApp({"can-allow-app": false}), false);
  assert.equal(canAllowCuApp({can_allow_app: false}), false);
  assert.equal(canAllowCuApp({"can-allow-app": true}), true);
  assert.equal(canAllowCuApp({id: "a1"}), true);
  assert.equal(canAllowCuApp(null), false);

  // Partial computer_use.status must not clobber live pending approvals, and approval events bump cuStatusEventVersion.
  assert.ok(chatScript.includes('Object.prototype.hasOwnProperty.call(next, "pending-approvals")'));
  assert.ok(chatScript.includes('Object.prototype.hasOwnProperty.call(next, "pending_approvals")'));
  assert.ok(chatScript.includes('if (hasPending && Array.isArray(incomingPending))'));
  assert.match(chatScript, /eventType === "computer_use\.approval\.requested"[\s\S]*?cuStatusEventVersion\+\+;/);
  assert.match(chatScript, /eventType === "computer_use\.approval\.resolved"[\s\S]*?cuStatusEventVersion\+\+;/);
});

test("cuPromptPermissions and cuSetPolicy prefer native bridge when available and fall back to HTTP POST", async () => {
  // 1. Native desktop shell with master-token capability uses window.cordisNative.cuPromptPermissions / cuSetPolicy.
  const nativeCalls = [];
  const httpCalls = [];
  const nativeClient = client((path, options) => {
    httpCalls.push({method: options.method, path});
    assert.fail(`Unexpected HTTP call when native bridge is available: ${options.method} ${path}`);
  });
  nativeClient.window.location = {hostname: "127.0.0.1", hash: "", pathname: "/", search: ""};
  nativeClient.window.cordisNative = {
    bootstrap: async () => ({
      platform: "macos",
      capabilities: {nativePicker: true, nativeReload: true, nativeStaging: true, nativeOpenExternal: true},
      token: "desk-tok"
    }),
    cuPromptPermissions: async (opts) => {
      nativeCalls.push({method: "cuPromptPermissions", opts: opts ? {...opts} : opts});
      return {permissions: {accessibility: true, screen_recording: true}, route: "native"};
    },
    cuSetPolicy: async (updates) => {
      nativeCalls.push({method: "cuSetPolicy", updates: updates ? {...updates} : updates});
      return {enabled: true, "approval-mode": "ask-mutating", route: "native"};
    },
    clearFiles: async () => true,
    setDropEnabled: () => {}
  };

  const nativePerms = await nativeClient.browser.cuPromptPermissions();
  assert.equal(nativePerms.route, "native");
  assert.equal(nativePerms.permissions.accessibility, true);

  const nativePermsOpts = await nativeClient.browser.cuPromptPermissions({
    accessibility: true,
    screen_recording: false,
    ignored: "nope"
  });
  assert.equal(nativePermsOpts.route, "native");

  const nativePermsKebab = await nativeClient.browser.cuPromptPermissions({
    "screen-recording": true
  });
  assert.equal(nativePermsKebab.route, "native");

  const nativePolicy = await nativeClient.browser.cuSetPolicy({
    enabled: true,
    "approval-mode": "ask-mutating",
    op: "ignored-op"
  });
  assert.equal(nativePolicy.route, "native");

  assert.equal(httpCalls.length, 0);
  assert.deepEqual(nativeCalls, [
    {method: "cuPromptPermissions", opts: {}},
    {method: "cuPromptPermissions", opts: {accessibility: true, screen_recording: false}},
    {method: "cuPromptPermissions", opts: {screen_recording: true}},
    {method: "cuSetPolicy", updates: {enabled: true, "approval-mode": "ask-mutating"}}
  ]);

  // 2. Native desktop shell WITHOUT cuPromptPermissions/cuSetPolicy falls back cleanly to HTTP POST.
  const missingMethodHttp = [];
  const olderNative = client((path, options) => {
    missingMethodHttp.push({method: options.method, path, body: options.body ? JSON.parse(options.body) : null});
    if (path === "/v1/computer-use/permissions/prompt") return Response.json({permissions: {accessibility: false}, route: "http"});
    if (path === "/v1/computer-use/policy") return Response.json({enabled: false, route: "http"});
    assert.fail(`Unexpected path: ${path}`);
  });
  olderNative.window.location = {hostname: "127.0.0.1", hash: "", pathname: "/", search: ""};
  olderNative.window.cordisNative = {
    bootstrap: async () => ({
      platform: "macos",
      capabilities: {nativePicker: true, nativeReload: true, nativeStaging: true},
      token: "desk-tok"
    }),
    clearFiles: async () => true,
    setDropEnabled: () => {}
  };
  assert.equal((await olderNative.browser.cuPromptPermissions()).route, "http");
  assert.equal((await olderNative.browser.cuPromptPermissions({accessibility: false, screen_recording: true})).route, "http");
  assert.equal((await olderNative.browser.cuSetPolicy({enabled: false, persist: true})).route, "http");
  assert.deepEqual(missingMethodHttp, [
    {method: "POST", path: "/v1/computer-use/permissions/prompt", body: {}},
    {method: "POST", path: "/v1/computer-use/permissions/prompt", body: {accessibility: false, screen_recording: true}},
    {method: "POST", path: "/v1/computer-use/policy", body: {enabled: false, persist: true}}
  ]);

  // 3. Ticket-only / non-admin native session (nativeReload: false) falls back to HTTP POST.
  const ticketHttp = [];
  const ticketClient = client((path, options) => {
    ticketHttp.push({method: options.method, path, body: options.body ? JSON.parse(options.body) : null});
    if (path === "/v1/computer-use/permissions/prompt") return Response.json({route: "ticket-http"});
    if (path === "/v1/computer-use/policy") return Response.json({route: "ticket-http-policy"});
    assert.fail(`Unexpected path: ${path}`);
  });
  ticketClient.window.location = {hostname: "127.0.0.1", hash: "#ticket=t1", pathname: "/", search: ""};
  ticketClient.window.cordisNative = {
    bootstrap: async () => ({
      platform: "macos",
      capabilities: {nativePicker: true, nativeReload: false, nativeStaging: true}
    }),
    cuPromptPermissions: async () => { throw new Error("must not call native cuPromptPermissions when nativeReload=false"); },
    cuSetPolicy: async () => { throw new Error("must not call native cuSetPolicy when nativeReload=false"); },
    clearFiles: async () => true,
    setDropEnabled: () => {}
  };
  assert.equal((await ticketClient.browser.cuPromptPermissions()).route, "ticket-http");
  assert.equal((await ticketClient.browser.cuSetPolicy({enabled: true})).route, "ticket-http-policy");
  assert.equal(ticketHttp.length, 2);
});

test("unified web source drawer opens in native shells with openExternalFile and renders text chunks without content-url", async () => {
  const externalCalls = [];
  const chunkCalls = [];
  const {browser, window, dialogs} = client(path => {
    if (path === "/v1/workspace/sources/open") {
      return Response.json({
        uuid: "u-docx",
        kind: "docx",
        name: "brief.docx",
        quote: "Key clause",
        "passage-text": "Extracted DOCX clause",
        "content-url": "/v1/workspace/files/u-docx/content"
      });
    }
    if (path === "/v1/workspace/files/u-docx/content") {
      return new Response("PK...", {headers: {"Content-Type": "application/vnd.openxmlformats-officedocument.wordprocessingml.document"}});
    }
    if (path === "/v1/threads/9/sources/open") {
      return Response.json({
        uuid: "u-txt",
        kind: "text",
        name: "notes.txt",
        quote: "End of the notes",
        text: "Desktop attachment fixture",
        offset: 0,
        "next-offset": 28
      });
    }
    assert.fail(`Unexpected path: ${path}`);
  });
  window.location = {hostname: "127.0.0.1", hash: "", pathname: "/", search: ""};
  window.chat = {openSourceChunk: (...args) => chunkCalls.push(args)};
  window.cordisNative = {
    bootstrap: async () => ({
      platform: "macos",
      capabilities: {nativePicker: true, nativeReload: true, nativeStaging: true, nativeOpenExternal: true},
      token: "desk-tok"
    }),
    openExternalFile: async opts => {
      externalCalls.push({...opts});
      return {saved: true, opened: true};
    },
    clearFiles: async () => true,
    setDropEnabled: () => {}
  };

  // (a) Native desktop shell uses the unified web dialog (no native openSource) + wires Open externally.
  await browser.openSource({uuid: "u-docx"});
  assert.equal(dialogs.length, 1);
  const docxDlg = dialogs[0];
  assert.equal(docxDlg.className, "browser-source");
  assert.equal(docxDlg.children.find(el => el.className === "source-quote")?.textContent, "Key clause");
  assert.equal(docxDlg.children.find(el => el.tag === "pre")?.textContent, "Extracted DOCX clause");
  const openExtBtn = docxDlg.children.find(el => el.className === "source-open-external");
  assert.ok(openExtBtn, "Native desktop shell must show Open externally button");
  await openExtBtn.onclick();
  assert.deepEqual(externalCalls, [{contentUrl: "/v1/workspace/files/u-docx/content", name: "brief.docx", open: true}]);
  await browser.closeSource();

  // (b) Cited text passage without content-url still opens unified web dialog with Next chunk button.
  browser.setSelectedThreadId(9);
  await browser.openSource({uuid: "u-txt"});
  assert.equal(dialogs.length, 2);
  const txtDlg = dialogs[1];
  assert.equal(txtDlg.children.find(el => el.tag === "pre")?.textContent, "Desktop attachment fixture");
  assert.equal(txtDlg.children.find(el => el.tag === "a"), undefined, "No Save copy link when content-url is absent");
  const nextBtn = txtDlg.children.find(el => el.className === "source-next-chunk");
  assert.ok(nextBtn, "Next chunk button must render when next-offset is present");
  nextBtn.onclick();
  assert.deepEqual(chunkCalls, [["u-txt", "text", 28]]);
});

test("browser-client.js apiJson forwards 5th opts (timeoutMs and caller AbortSignal)", async () => {
  // (a) Custom timeoutMs triggers timeout rejection with reason === "timeout"
  {
    let seenSignal = null;
    const {apiJson, rawTimers} = client((path, options) => {
      if (path === "/v1/threads/9/feedback/summarize") {
        seenSignal = options.signal;
        return new Promise((_, reject) => {
          options.signal.addEventListener("abort", () => reject(options.signal.reason || new DOMException("Aborted", "AbortError")));
        });
      }
      return Response.json({});
    });
    const pending = apiJson("POST", "/v1/threads/9/feedback/summarize", {explanation: "slow"}, {}, {timeoutMs: 120000});
    while (!seenSignal) await new Promise(resolve => setImmediate(resolve));
    const timeoutEntry = rawTimers.find(t => t.delay === 120000);
    assert.ok(timeoutEntry, "apiJson must schedule timeout with opts.timeoutMs");
    timeoutEntry.fn();
    assert.equal(seenSignal.aborted, true);
    await assert.rejects(
      pending,
      err => err.reason === "timeout" && /Request timed out \(POST \/v1\/threads\/9\/feedback\/summarize\)/.test(err.message)
    );
  }

  // (b) Caller AbortSignal aborts combined signal without misreporting timeout and cleans up timer
  {
    let seenSignal = null;
    const {apiJson, rawTimers, clearedTimers} = client((path, options) => {
      if (path === "/v1/threads/9/feedback/submit") {
        seenSignal = options.signal;
        return new Promise((_, reject) => {
          options.signal.addEventListener("abort", () => reject(new DOMException("Aborted by caller", "AbortError")));
        });
      }
      return Response.json({});
    });
    const callerCtrl = new AbortController();
    const pending = apiJson("POST", "/v1/threads/9/feedback/submit", {summary: "ok"}, {}, {timeoutMs: 35000, signal: callerCtrl.signal});
    while (!seenSignal) await new Promise(resolve => setImmediate(resolve));
    const timeoutEntry = rawTimers.find(t => t.delay === 35000);
    assert.ok(timeoutEntry, "apiJson must schedule timeout alongside caller AbortSignal");
    callerCtrl.abort("cancelled");
    assert.equal(seenSignal.aborted, true);
    await assert.rejects(pending, err => err.name === "AbortError" && err.reason !== "timeout");
    assert.ok(clearedTimers.has(timeoutEntry.id), "cleanup must clear timeout timer on caller abort");
  }

  // (c) Already-aborted caller AbortSignal aborts immediately
  {
    let seenAborted = false;
    const {apiJson} = client((path, options) => {
      if (path === "/v1/threads/9/feedback/summarize") {
        seenAborted = Boolean(options.signal?.aborted);
        return Promise.reject(new DOMException("Already aborted", "AbortError"));
      }
      return Response.json({});
    });
    const preAborted = new AbortController();
    preAborted.abort("pre-cancelled");
    await assert.rejects(
      apiJson("POST", "/v1/threads/9/feedback/summarize", {}, {}, {timeoutMs: 120000, signal: preAborted.signal}),
      err => err.name === "AbortError"
    );
    assert.equal(seenAborted, true);
  }
});

test("chat.js cordisHost forwards apiJson opts, notifies onSync, and calls syncControls from setWorkspaceVisible", async () => {
  const elements = new Map();
  function makeEl(id = "", tag = "div") {
    const classSet = new Set();
    const el = {
      id,
      tag,
      className: "",
      textContent: "",
      title: "",
      placeholder: "",
      value: "",
      hidden: false,
      disabled: false,
      open: false,
      dataset: {},
      style: {},
      children: [],
      attrs: {},
      classList: {
        add(c) { classSet.add(c); },
        remove(c) { classSet.delete(c); },
        contains(c) { return classSet.has(c); },
        toggle(c, force) {
          const next = force === undefined ? !classSet.has(c) : Boolean(force);
          if (next) classSet.add(c);
          else classSet.delete(c);
          return next;
        }
      },
      setAttribute(k, v) { this.attrs[k] = String(v); },
      getAttribute(k) { return this.attrs[k] ?? null; },
      removeAttribute(k) { delete this.attrs[k]; },
      append(...nodes) { this.children.push(...nodes); },
      prepend(...nodes) { this.children.unshift(...nodes); },
      replaceChildren(...nodes) { this.children = [...nodes]; },
      remove() {},
      focus() {},
      blur() {},
      addEventListener() {},
      removeEventListener() {},
      querySelector() { return null; },
      querySelectorAll() { return []; },
      closest(sel) { return sel === "main" ? mainEl : null; },
      getClientRects() { return []; },
      showModal() { this.open = true; },
      close() { this.open = false; }
    };
    return el;
  }
  const mainEl = makeEl("", "main");
  const getById = id => {
    if (!elements.has(id)) elements.set(id, makeEl(id));
    return elements.get(id);
  };
  const bodyEl = makeEl("body", "body");
  const headEl = makeEl("head", "head");
  const forwardedApiCalls = [];
  const windowObj = {
    location: {hostname: "127.0.0.1", hash: "", pathname: "/", search: ""},
    addEventListener() {},
    markdownit: () => ({
      renderer: {rules: {}},
      utils: {escapeHtml: s => s},
      render: s => s
    }),
    cordisBrowser: {
      isBrowserMode: true,
      apiJson: async (method, path, ...rest) => {
        forwardedApiCalls.push([method, path, ...rest]);
        if (method === "GET" && path === "/v1/presentation") return {name: "Rodeo"};
        if (method === "GET" && path === "/v1/threads") return {threads: []};
        if (method === "GET" && path === "/v1/state") return {thread: {id: 1, title: "T"}, messages: [], pending: false};
        if (method === "GET" && path === "/v1/models") return {model: "test-model", models: []};
        if (method === "GET" && path === "/v1/computer-use/status") return {enabled: false};
        return {ok: true};
      },
      onEvent: () => () => {},
      getSelectedThreadId: () => null,
      setSelectedThreadId: () => {},
      closeSource: async () => true,
      canUseNativeDrop: () => false
    }
  };
  const documentObj = {
    body: bodyEl,
    head: headEl,
    title: "",
    getElementById: getById,
    createElement: tag => makeEl("", tag),
    addEventListener() {},
    querySelector: () => null,
    querySelectorAll: () => []
  };

  vm.runInNewContext(chatScript, {
    window: windowObj,
    document: documentObj,
    URL,
    AbortController,
    setTimeout,
    clearTimeout,
    requestAnimationFrame: fn => fn(),
    Promise,
    Set,
    Map,
    Math,
    Date
  });
  await new Promise(resolve => setImmediate(resolve));

  const host = windowObj.cordisHost;
  assert.ok(host, "chat.js must expose window.cordisHost");
  forwardedApiCalls.length = 0;

  // (a) apiJson 5th opts forwarding
  const ctrl = new AbortController();
  const opts = {timeoutMs: 120000, signal: ctrl.signal};
  await host.apiJson("POST", "/v1/threads/5/feedback/summarize", {explanation: "hi"}, {"X-Custom": "1"}, opts);
  assert.equal(forwardedApiCalls.length, 1);
  assert.deepEqual(forwardedApiCalls[0].slice(0, 4), ["POST", "/v1/threads/5/feedback/summarize", {explanation: "hi"}, {"X-Custom": "1"}]);
  assert.equal(forwardedApiCalls[0][4], opts);

  // (b) onSync immediate invocation, error isolation, and unsubscribe
  const seen = [];
  const badUnsub = host.onSync(() => { throw new Error("boom"); });
  const unsub = host.onSync(locked => {
    seen.push({locked, readingHidden: getById("reading").hidden});
  });
  assert.equal(seen.length, 1, "onSync must invoke listener immediately");
  assert.equal(seen[0].readingHidden, false);

  // (c) setWorkspaceVisible toggles reading.hidden and calls syncControls -> onSync
  host.setWorkspaceVisible(true, "Cases");
  assert.equal(getById("reading").hidden, true);
  assert.equal(mainEl.classList.contains("with-workspace"), true);
  assert.equal(seen.at(-1).readingHidden, true, "setWorkspaceVisible(true) must notify onSync listeners");

  host.setWorkspaceVisible(false);
  assert.equal(getById("reading").hidden, false);
  assert.equal(mainEl.classList.contains("with-workspace"), false);
  assert.equal(seen.at(-1).readingHidden, false, "setWorkspaceVisible(false) must notify onSync listeners");

  const countBeforeUnsub = seen.length;
  unsub();
  badUnsub();
  host.syncControls();
  assert.equal(seen.length, countBeforeUnsub, "unsubscribed listener must not be called again");
});

test("video-viewer.css and video-viewer.html satisfy theme, layout, CLS, active-word, focus-visible, and WCAG AA speaker contrast", async () => {
  const viewerHtml = await readFile(new URL("../native/web/video-viewer.html", import.meta.url), "utf8");
  const viewerCss = await readFile(new URL("../native/web/video-viewer.css", import.meta.url), "utf8");
  const viewerJs = await readFile(new URL("../native/web/video-viewer.js", import.meta.url), "utf8");

  assert.match(viewerHtml, /id="btn-close"/);
  assert.match(viewerCss, /--bg:\s*#faf9f6;/);
  assert.match(viewerCss, /--fg:\s*#261d19;/);
  assert.match(viewerCss, /--accent:\s*#803b34;/);
  assert.match(viewerCss, /--border:\s*#bfb6aa;/);
  assert.match(viewerCss, /--bg-subtle:\s*#e3d6cb;/);
  assert.match(viewerCss, /@media \(prefers-color-scheme:\s*dark\)\s*\{\s*:root\[data-theme-source="standalone"\]/);
  assert.match(viewerCss, /\.video-stage\s*\{[^}]*aspect-ratio:\s*16\s*\/\s*9;/);
  assert.match(viewerCss, /@media \(min-width:\s*960px\)\s*\{[\s\S]*grid-template-columns:/);
  assert.match(viewerCss, /\.word\.active-word\s*\{[^}]*box-shadow:/);
  assert.doesNotMatch(viewerCss, /\.word\.active-word\s*\{[^}]*padding:/);
  assert.match(viewerCss, /:focus-visible\s*\{[^}]*outline:/);

  const colorMatch = viewerJs.match(/SPEAKER_COLORS\s*=\s*\[([^\]]+)\]/);
  assert.ok(colorMatch, "SPEAKER_COLORS array must exist");
  const hexes = [...colorMatch[1].matchAll(/#[0-9a-fA-F]{6}/g)].map(m => m[0]);
  assert.equal(hexes.length, 8);
  const relLum = hex => {
    const [r, g, b] = hex.slice(1).match(/../g).map(x => {
      const c = parseInt(x, 16) / 255;
      return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const contrastWhite = hex => (1 + 0.05) / (relLum(hex) + 0.05);
  for (const hex of hexes) {
    assert.ok(contrastWhite(hex) >= 4.5, `Speaker chip ${hex} must meet WCAG AA >= 4.5:1 against white (got ${contrastWhite(hex).toFixed(2)})`);
  }
});

function createVideoViewerHarness({
  search = "?uuid=vid-1&t=0",
  hash = "#viewer=grant-123",
  hostStyles = null,
  hostThrows = false,
  hidden = false,
  fetchHandler
} = {}) {
  const makeClassList = (initial = []) => {
    const set = new Set(initial);
    return {
      _toString() { return [...set].join(" "); },
      _reset(xs) { set.clear(); xs.forEach(x => set.add(x)); },
      add(...xs) { xs.forEach(x => set.add(x)); },
      remove(...xs) { xs.forEach(x => set.delete(x)); },
      toggle(x, force) {
        if (force === undefined) {
          if (set.has(x)) { set.delete(x); return false; }
          set.add(x); return true;
        }
        if (force) set.add(x); else set.delete(x);
        return Boolean(force);
      },
      contains(x) { return set.has(x); }
    };
  };

  const makeEl = (tagName, id = "", initialClasses = []) => {
    const classList = makeClassList(initialClasses);
    const el = {
      tagName: tagName.toUpperCase(),
      id,
      type: "",
      value: "",
      textContent: "",
      title: "",
      tabIndex: -1,
      disabled: false,
      children: [],
      dataset: {},
      scrollTop: 0,
      get className() { return classList._toString(); },
      set className(v) { classList._reset(String(v).split(/\s+/).filter(Boolean)); },
      style: {
        _props: new Map(),
        setProperty(k, v) { this._props.set(k, String(v)); },
        removeProperty(k) { this._props.delete(k); },
        getPropertyValue(k) { return this._props.get(k) || ""; }
      },
      attributes: new Map(),
      classList,
      listeners: new Map(),
      addListenerCalls: 0,
      setAttribute(k, v) { this.attributes.set(k, String(v)); },
      getAttribute(k) { return this.attributes.get(k) ?? null; },
      removeAttribute(k) { this.attributes.delete(k); },
      addEventListener(type, fn, opts) {
        this.addListenerCalls += 1;
        if (!this.listeners.has(type)) this.listeners.set(type, []);
        const entry = {fn, once: Boolean(opts && opts.once)};
        this.listeners.get(type).push(entry);
      },
      removeEventListener(type, fn) {
        const list = this.listeners.get(type);
        if (!list) return;
        const idx = list.findIndex(e => e.fn === fn);
        if (idx >= 0) list.splice(idx, 1);
      },
      dispatchEvent(ev) {
        ev.target ||= el;
        ev.preventDefault ||= () => { ev.defaultPrevented = true; };
        ev.stopPropagation ||= () => {};
        const list = this.listeners.get(ev.type);
        if (!list) return;
        for (const entry of list.slice()) {
          if (entry.once) {
            const idx = list.indexOf(entry);
            if (idx >= 0) list.splice(idx, 1);
          }
          entry.fn(ev);
        }
      },
      click() { this.dispatchEvent({type: "click", target: el}); },
      append(...nodes) {
        for (const n of nodes) {
          if (n?.tagName === "FRAGMENT") {
            const kids = n.children.slice();
            n.children = [];
            this.append(...kids);
          } else {
            n.parentElement = el;
            this.children.push(n);
          }
        }
      },
      appendChild(n) {
        this.append(n);
        return n;
      },
      replaceChildren(...nodes) {
        this.children = [];
        this.append(...nodes);
      },
      replaceWith(next) {
        const parent = this.parentElement;
        if (!parent) return;
        const idx = parent.children.indexOf(this);
        if (idx >= 0) {
          next.parentElement = parent;
          parent.children[idx] = next;
        }
      },
      remove() {
        const parent = this.parentElement;
        if (!parent) return;
        const idx = parent.children.indexOf(this);
        if (idx >= 0) parent.children.splice(idx, 1);
      },
      closest(sel) {
        let cur = el;
        while (cur) {
          if (sel === ".speaker-chip" && cur.classList?.contains("speaker-chip")) return cur;
          if (sel === ".word" && cur.classList?.contains("word")) return cur;
          if (sel === ".cue" && cur.classList?.contains("cue")) return cur;
          if (sel === "#transcript-list .cue" && cur.classList?.contains("cue")) return cur;
          if (sel === "button" && cur.tagName === "BUTTON") return cur;
          if (sel.includes("button") && cur.tagName === "BUTTON") return cur;
          cur = cur.parentElement || null;
        }
        return null;
      },
      contains(node) {
        let cur = node;
        while (cur) {
          if (cur === el) return true;
          cur = cur.parentElement || null;
        }
        return false;
      },
      querySelector(sel) {
        const all = el.querySelectorAll(sel);
        return all[0] || null;
      },
      querySelectorAll(sel) {
        const cls = sel.startsWith(".") ? sel.slice(1) : null;
        const out = [];
        const walk = node => {
          for (const ch of node.children || []) {
            if (cls && ch.classList?.contains(cls)) out.push(ch);
            walk(ch);
          }
        };
        walk(el);
        return out;
      },
      scrollIntoView() {
        el._scrollIntoViewCalls = (el._scrollIntoViewCalls || 0) + 1;
      }
    };
    return el;
  };

  const elements = new Map([
    ["video", Object.assign(makeEl("video", "video"), {currentTime: 0, duration: NaN, paused: true, playbackRate: 1, play: async () => {}, pause: () => {}})],
    ["scrubber", Object.assign(makeEl("input", "scrubber"), {min: "0", max: "1000", step: "0.1", value: "0"})],
    ["diarization-track", makeEl("div", "diarization-track")],
    ["timecode", makeEl("span", "timecode")],
    ["btn-play", makeEl("button", "btn-play")],
    ["btn-back", makeEl("button", "btn-back")],
    ["btn-fwd", makeEl("button", "btn-fwd")],
    ["speed", Object.assign(makeEl("select", "speed"), {value: "1"})],
    ["status-banner", makeEl("section", "status-banner", ["hidden"])],
    ["status-label", makeEl("span", "status-label")],
    ["progress-fill", makeEl("div", "progress-fill")],
    ["btn-download-models", makeEl("button", "btn-download-models", ["hidden"])],
    ["btn-retry", makeEl("button", "btn-retry", ["hidden"])],
    ["btn-cancel", makeEl("button", "btn-cancel", ["hidden"])],
    ["btn-close", makeEl("button", "btn-close", ["hidden"])],
    ["search-input", makeEl("input", "search-input")],
    ["speaker-filter", makeEl("select", "speaker-filter")],
    ["btn-follow", makeEl("button", "btn-follow", ["hidden"])],
    ["transcript-list", makeEl("div", "transcript-list")],
    ["rename-speaker", Object.assign(makeEl("dialog", "rename-speaker"), {returnValue: "", showModal() { this.open = true; }})],
    ["speaker-name", Object.assign(makeEl("input", "speaker-name"), {select() {}})]
  ]);

  const rootEl = makeEl("html", "root");
  const docListeners = new Map();
  const document = {
    documentElement: rootEl,
    hidden,
    getElementById(id) { return elements.get(id) || null; },
    createElement(tag) { return makeEl(tag); },
    createDocumentFragment() { return makeEl("fragment"); },
    querySelector() { return null; },
    addEventListener(type, fn) {
      if (!docListeners.has(type)) docListeners.set(type, []);
      docListeners.get(type).push(fn);
    },
    dispatchEvent(ev) {
      for (const fn of (docListeners.get(ev.type) || []).slice()) fn(ev);
    }
  };

  let dialogClosed = false;
  const hostRootEl = {};
  const parentDialog = {close() { dialogClosed = true; }};
  const hostParent = hostThrows ? {
    get document() { throw new Error("SecurityError: cross-origin"); }
  } : (hostStyles ? {
    document: {
      documentElement: hostRootEl,
      querySelector(sel) { return sel === "dialog.video-dialog" ? parentDialog : null; }
    }
  } : null);

  const mqListeners = [];
  const winListeners = new Map();
  const timers = [];
  let nextTimerId = 0;
  const clearedTimers = new Set();
  const rafQueue = [];
  let nextRafId = 0;
  let now = 1_000_000;

  const locationObj = {pathname: "/video-viewer.html", search, hash};
  const windowObj = {
    location: locationObj,
    parent: hostParent,
    matchMedia() {
      return {
        matches: false,
        addEventListener(type, fn) { if (type === "change") mqListeners.push(fn); }
      };
    },
    addEventListener(type, fn) {
      if (!winListeners.has(type)) winListeners.set(type, []);
      winListeners.get(type).push(fn);
    },
    dispatchEvent(ev) {
      for (const fn of (winListeners.get(ev.type) || []).slice()) fn(ev);
    },
    close() {}
  };
  if (!hostParent) windowObj.parent = windowObj;

  const fetchCalls = [];
  const fetch = async (path, opts) => {
    fetchCalls.push({path, opts});
    return fetchHandler ? fetchHandler(path, opts) : Response.json({});
  };

  const sandbox = {
    window: windowObj,
    parent: windowObj.parent,
    document,
    location: locationObj,
    history: {replaceState() { locationObj.hash = ""; }},
    fetch,
    URLSearchParams,
    getComputedStyle(target) {
      if (target === hostRootEl && hostStyles) {
        return {
          fontFamily: hostStyles["font-family"] || "",
          colorScheme: hostStyles["color-scheme"] || "",
          getPropertyValue(k) { return hostStyles[k] || ""; }
        };
      }
      return {fontFamily: "", colorScheme: "", getPropertyValue() { return ""; }};
    },
    setTimeout(fn, delay) {
      const id = ++nextTimerId;
      timers.push({id, fn, delay});
      return id;
    },
    clearTimeout(id) {
      clearedTimers.add(id);
      const idx = timers.findIndex(t => t.id === id);
      if (idx >= 0) timers.splice(idx, 1);
    },
    requestAnimationFrame(fn) {
      const id = ++nextRafId;
      rafQueue.push({id, fn});
      return id;
    },
    cancelAnimationFrame(id) {
      const idx = rafQueue.findIndex(r => r.id === id);
      if (idx >= 0) rafQueue.splice(idx, 1);
    },
    Date: Object.assign((...a) => new Date(...a), {now: () => now, parse: Date.parse}),
    Math, Number, String, Boolean, Array, Map, Set, Object, JSON, Error, RegExp, Promise, encodeURIComponent, decodeURIComponent
  };
  windowObj.window = windowObj;

  return {
    sandbox, elements, rootEl, document, windowObj, fetchCalls, timers, rafQueue,
    triggerMediaChange() { mqListeners.forEach(fn => fn({matches: true})); },
    advanceTime(ms) { now += ms; },
    isDialogClosed() { return dialogClosed; },
    async flush() {
      for (let i = 0; i < 8; i++) await new Promise(r => setImmediate(r));
    },
    async run(code) {
      vm.runInNewContext(code, sandbox);
      await this.flush();
    },
    async runNextTimer() {
      timers.sort((a, b) => a.delay - b.delay);
      const t = timers.shift();
      assert.ok(t, "Expected a pending timer");
      await t.fn();
      await this.flush();
      return t;
    },
    async runNextPollTimer() {
      while (timers.length > 0) {
        timers.sort((a, b) => a.delay - b.delay);
        const t = timers.shift();
        await t.fn();
        await this.flush();
        if (t.delay >= 2000) return t;
      }
      assert.fail("Expected a pending poll timer (>= 2000ms)");
    }
  };
}

test("video-viewer.js copies host CSS theme tokens on load and matchMedia change, falling back safely when unframed", async () => {
  const viewerJs = await readFile(new URL("../native/web/video-viewer.js", import.meta.url), "utf8");
  const hostStyles = {
    "--paper": "#faf9f6",
    "--ink": "#261d19",
    "--muted": "#6c5d52",
    "--accent": "#803b34",
    "--rule": "#bfb6aa",
    "--tint": "#e3d6cb",
    "--surface-subtle": "#efeae1",
    "--focus": "#4a6fd8",
    "--on-button": "#ffffff",
    "font-family": '"STIX Two Text", serif',
    "color-scheme": "light"
  };

  const h = createVideoViewerHarness({
    hostStyles,
    fetchHandler: async path => {
      if (path.endsWith("/status")) return Response.json({state: "READY", file_version: "v1", transcript_revision: "r1", updated_at: "t1", duration_ms: 10000});
      return Response.json({status: {state: "READY", file_version: "v1", transcript_revision: "r1"}, speakers: [], segments: []});
    }
  });
  await h.run(viewerJs);

  assert.equal(h.rootEl.getAttribute("data-theme-source"), "host");
  assert.equal(h.rootEl.style.getPropertyValue("--bg"), "#faf9f6");
  assert.equal(h.rootEl.style.getPropertyValue("--fg"), "#261d19");
  assert.equal(h.rootEl.style.getPropertyValue("--fg-muted"), "#6c5d52");
  assert.equal(h.rootEl.style.getPropertyValue("--accent"), "#803b34");
  assert.equal(h.rootEl.style.getPropertyValue("--border"), "#bfb6aa");
  assert.equal(h.rootEl.style.getPropertyValue("--bg-subtle"), "#efeae1");
  assert.equal(h.rootEl.style.getPropertyValue("--accent-fg"), "#ffffff");
  assert.equal(h.rootEl.style.getPropertyValue("--focus"), "#4a6fd8");
  assert.match(h.rootEl.style.getPropertyValue("--accent-soft"), /^color-mix\(in srgb, #803b34/);

  hostStyles["--paper"] = "#131312";
  hostStyles["--ink"] = "#f1f1ee";
  hostStyles["--accent"] = "#f1f1ee";
  hostStyles["--on-button"] = "#131312";
  hostStyles["color-scheme"] = "dark";
  h.triggerMediaChange();
  assert.equal(h.rootEl.style.getPropertyValue("--bg"), "#131312");
  assert.equal(h.rootEl.style.getPropertyValue("--accent-fg"), "#131312");

  const crossOrigin = createVideoViewerHarness({
    hostThrows: true,
    fetchHandler: async path => {
      if (path.endsWith("/status")) return Response.json({state: "READY", file_version: "v1", transcript_revision: "r1", updated_at: "t1"});
      return Response.json({status: {state: "READY", file_version: "v1", transcript_revision: "r1"}, speakers: [], segments: []});
    }
  });
  await crossOrigin.run(viewerJs);
  assert.equal(crossOrigin.rootEl.getAttribute("data-theme-source"), "standalone");
});

test("video-viewer.js performs incremental polling, pauses on document.hidden, and backs off exponentially up to 30s", async () => {
  const viewerJs = await readFile(new URL("../native/web/video-viewer.js", import.meta.url), "utf8");
  let pollStep = 0;
  let shouldFail = false;

  const h = createVideoViewerHarness({
    fetchHandler: async path => {
      if (shouldFail) throw new Error("Server unavailable");
      if (path.endsWith("/status")) {
        if (pollStep === 0) return Response.json({state: "TRANSCRIBING", file_version: "v1", transcript_revision: null, updated_at: "t1", duration_ms: 20000});
        if (pollStep === 1) return Response.json({state: "TRANSCRIBING", file_version: "v1", transcript_revision: null, updated_at: "t2", duration_ms: 20000});
        return Response.json({state: "READY", file_version: "v1", transcript_revision: "rev-final", updated_at: "t3", duration_ms: 20000});
      }
      if (path === "/v1/media/vid-1/transcript") {
        if (pollStep === 0) {
          return Response.json({
            status: {state: "TRANSCRIBING", file_version: "v1", transcript_revision: null, updated_at: "t1", duration_ms: 20000},
            speakers: [],
            segments: [
              {seq: 1, speaker_id: "SPEAKER_00", start_ms: 0, end_ms: 1000, text: "One", is_partial: true},
              {seq: 2, speaker_id: "SPEAKER_00", start_ms: 1000, end_ms: 2000, text: "Two partial", is_partial: true}
            ]
          });
        }
        return Response.json({
          status: {state: "READY", file_version: "v1", transcript_revision: "rev-final", updated_at: "t3", duration_ms: 20000},
          speakers: [{speaker_id: "SPEAKER_00", display_name: "Alice", color_index: 0}],
          segments: [{seq: 0, speaker_id: "SPEAKER_00", start_ms: 0, end_ms: 2500, text: "Final full", is_partial: false}]
        });
      }
      if (path === "/v1/media/vid-1/transcript?after_seq=2") {
        return Response.json({
          status: {state: "TRANSCRIBING", file_version: "v1", transcript_revision: null, updated_at: "t2", duration_ms: 20000},
          speakers: [],
          segments: [
            {seq: 2, speaker_id: "SPEAKER_00", start_ms: 1000, end_ms: 2000, text: "Two updated", is_partial: true},
            {seq: 3, speaker_id: "SPEAKER_00", start_ms: 2000, end_ms: 3000, text: "Three", is_partial: true}
          ]
        });
      }
      throw new Error(`Unexpected path: ${path}`);
    }
  });

  await h.run(viewerJs);
  const listEl = h.elements.get("transcript-list");
  listEl.scrollTop = 140;
  const firstCueBefore = listEl.children[0];
  assert.equal(listEl.children.length, 2);

  // Next poll with same file_version & transcript_revision uses ?after_seq=2
  pollStep = 1;
  await h.runNextPollTimer();
  assert.ok(h.fetchCalls.some(c => c.path === "/v1/media/vid-1/transcript?after_seq=2"));
  assert.equal(listEl.children.length, 3);
  assert.equal(listEl.children[0], firstCueBefore, "Incremental append must preserve existing cue nodes");
  assert.equal(listEl.children[1].children[1].textContent, "Two updated");
  assert.equal(listEl.scrollTop, 140, "Incremental append must preserve scrollTop");

  // Revision change triggers full refetch
  pollStep = 2;
  await h.runNextPollTimer();
  assert.equal(h.fetchCalls.filter(c => c.path === "/v1/media/vid-1/transcript").length, 2);
  assert.equal(listEl.children.length, 1);
  assert.equal(listEl.children[0].children[1].textContent, "Final full");

  // Pause polling on document.hidden and resume on visibilitychange
  h.document.hidden = true;
  h.document.dispatchEvent({type: "visibilitychange"});
  assert.equal(h.timers.filter(t => t.delay >= 2000).length, 0, "Polling timer must clear when hidden");

  // Resume visible with repeated errors -> exponential backoff capped at 30000ms
  shouldFail = true;
  h.document.hidden = false;
  h.document.dispatchEvent({type: "visibilitychange"});
  await h.flush();
  const delays = [h.timers.filter(t => t.delay >= 2000).at(-1).delay];
  for (let i = 0; i < 5; i++) {
    await h.runNextPollTimer();
    delays.push(h.timers.filter(t => t.delay >= 2000).at(-1).delay);
  }
  assert.deepEqual(delays, [2000, 4000, 8000, 16000, 30000, 30000]);
});

test("video-viewer.js delegates transcript events, debounces search, throttles scrubber via rAF, guards follow mode, and persists errors with Close", async () => {
  const viewerJs = await readFile(new URL("../native/web/video-viewer.js", import.meta.url), "utf8");
  let failNextPoll = false;
  const h = createVideoViewerHarness({
    hostStyles: {"--paper": "#faf9f6", "--ink": "#261d19", "--accent": "#803b34"},
    fetchHandler: async path => {
      if (failNextPoll) throw new Error("Network failure");
      if (path.endsWith("/status")) {
        return Response.json({state: "READY", file_version: "v1", transcript_revision: "r1", updated_at: "u1", duration_ms: 12000});
      }
      return Response.json({
        status: {state: "READY", file_version: "v1", transcript_revision: "r1", updated_at: "u1", duration_ms: 12000},
        speakers: [{speaker_id: "sp0", display_name: "Speaker 1", color_index: 0}],
        segments: [
          {
            seq: 0, speaker_id: "sp0", start_ms: 1000, end_ms: 3000, text: "Hello world", is_partial: false,
            words: [
              {start_ms: 1000, end_ms: 1500, text: "Hello"},
              {start_ms: 1600, end_ms: 2200, text: "world"}
            ]
          },
          {seq: 1, speaker_id: "sp0", start_ms: 5000, end_ms: 8000, text: "Second line", is_partial: false}
        ]
      });
    }
  });
  await h.run(viewerJs);

  const listEl = h.elements.get("transcript-list");
  const videoEl = h.elements.get("video");
  const cue0 = listEl.children[0];
  const chip0 = cue0.children[0].children[0];
  const word1 = cue0.children[1].children[1];

  assert.equal(cue0.tabIndex, 0);
  assert.equal(chip0.tagName, "BUTTON");
  assert.equal(chip0.type, "button");
  assert.equal(cue0.addListenerCalls, 0, "Cues must not attach individual listeners");
  assert.equal(chip0.addListenerCalls, 0, "Speaker chips must not attach individual listeners");
  assert.equal(word1.addListenerCalls, 0, "Words must not attach individual listeners");

  // Delegated click on word seeks
  listEl.dispatchEvent({type: "click", target: word1});
  assert.equal(videoEl.currentTime, 1.6);

  // Delegated Enter on cue seeks without toggling play
  const cue1 = listEl.children[1];
  listEl.dispatchEvent({type: "keydown", key: "Enter", target: cue1});
  assert.equal(videoEl.currentTime, 5);

  // Scrubber uses duration ms and throttles via rAF
  const scrubberEl = h.elements.get("scrubber");
  assert.equal(scrubberEl.max, "12000");
  assert.equal(scrubberEl.step, "1");
  scrubberEl.value = "3500";
  scrubberEl.dispatchEvent({type: "input"});
  scrubberEl.value = "4200";
  scrubberEl.dispatchEvent({type: "input"});
  assert.equal(h.rafQueue.length, 1, "Multiple input events in a frame coalesce to one rAF");
  assert.equal(videoEl.currentTime, 5, "Seek deferred until rAF fires");
  h.rafQueue.shift().fn();
  assert.equal(videoEl.currentTime, 4.2);
  scrubberEl.dispatchEvent({type: "change"});

  // Search debounce (~120ms)
  const searchEl = h.elements.get("search-input");
  searchEl.value = "Second";
  searchEl.dispatchEvent({type: "input"});
  assert.equal(listEl.children.length, 2, "Search must debounce before filtering");
  const debounceTimer = h.timers.find(t => t.delay === 120);
  assert.ok(debounceTimer);
  debounceTimer.fn();
  assert.equal(listEl.children.length, 1);
  searchEl.value = "";
  searchEl.dispatchEvent({type: "input"});
  h.timers.find(t => t.delay === 120).fn();
  assert.equal(listEl.children.length, 2);

  // Programmatic scroll guard vs user scroll for follow mode
  const btnFollow = h.elements.get("btn-follow");
  videoEl.currentTime = 1.2;
  videoEl.dispatchEvent({type: "timeupdate"});
  videoEl.currentTime = 6;
  videoEl.dispatchEvent({type: "timeupdate"});
  assert.ok((listEl.children[1]._scrollIntoViewCalls || 0) >= 1);
  listEl.dispatchEvent({type: "scroll"});
  assert.equal(btnFollow.classList.contains("hidden"), true, "Programmatic scroll must keep follow mode enabled");

  h.advanceTime(800);
  listEl.dispatchEvent({type: "scroll"});
  assert.equal(btnFollow.classList.contains("hidden"), false, "User scroll must turn follow mode off");

  // Persistent error survives subsequent successful status poll and shows Retry + Close
  failNextPoll = true;
  await h.runNextPollTimer();
  const banner = h.elements.get("status-banner");
  const statusLabel = h.elements.get("status-label");
  const btnRetry = h.elements.get("btn-retry");
  const btnClose = h.elements.get("btn-close");
  assert.equal(banner.classList.contains("hidden"), false);
  assert.equal(statusLabel.textContent, "Network failure");
  assert.equal(btnRetry.classList.contains("hidden"), false);
  assert.equal(btnClose.classList.contains("hidden"), false);

  failNextPoll = false;
  await h.runNextPollTimer();
  assert.equal(banner.classList.contains("hidden"), false, "Error banner must not be wiped by next poll");
  assert.equal(statusLabel.textContent, "Network failure");

  btnClose.click();
  assert.equal(h.isDialogClosed(), true, "Close button must close parent dialog.video-dialog");

  // Missing viewer grant shows clear message with Close and hides Retry
  const missingGrant = createVideoViewerHarness({
    search: "?uuid=vid-1",
    hash: "",
    hostStyles: {"--paper": "#faf9f6"}
  });
  await missingGrant.run(viewerJs);
  assert.equal(missingGrant.elements.get("status-banner").classList.contains("hidden"), false);
  assert.match(missingGrant.elements.get("status-label").textContent, /grant/i);
  assert.equal(missingGrant.elements.get("btn-close").classList.contains("hidden"), false);
  assert.equal(missingGrant.elements.get("btn-retry").classList.contains("hidden"), true);
});


test("native-bridge WebView2 drop stops immediate propagation and browser-client guards against duplicate drop + handles browser drag hints", async () => {
  const bridgeScript = await readFile(new URL("../native/web/native-bridge.js", import.meta.url), "utf8");

  // 1. WebView2 native bridge + browser-client together: one drop -> one native post, zero browser-client addDroppedFiles
  {
    const winListeners = new Map();
    const docListeners = new Map();
    const nativePosts = [];
    const additionalPosts = [];
    const addedDrops = [];
    const dragHints = [];

    const wv2 = {
      addEventListener(type, fn) {
        if (!winListeners.has(`wv2:${type}`)) winListeners.set(`wv2:${type}`, []);
        winListeners.get(`wv2:${type}`).push(fn);
      },
      postMessage(msg) { nativePosts.push(msg); },
      postMessageWithAdditionalObjects(msg, files) { additionalPosts.push({msg, files}); }
    };
    const window = {
      location: {hostname: "127.0.0.1", hash: "", pathname: "/", search: ""},
      chrome: {webview: wv2},
      addEventListener(type, fn, capture) {
        if (!winListeners.has(type)) winListeners.set(type, []);
        winListeners.get(type).push({fn, capture: Boolean(capture)});
      },
      dispatchEvent() {},
      chat: {
        fileDrag(active) { dragHints.push(Boolean(active)); },
        addDroppedFiles(files) { addedDrops.push(files); }
      }
    };
    window.window = window;
    window.top = window;

    const document = {
      addEventListener(type, fn, capture) {
        if (!docListeners.has(type)) docListeners.set(type, []);
        docListeners.get(type).push({fn, capture: Boolean(capture)});
      },
      createElement() { return {append() {}, setAttribute() {}, remove() {}}; },
      body: {append() {}}
    };

    const timers = [];
    let nextTimerId = 0;
    const sandbox = {
      window, document, history: {replaceState() {}},
      fetch: async path => {
        if (path === "/v1/health") return Response.json({cursor: 0});
        if (path.startsWith("/v1/events?")) return new Promise(() => {});
        return Response.json({});
      },
      crypto: webcrypto, AbortController, URL, Blob, TextDecoder,
      setTimeout(fn, delay) { const id = ++nextTimerId; timers.push({id, fn, delay}); return id; },
      clearTimeout(id) { const i = timers.findIndex(t => t.id === id); if (i >= 0) timers.splice(i, 1); }
    };
    vm.runInNewContext(bridgeScript, sandbox);
    vm.runInNewContext(script, sandbox);

    // Bootstrap native session with nativeStaging=true on loopback
    const bootPromise = window.cordisBrowser.apiJson("GET", "/v1/state");
    while (nativePosts.length === 0) await new Promise(r => setImmediate(r));
    window.__cordisNativeDeliver({id: nativePosts[0].id, result: {token: "nat-1", nativeStaging: true}});
    await bootPromise;

    window.cordisNative.setDropEnabled(true);
    assert.equal(window.cordisBrowser.canUseNativeDrop(), true);

    const droppedFile = {name: "evidence.pdf", size: 42};
    const makeDropEvent = () => {
      let stoppedImmediate = false;
      return {
        type: "drop",
        dataTransfer: {types: ["Files"], files: [droppedFile], dropEffect: ""},
        preventDefault() { this.defaultPrevented = true; },
        stopImmediatePropagation() { stoppedImmediate = true; },
        get stoppedImmediate() { return stoppedImmediate; }
      };
    };

    // Dispatch capture-phase window listeners first, then document listeners unless stopImmediatePropagation ran
    const ev = makeDropEvent();
    for (const {fn} of (winListeners.get("drop") || [])) {
      if (ev.stoppedImmediate) break;
      fn(ev);
    }
    if (!ev.stoppedImmediate) {
      for (const {fn} of (docListeners.get("drop") || [])) fn(ev);
    }

    assert.equal(ev.stoppedImmediate, true, "WebView2 bridge must stopImmediatePropagation on consumed drop");
    assert.equal(additionalPosts.length, 1);
    assert.equal(additionalPosts[0].msg.method, "droppedFiles");
    assert.equal(addedDrops.length, 0, "browser-client must not duplicate native-bridge drop");

    // Second guard: even if a drop reaches document listener directly while canUseNativeDrop() is true, ignore it
    const directEv = makeDropEvent();
    for (const {fn} of (docListeners.get("drop") || [])) fn(directEv);
    assert.equal(addedDrops.length, 0, "browser-client must ignore drop when canUseNativeDrop() is true");
  }

  // 2. Browser mode (no native bridge): dragenter/dragleave depth tracking & drop
  {
    const docListeners = new Map();
    const dragHints = [];
    const addedDrops = [];
    const window = {
      location: {hostname: "127.0.0.1", hash: "#ticket=t", pathname: "/", search: ""},
      dispatchEvent() {},
      chat: {
        fileDrag(active) { dragHints.push(Boolean(active)); },
        addDroppedFiles(files) { addedDrops.push(files); }
      }
    };
    const document = {
      addEventListener(type, fn) {
        if (!docListeners.has(type)) docListeners.set(type, []);
        docListeners.get(type).push(fn);
      },
      createElement() { return {append() {}, setAttribute() {}, remove() {}}; },
      body: {append() {}}
    };
    vm.runInNewContext(script, {
      window, document, history: {replaceState() {}},
      fetch: async () => Response.json({}),
      crypto: webcrypto, AbortController, URL, Blob, TextDecoder, setTimeout, clearTimeout
    });

    const fire = (type, files = []) => {
      const ev = {
        type,
        dataTransfer: {types: ["Files"], files},
        preventDefault() { this.defaultPrevented = true; }
      };
      for (const fn of (docListeners.get(type) || [])) fn(ev);
      return ev;
    };

    fire("dragenter");
    fire("dragenter");
    fire("dragleave");
    assert.deepEqual(dragHints, [true], "Nested dragleave must keep drag hint active");
    fire("dragleave");
    assert.deepEqual(dragHints, [true, false], "Final dragleave hides drag hint");

    fire("dragenter");
    fire("drop", [{name: "doc.txt", size: 12}]);
    assert.deepEqual(dragHints, [true, false, true, false]);
    assert.equal(addedDrops.length, 1);
    assert.equal(addedDrops[0][0].name, "doc.txt");
  }
});

test("SSE parser handles events split across chunks and large multi-event chunks linearly", async () => {
  let controller;
  const encoder = new TextEncoder();
  const {browser} = client(
    (path, options) => {
      if (path === "/v1/threads" && options.method === "POST") return Response.json({thread: {id: 1, title: "Chunk"}});
      if (path === "/v1/threads/1") return Response.json({thread: {id: 1, title: "Chunk"}, head: 1, messages: []});
      if (path === "/v1/threads/1/runs") return Response.json({run: {id: "chunk-run", status: "queued"}}, {status: 202});
      if (path === "/v1/runs/chunk-run") return Response.json({run: {id: "chunk-run", status: "running"}});
      assert.fail(path);
    },
    {
      onEvents() {
        const stream = new ReadableStream({start(c) { controller = c; }});
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );

  const deltas = [];
  const turn = browser.runTurn(false, {text: "go"}, ev => {
    if (ev.type === "delta") deltas.push(ev.text);
  });
  while (!controller) await new Promise(r => setImmediate(r));

  // Event split across multiple chunks including CRLF split across chunk boundary
  const splitPayload = JSON.stringify({"run-id": "chunk-run", payload: {text: "split-ok"}});
  const fullSplit = `event: run.delta\r\ndata: ${splitPayload}\r\n\r\n`;
  controller.enqueue(encoder.encode(fullSplit.slice(0, 10)));
  controller.enqueue(encoder.encode(fullSplit.slice(10, 17))); // ends right after \r
  controller.enqueue(encoder.encode(fullSplit.slice(17, 30)));
  controller.enqueue(encoder.encode(fullSplit.slice(30)));

  // 500 events delivered in one single chunk
  let bulk = "";
  for (let i = 0; i < 500; i++) {
    bulk += `event: run.delta\ndata: ${JSON.stringify({"run-id": "chunk-run", payload: {text: `d${i}`}})}\n\n`;
  }
  bulk += `event: run.completed\ndata: ${JSON.stringify({"run-id": "chunk-run", payload: {}})}\n\n`;
  controller.enqueue(encoder.encode(bulk));

  await turn;
  assert.equal(deltas.length, 501);
  assert.equal(deltas[0], "split-ok");
  assert.equal(deltas[1], "d0");
  assert.equal(deltas[500], "d499");
});

test("SSE reconnect backs off exponentially up to 30s with jitter, emits stream.status, and resets after parsed event", async () => {
  const controllers = [];
  const statuses = [];
  let streamAttempt = 0;
  const encoder = new TextEncoder();

  const {browser, apiJson, rawTimers} = client(
    () => Response.json({}),
    {
      health: () => Response.json({cursor: 1}),
      onEvents() {
        streamAttempt++;
        if (streamAttempt === 1 || streamAttempt === 8) {
          const stream = new ReadableStream({start(c) { controllers.push(c); }});
          return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
        }
        return new Response("", {status: 503});
      }
    }
  );
  browser.onEvent((type, payload) => {
    if (type === "stream.status") statuses.push(payload);
  });

  await apiJson("GET", "/v1/state");
  while (controllers.length < 1) await new Promise(r => setImmediate(r));
  assert.deepEqual(statuses.map(s => ({...s})), [{connected: true}]);

  // Heartbeat alone must NOT reset backoff; drop stream 1
  controllers[0].enqueue(encoder.encode(": ping\n\n"));
  await new Promise(r => setImmediate(r));
  controllers[0].close();

  const expectedRanges = [
    [1200, 1800],   // 1.5s ±20%
    [2400, 3600],   // 3s ±20%
    [4800, 7200],   // 6s ±20%
    [9600, 14400],  // 12s ±20%
    [19200, 28800], // 24s ±20%
    [24000, 36000], // 30s cap ±20%
    [24000, 36000]  // still capped
  ];
  const observedDelays = [];
  for (let i = 0; i < expectedRanges.length; i++) {
    while (!rawTimers.some(t => t.delay < 45000)) await new Promise(r => setImmediate(r));
    const timer = rawTimers.find(t => t.delay < 45000);
    observedDelays.push(timer.delay);
    const [lo, hi] = expectedRanges[i];
    assert.ok(timer.delay >= lo && timer.delay <= hi, `Attempt ${i + 1} delay ${timer.delay} outside [${lo}, ${hi}]`);
    assert.equal(statuses.at(-1).connected, false);
    assert.equal(statuses.at(-1).retryInMs, timer.delay);
    rawTimers.splice(rawTimers.indexOf(timer), 1);
    timer.fn();
    if (i < expectedRanges.length - 1) {
      await new Promise(r => setImmediate(r));
    }
  }

  // Stream 8 connects -> emits connected: true, parses an event, then drops -> resets backoff to 1.5s ±20%
  while (controllers.length < 2 || statuses.at(-1)?.connected !== true) {
    await new Promise(r => setImmediate(r));
  }
  assert.equal(statuses.at(-1).connected, true);
  controllers[1].enqueue(encoder.encode("event: computer_use.status\ndata: {\"seq\":2,\"payload\":{}}\n\n"));
  await new Promise(r => setImmediate(r));
  controllers[1].close();

  while (!rawTimers.some(t => t.delay < 45000)) await new Promise(r => setImmediate(r));
  const resetTimer = rawTimers.find(t => t.delay < 45000);
  assert.ok(resetTimer.delay >= 1200 && resetTimer.delay <= 1800, `Expected reset delay in [1200, 1800], got ${resetTimer.delay}`);
});

test("SSE idle watchdog aborts stalled stream after 45s, resets on incoming bytes, and reconnects", async () => {
  const controllers = [];
  const statuses = [];
  const encoder = new TextEncoder();

  const {browser, apiJson, rawTimers, clearedTimers} = client(
    () => Response.json({}),
    {
      health: () => Response.json({cursor: 1}),
      onEvents() {
        const stream = new ReadableStream({start(c) { controllers.push(c); }});
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );
  browser.onEvent((type, payload) => {
    if (type === "stream.status") statuses.push(payload);
  });

  await apiJson("GET", "/v1/state");
  while (controllers.length < 1) await new Promise(r => setImmediate(r));
  const initialWatchdog = rawTimers.find(t => t.delay === 45000);
  assert.ok(initialWatchdog, "45s idle watchdog must be armed when stream opens");

  // Receiving heartbeat bytes must reset the watchdog timer
  controllers[0].enqueue(encoder.encode(": ping\n\n"));
  while (!clearedTimers.has(initialWatchdog.id)) await new Promise(r => setImmediate(r));
  const refreshedWatchdog = rawTimers.find(t => t.delay === 45000);
  assert.ok(refreshedWatchdog && refreshedWatchdog.id !== initialWatchdog.id, "Incoming bytes must arm fresh 45s watchdog");

  // Trigger watchdog timeout -> aborts stream, emits disconnected status, schedules reconnect
  rawTimers.splice(rawTimers.indexOf(refreshedWatchdog), 1);
  refreshedWatchdog.fn();

  while (!rawTimers.some(t => t.delay < 45000)) await new Promise(r => setImmediate(r));
  const reconnect = rawTimers.find(t => t.delay < 45000);
  assert.equal(statuses.at(-1).connected, false);
  assert.equal(statuses.at(-1).retryInMs, reconnect.delay);

  rawTimers.splice(rawTimers.indexOf(reconnect), 1);
  reconnect.fn();
  while (controllers.length < 2 || statuses.at(-1)?.connected !== true) {
    await new Promise(r => setImmediate(r));
  }
  assert.equal(statuses.at(-1).connected, true);
});

test("native-bridge invoke enforces 15s timeouts for non-interactive calls and rejects all pending calls on disconnect", async () => {
  const bridgeScript = await readFile(new URL("../native/web/native-bridge.js", import.meta.url), "utf8");
  const posted = [];
  const timers = [];
  const cleared = new Set();
  let nextId = 0;
  const order = [];

  const window = {
    webkit: {messageHandlers: {cordisNative: {postMessage(msg) { posted.push(msg); }}}},
    chat: {
      disconnect(message) { order.push(`chat.disconnect:${message}`); }
    }
  };
  window.window = window;
  window.top = window;

  vm.runInNewContext(bridgeScript, {
    window,
    setTimeout(fn, delay) {
      const id = ++nextId;
      timers.push({id, fn, delay});
      return id;
    },
    clearTimeout(id) {
      cleared.add(id);
      const idx = timers.findIndex(t => t.id === id);
      if (idx >= 0) timers.splice(idx, 1);
    }
  });

  // All 7 non-interactive timed methods schedule a 15s timeout (openExternalFile blocks on Save dialog)
  const timedCalls = [
    window.cordisNative.bootstrap(),
    window.cordisNative.releaseFiles(["t1"]),
    window.cordisNative.clearFiles(),
    window.cordisNative.reloadPlugins(),
    window.cordisNative.microphoneStatus(),
    window.cordisNative.openExternal("https://example.com"),
    window.cordisNative.cuPromptPermissions({accessibility: true})
  ];
  assert.equal(timers.length, 7);
  assert.ok(timers.every(t => t.delay === 15000));

  // Firing first timer rejects bootstrap with reason === "timeout", resolve the rest
  const firstTimer = timers.shift();
  firstTimer.fn();
  await assert.rejects(timedCalls[0], err => err.reason === "timeout");
  for (let i = 1; i < timedCalls.length; i++) {
    window.__cordisNativeDeliver({id: posted[i].id, result: true});
  }
  await Promise.all(timedCalls.slice(1));
  assert.equal(timers.length, 0);

  // pickFiles, stageToken, and openExternalFile (user Save dialog) have NO 15s timeout
  const pickP = window.cordisNative.pickFiles().catch(err => {
    order.push(`reject:pickFiles:${err.reason}`);
    return err;
  });
  const stageP = window.cordisNative.stageToken("tok-1", {index: 1, count: 1}).catch(err => {
    order.push(`reject:stageToken:${err.reason}`);
    return err;
  });
  const extFileP = window.cordisNative.openExternalFile({contentUrl: "/v1/f", name: "f.pdf"}).catch(err => {
    order.push(`reject:openExternalFile:${err.reason}`);
    return err;
  });
  assert.equal(timers.length, 0, "pickFiles, stageToken, and openExternalFile must not schedule timeouts");

  const bootPending = window.cordisNative.bootstrap().catch(err => {
    order.push(`reject:bootstrap:${err.reason}`);
    return err;
  });
  assert.equal(timers.length, 1);
  const bootTimerId = timers[0].id;

  // Disconnect push rejects all pending calls with reason "disconnected" BEFORE forwarding to window.chat.disconnect
  window.__cordisNativeDeliver({push: "disconnect", message: "Bridge lost"});
  assert.ok(cleared.has(bootTimerId), "disconnect must clear pending invoke timers");
  assert.equal(order[0], "chat.disconnect:Bridge lost");
  const [pickErr, stageErr, extFileErr, bootErr] = await Promise.all([pickP, stageP, extFileP, bootPending]);
  assert.equal(pickErr.reason, "disconnected");
  assert.equal(stageErr.reason, "disconnected");
  assert.equal(extFileErr.reason, "disconnected");
  assert.equal(bootErr.reason, "disconnected");
});

test("openSource 60s timeout, run.queued/run.running prompt dedup, Save original error restore, pairing label+retry, and pickBrowserFiles focus fallback", async () => {
  // 1. openSource content-url 60s timeout
  {
    const {browser, rawTimers} = client((path, options) => {
      if (path === "/v1/threads/1") return Response.json({thread: {id: 1}});
      if (path === "/v1/threads/1/sources/open") return Response.json({name: "big.pdf", "content-url": "/v1/big"});
      if (path === "/v1/big") {
        return new Promise((_, reject) => {
          options.signal.addEventListener("abort", () => reject(options.signal.reason || new DOMException("Aborted", "AbortError")));
        });
      }
      assert.fail(path);
    });
    browser.setSelectedThreadId(1);
    const opening = browser.openSource({});
    while (!rawTimers.some(t => t.delay === 60000)) await new Promise(r => setImmediate(r));
    const dlTimer = rawTimers.find(t => t.delay === 60000);
    dlTimer.fn();
    await assert.rejects(opening, err => err.reason === "timeout" && /Timed out downloading big\.pdf/.test(err.message));
  }

  // 2. run.queued + run.running both before prompt only fetch /v1/threads/:id once
  {
    let pushSse;
    let threadFetches = 0;
    let resolveSecondFetch;
    const encoder = new TextEncoder();
    const {browser} = client(
      path => {
        if (path === "/v1/threads/5") {
          threadFetches++;
          if (threadFetches === 2) return new Promise(resolve => { resolveSecondFetch = resolve; });
          return Response.json({thread: {id: 5, title: "T"}, head: threadFetches, messages: []});
        }
        if (path === "/v1/threads/5/runs") return Response.json({run: {id: "dedup-run", status: "queued"}}, {status: 202});
        if (path === "/v1/runs/dedup-run") return Response.json({run: {id: "dedup-run", status: "queued"}});
        assert.fail(path);
      },
      {
        onEvents() {
          const stream = new ReadableStream({
            start(c) {
              pushSse = (ev, payload) => c.enqueue(encoder.encode(`event: ${ev}\ndata: ${JSON.stringify(payload)}\n\n`));
            }
          });
          return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
        }
      }
    );
    browser.setSelectedThreadId(5);
    const turn = browser.runTurn(false, {text: "hi"});
    while (!resolveSecondFetch || !pushSse) await new Promise(r => setImmediate(r));
    pushSse("run.running", {"run-id": "dedup-run", payload: {}});
    await new Promise(r => setImmediate(r));
    assert.equal(threadFetches, 2, "run.queued + run.running must only issue one prompt thread fetch");
    resolveSecondFetch(Response.json({thread: {id: 5, title: "T"}, head: 2, messages: []}));
    await new Promise(r => setImmediate(r));
    pushSse("run.completed", {"run-id": "dedup-run", payload: {}});
    await turn;
  }

  // 3. Save original restores button label and calls cordisHost.showError
  {
    const shownErrors = [];
    const {browser, window, dialogs} = client(path => {
      if (path === "/v1/threads/1/sources/open") {
        return Response.json({name: "clip.mp4", uuid: "vid-9", "video-viewer-url": "/video-viewer.html?uuid=vid-9#viewer=g"});
      }
      if (path.includes("/media-token")) return new Response("", {status: 500});
      assert.fail(path);
    });
    window.cordisHost = {showError(e) { shownErrors.push(e); }};
    browser.setSelectedThreadId(1);
    await browser.openSource({});
    const saveBtn = dialogs[0].children.find(c => c.textContent === "Save original");
    assert.ok(saveBtn);
    await saveBtn.onclick();
    assert.equal(saveBtn.textContent, "Save original");
    assert.equal(saveBtn.disabled, false);
    assert.equal(shownErrors.length, 1);
  }

  // 4. Pairing dialog has visible <label for> and cancelled pairing can be retried
  {
    const winListeners = new Map();
    const removed = [];
    const byId = new Map();
    const dialogs = [];
    const window = {
      location: {hash: "", pathname: "/", search: ""},
      addEventListener(type, fn) {
        if (!winListeners.has(type)) winListeners.set(type, []);
        winListeners.get(type).push(fn);
      },
      removeEventListener() {},
      dispatchEvent() {}
    };
    const makeNode = tag => ({
      tag, children: [], style: {},
      append(...nodes) { this.children.push(...nodes); if (this.id) byId.set(this.id, this); },
      setAttribute() {},
      showModal() { this.open = true; dialogs.push(this); },
      close() { this.open = false; },
      remove() { byId.delete(this.id); removed.push(this); }
    });
    const document = {
      getElementById(id) { return byId.get(id) || null; },
      createElement: makeNode,
      body: {append(node) { if (node.id) byId.set(node.id, node); }}
    };
    const timers = [];
    let nextTimerId = 0;
    vm.runInNewContext(script, {
      window, document, history: {replaceState() {}},
      fetch: async path => path === "/auth/pair"
        ? Response.json({token: "paired-tok"})
        : Response.json({cursor: 0}),
      crypto: webcrypto, AbortController, URL, Blob, TextDecoder,
      setTimeout(fn, delay) { const id = ++nextTimerId; timers.push({id, fn, delay}); return id; },
      clearTimeout(id) { const i = timers.findIndex(t => t.id === id); if (i >= 0) timers.splice(i, 1); }
    });

    const firstAttempt = window.cordisBrowser.apiJson("GET", "/v1/state");
    assert.equal(dialogs.length, 1);
    const form = dialogs[0].children[0];
    const label = form.children.find(c => c.tag === "label");
    assert.ok(label && label.htmlFor === "pair-ticket-input" && label.textContent.length > 0);
    dialogs[0].oncancel();
    await assert.rejects(firstAttempt, /cancelled/);
    assert.equal(removed.length, 1);

    // Retry pairing
    const retryAttempt = window.cordisBrowser.apiJson("GET", "/v1/state");
    assert.equal(dialogs.length, 2);
    const retryForm = dialogs[1].children[0];
    const input = retryForm.children.find(c => c.tag === "input");
    input.value = "good-ticket";
    await retryForm.onsubmit({preventDefault() {}});
    await retryAttempt;
  }

  // 5. pickBrowserFiles focus fallback (~300ms) when 'oncancel' is unsupported
  {
    const winListeners = new Map();
    const timers = [];
    let nextTimerId = 0;
    let lastInput = null;
    const window = {
      location: {hash: "#ticket=ok", pathname: "/", search: ""},
      addEventListener(type, fn) {
        if (!winListeners.has(type)) winListeners.set(type, []);
        winListeners.get(type).push(fn);
      },
      removeEventListener(type, fn) {
        const list = winListeners.get(type) || [];
        const i = list.indexOf(fn);
        if (i >= 0) list.splice(i, 1);
      },
      dispatchEvent() {}
    };
    const document = {
      createElement(tag) {
        const el = {tag, children: [], append() {}, setAttribute() {}, click() {}, remove() {}};
        if (tag === "input") lastInput = el;
        return el;
      },
      body: {append() {}}
    };
    vm.runInNewContext(script, {
      window, document, history: {replaceState() { window.location.hash = ""; }},
      fetch: async path => path === "/auth/pair" ? Response.json({token: "tok"}) : Response.json({cursor: 0}),
      crypto: webcrypto, AbortController, URL, Blob, TextDecoder,
      setTimeout(fn, delay) { const id = ++nextTimerId; timers.push({id, fn, delay}); return id; },
      clearTimeout(id) { const i = timers.findIndex(t => t.id === id); if (i >= 0) timers.splice(i, 1); }
    });

    const picked = window.cordisBrowser.pickFiles();
    while (!lastInput) await new Promise(r => setImmediate(r));
    for (const fn of (winListeners.get("focus") || []).slice()) fn();
    const focusTimer = timers.find(t => t.delay === 300);
    assert.ok(focusTimer, "Focus fallback must schedule ~300ms timer");
    focusTimer.fn();
    assert.deepEqual([...(await picked)], []);
  }
});

test("chat.css and index.html satisfy root overflow, dark tokens, table wrapping, responsive header, and listbox ARIA", async () => {
  const indexHtml = await readFile(new URL("../native/web/index.html", import.meta.url), "utf8");
  const webCss = await readFile(new URL("../native/web/chat.css", import.meta.url), "utf8");
  assert.match(webCss, /html,\s*body\s*\{\s*height:\s*100%;\s*overflow:\s*hidden;\s*\}/);
  assert.match(webCss, /@media \(prefers-color-scheme:\s*dark\)/);
  assert.ok(webCss.includes("--button-hover:"), "chat.css must define --button-hover");
  assert.ok(webCss.includes("--scrim:"), "chat.css must define --scrim");
  assert.ok(webCss.includes("--dialog-shadow:"), "chat.css must define --dialog-shadow");
  assert.ok(webCss.includes("--line:"), "chat.css must define --line");
  assert.ok(webCss.includes("--surface-subtle:"), "chat.css must define --surface-subtle");
  assert.match(webCss, /\.prose\s*:is\(th,\s*td\)\s*\{[^}]*overflow-wrap:\s*break-word;\s*word-break:\s*normal;/);
  assert.match(webCss, /\.prose:has\([^\n]*pre[^\n]*\)\s*\{\s*white-space:\s*normal;\s*\}/);
  assert.match(webCss, /main:not\(\.empty-chat\):not\(\.with-workspace\)\s*>\s*header\s*\{[^}]*flex-wrap:\s*wrap;/);
  assert.match(indexHtml, /<div id="catalog" role="listbox"/);
});

test("chat.js incremental streaming preserves committed blocks, handles fences, and draft.oninput skips .action sweeps", async () => {
  const elements = new Map();
  let actionQueryCount = 0;
  let streamDelta = null;
  let finishTurn = null;
  const renderedInputs = [];

  function makeEl(id = "", tag = "div") {
    const classSet = new Set();
    const attrs = {};
    const el = {
      id, tagName: tag.toUpperCase(), className: "", textContent: "", title: "",
      placeholder: "", value: "", hidden: false, disabled: false, open: false,
      scrollTop: 0, scrollHeight: 200, clientHeight: 200,
      dataset: {}, style: {}, children: [], attrs, parentNode: null,
      classList: {
        add(c) { classSet.add(c); },
        remove(c) { classSet.delete(c); },
        contains(c) { return classSet.has(c); },
        toggle(c, f) { const n = f === undefined ? !classSet.has(c) : Boolean(f); if (n) classSet.add(c); else classSet.delete(c); return n; }
      },
      setAttribute(k, v) { attrs[k] = String(v); },
      getAttribute(k) { return attrs[k] ?? null; },
      removeAttribute(k) { delete attrs[k]; },
      append(...nodes) {
        for (const n of nodes) {
          if (!n) continue;
          if (n._isFrag) {
            for (const c of [...n.childNodes]) {
              c.parentNode = this;
              this.children.push(c);
            }
            n.childNodes = [];
          } else {
            if (typeof n === "object") n.parentNode = this;
            this.children.push(n);
          }
        }
      },
      prepend(...nodes) { this.children.unshift(...nodes); },
      replaceChildren(...nodes) { this.children = []; this.append(...nodes); },
      remove() {
        if (this.parentNode?.children) {
          const i = this.parentNode.children.indexOf(this);
          if (i >= 0) this.parentNode.children.splice(i, 1);
        }
      },
      focus() {},
      blur() {},
      select() {},
      addEventListener() {},
      removeEventListener() {},
      querySelector() { return null; },
      querySelectorAll() { return []; },
      closest() { return mainEl; },
      getClientRects() { return []; },
      showModal() {},
      close() {}
    };
    if (tag === "template") {
      el._html = "";
      el.content = {
        _isFrag: true,
        childNodes: [],
        querySelectorAll: () => []
      };
      Object.defineProperty(el, "innerHTML", {
        get() { return el._html; },
        set(v) {
          el._html = v;
          const p = makeEl("", "p");
          p.textContent = v;
          el.content.childNodes = [p];
        }
      });
    }
    return el;
  }

  const mainEl = makeEl("", "main");
  const getById = id => {
    if (!elements.has(id)) elements.set(id, makeEl(id));
    return elements.get(id);
  };
  getById("wordmark").textContent = "Cordis";
  getById("new-thread-label").textContent = "New thread";
  getById("thread-list-label").textContent = "Threads";
  getById("create").textContent = "Create thread";
  const bodyEl = makeEl("body", "body");

  const windowObj = {
    location: {hostname: "127.0.0.1", href: "http://127.0.0.1/", hash: "", pathname: "/", search: ""},
    addEventListener() {},
    markdownit: () => ({
      renderer: {rules: {}},
      utils: {escapeHtml: s => s},
      render: s => { renderedInputs.push(s); return s; }
    }),
    cordisBrowser: {
      isBrowserMode: true,
      apiJson: async (method, path) => {
        if (method === "GET" && path === "/v1/threads") return {threads: [{id: 1, title: "T"}]};
        if (method === "GET" && path === "/v1/state") return {thread: {id: 1, title: "T"}, messages: [], pending: false, model: "m1", presentation: {name: "Cordis"}};
        if (method === "GET" && path === "/v1/computer-use/status") return {enabled: false};
        return {ok: true};
      },
      runTurn: (_retry, _params, onEvent) => {
        streamDelta = onEvent;
        return new Promise(resolve => { finishTurn = resolve; });
      },
      onEvent: () => () => {},
      getSelectedThreadId: () => null,
      setSelectedThreadId: () => {},
      closeSource: async () => true,
      canUseNativeDrop: () => false
    }
  };
  const documentObj = {
    body: bodyEl,
    head: getById("head"),
    title: "",
    getElementById: getById,
    createElement: tag => makeEl("", tag),
    addEventListener() {},
    querySelector: () => null,
    querySelectorAll(sel) {
      if (sel === ".action") actionQueryCount++;
      return [];
    }
  };

  vm.runInNewContext(chatScript, {
    window: windowObj, document: documentObj, URL, AbortController,
    setTimeout: fn => { fn(); return 1; }, clearTimeout() {},
    requestAnimationFrame: fn => { fn(); return 1; }, cancelAnimationFrame() {},
    Promise, Set, Map, Math, Date, performance: {now: () => 0}
  });
  await new Promise(resolve => setImmediate(resolve));

  // Typing in #draft must update #send.disabled without sweeping .action
  const countBeforeType = actionQueryCount;
  getById("draft").value = "hello";
  getById("draft").oninput();
  assert.equal(getById("send").disabled, false);
  assert.equal(actionQueryCount, countBeforeType, "draft.oninput must not querySelectorAll('.action')");

  // Start streaming and check incremental block stability
  getById("composer").onsubmit({preventDefault() {}});
  await new Promise(resolve => setImmediate(resolve));

  streamDelta({type: "delta", text: "First block\n\nSecond\n"});
  const transcript = getById("transcript");
  const liveProse = transcript.children[0].children[1];
  const committedNode = liveProse.children[0];
  assert.equal(committedNode.textContent, "First block\n\n");

  renderedInputs.length = 0;
  streamDelta({type: "delta", text: "continues\n\n```js\na\n\nb\n```"});
  assert.equal(liveProse.children[0], committedNode, "Committed block DOM node must not be replaced");
  assert.equal(renderedInputs.some(s => s.includes("First block")), false, "Committed block must not be re-parsed");

  // Code fence containing blank line must not split inside the fence
  renderedInputs.length = 0;
  streamDelta({type: "delta", text: "\n\nAfter fence"});
  const lastTailArg = renderedInputs.at(-1);
  assert.ok(lastTailArg.includes("After fence"));

  finishTurn({thread: {id: 1, title: "T"}, messages: [{role: "assistant", turn: 1, content: "done"}], pending: false});
  await new Promise(resolve => setImmediate(resolve));
});

test("chat.js skips /v1/computer-use/status completely when /v1/state reports computer_use_available: false", async () => {
  const elements = new Map();
  let cuCalls = 0;
  function makeEl(id = "", tag = "div") {
    const classSet = new Set();
    return {
      id, tagName: tag.toUpperCase(), className: "", textContent: "", title: "",
      placeholder: "", value: "", hidden: false, disabled: false, open: false,
      scrollTop: 0, scrollHeight: 200, clientHeight: 200,
      dataset: {}, style: {}, children: [], attrs: {}, parentNode: null,
      classList: {
        add(c) { classSet.add(c); }, remove(c) { classSet.delete(c); },
        contains(c) { return classSet.has(c); }, toggle() { return false; }
      },
      setAttribute(k, v) { this.attrs[k] = String(v); },
      getAttribute(k) { return this.attrs[k] ?? null; },
      removeAttribute(k) { delete this.attrs[k]; },
      append(...nodes) { this.children.push(...nodes); },
      prepend(...nodes) { this.children.unshift(...nodes); },
      replaceChildren(...nodes) { this.children = [...nodes]; },
      remove() {}, focus() {}, blur() {}, select() {},
      addEventListener() {}, removeEventListener() {},
      querySelector() { return null; }, querySelectorAll() { return []; },
      closest() { return mainEl; }, getClientRects() { return []; },
      showModal() {}, close() {}
    };
  }
  const mainEl = makeEl("", "main");
  const getById = id => (elements.has(id) ? elements.get(id) : (elements.set(id, makeEl(id)), elements.get(id)));
  getById("wordmark").textContent = "Cordis";
  getById("new-thread-label").textContent = "New thread";
  getById("thread-list-label").textContent = "Threads";
  getById("create").textContent = "Create thread";
  let eventListener = null;
  const windowObj = {
    location: {hostname: "127.0.0.1", href: "http://127.0.0.1/", hash: "", pathname: "/", search: ""},
    addEventListener() {},
    markdownit: () => ({renderer: {rules: {}}, utils: {escapeHtml: s => s}, render: s => s}),
    cordisBrowser: {
      isBrowserMode: true,
      apiJson: async (_m, path) => {
        if (path === "/v1/threads") return {threads: []};
        if (path === "/v1/state") return {thread: null, messages: [], pending: false, model: "m1", presentation: {name: "Cordis"}, computer_use_available: false};
        if (path === "/v1/computer-use/status") { cuCalls++; throw new Error("Must not call"); }
        return {ok: true};
      },
      onEvent: fn => { eventListener = fn; return () => {}; },
      getSelectedThreadId: () => null,
      setSelectedThreadId: () => {},
      closeSource: async () => true,
      canUseNativeDrop: () => false
    }
  };
  const documentObj = {
    body: makeEl("body", "body"), head: getById("head"), title: "",
    getElementById: getById, createElement: tag => makeEl("", tag),
    addEventListener() {}, querySelector: () => null, querySelectorAll: () => []
  };
  vm.runInNewContext(chatScript, {
    window: windowObj, document: documentObj, URL, AbortController,
    setTimeout, clearTimeout, requestAnimationFrame: fn => fn(), cancelAnimationFrame() {},
    Promise, Set, Map, Math, Date
  });
  await new Promise(resolve => setImmediate(resolve));
  eventListener("stream.resync", {});
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(cuCalls, 0);
});

test("chat.js renders elevated k9-art cards with typed badges, .k9-dl Download, and PaneProbe invariants", () => {
  const {document} = makeMiniDom();
  const blockMatch = chatScript.match(/const ARTIFACT_DL_ICON =[\s\S]*?function drawAttachments\(container, files, remove(?:, msgCtx)?\) \{[\s\S]*?\n\}/);
  assert.ok(blockMatch, "chat.js must define ARTIFACT_DL_ICON, artifactMeta, and drawAttachments");

  const opened = [];
  const win = {cordisBrowser: {openSource: params => opened.push(params)}};
  const sandbox = {
    window: win,
    document,
    fetch: async () => new Response(""),
    Intl,
    URL,
    Blob,
    Date,
    setTimeout,
    clearTimeout,
    busy: false,
    offline: false,
    actionsDirty: false,
    state: {"source-extensions": {docx: true, pdf: true, csv: true}},
    isQuarantined(obj) {
      if (!obj || typeof obj !== "object") return false;
      if (obj.quarantined === true) return true;
      const st = String(obj["quarantine-state"] ?? obj.quarantine_state ?? "").toLowerCase();
      return st === "quarantined";
    },
    quarantineMessage() { return "This file is quarantined and cannot be viewed or downloaded."; },
    workspaceExt: {
      attachmentActions(file, locked) {
        const save = document.createElement("button");
        save.className = "link action";
        save.textContent = "Save to case";
        save.disabled = locked;
        const link = document.createElement("button");
        link.className = "link action";
        link.textContent = "Link / Review";
        link.disabled = locked;
        return [save, link];
      }
    },
    element(tag, cls, text) {
      const n = document.createElement(tag);
      if (cls) n.className = cls;
      if (text != null) n.textContent = text;
      return n;
    },
    openSource: params => opened.push(params),
    ensureOnline() {},
    showError() {},
    encodeURIComponent
  };
  vm.runInNewContext(`${blockMatch[0]}; this.drawAttachments = drawAttachments;`, sandbox);

  const container = document.createElement("div");
  sandbox.drawAttachments(container, [
    {uuid: "u-docx", name: "Quarterly_Project_Report.docx", size: 24576},
    {uuid: "u-pdf", name: "Quarterly_Project_Report-preview.pdf", size: 102400}
  ], false);

  assert.ok(container.classList.contains("published-attachments"), "Published container must carry .published-attachments");
  const cards = container.querySelectorAll(".k9-art");
  assert.equal(cards.length, 2, "Published .docx and .pdf files must render .k9-art artifact cards");
  assert.ok(cards[0].classList.contains("is-docx"));
  assert.ok(cards[1].classList.contains("is-pdf"));
  assert.equal(cards[0].querySelector(".artifact-badge").textContent, "DOCX");
  assert.equal(cards[1].querySelector(".artifact-badge").textContent, "PDF");

  // PaneProbe.swift & accessibility invariants
  const docxChip = cards[0].querySelector(".attachment.is-artifact");
  assert.ok(docxChip.classList.contains("action"));
  assert.equal(docxChip.getAttribute("aria-label"), "Open Quarterly_Project_Report.docx");
  const dlBtn = cards[0].querySelector("button.k9-dl");
  assert.ok(dlBtn, "k9-art card must include .k9-dl Download button");
  assert.equal(dlBtn.getAttribute("aria-label"), "Download Quarterly_Project_Report.docx");
  assert.deepEqual(
    cards[0].querySelectorAll(".k9-art-acts button").map(b => b.textContent),
    ["Save to case", "Link / Review", "Download"]
  );
});

test("P0 quarantine gate: browser-client.js blocks openSource, showVideo, and downloadFile for quarantined items without fetching bytes or creating blobs", async () => {
  const fetchedPaths = [];
  const {browser, dialogs, createdBlobs} = client((path) => {
    fetchedPaths.push(path);
    if (path === "/v1/workspace/sources/open") {
      return Response.json({
        uuid: "q-img",
        name: "evidence.png",
        kind: "image",
        quarantined: true,
        "quarantine-reason": "Pending legal review",
        "content-url": "/v1/workspace/files/q-img/content",
        "figure-image": "data:image/png;base64,iVBORw0KGgo=",
        "video-viewer-url": "/video-viewer.html?uuid=q-img#viewer=grant-q"
      });
    }
    if (path === "/v1/cases/7/sources/open") {
      return Response.json({
        uuid: "q-vid",
        name: "clip.mp4",
        kind: "video",
        "quarantine-state": "quarantined",
        "video-viewer-url": "/video-viewer.html?uuid=q-vid#viewer=grant-v",
        "content-url": "/v1/workspace/files/q-vid/content"
      });
    }
    assert.fail(`Quarantined item must NEVER fetch ${path}`);
  });

  // 1. Quarantined params rejected BEFORE even POSTing /sources/open
  await assert.rejects(
    browser.openSource({uuid: "q0", quarantined: true}),
    err => err.reason === "quarantined" && err.status === 403
  );
  assert.equal(fetchedPaths.length, 0, "Quarantined params must fail closed before any network call");

  // 2. Server returns quarantined image preview -> must NOT fetch content-url, create blob:, or open dialog
  await assert.rejects(
    browser.openSource({uuid: "q-img"}),
    err => err.reason === "quarantined" && /Pending legal review/i.test(err.message)
  );
  assert.deepEqual(fetchedPaths, ["/v1/workspace/sources/open"]);
  assert.equal(createdBlobs.length, 0, "Zero blob: URLs may be created for quarantined source");
  assert.equal(dialogs.length, 0, "Zero source/video dialogs may mount for quarantined source");

  // 3. Server returns quarantine-state: "quarantined" video preview -> must NOT open video viewer
  await assert.rejects(
    browser.openSource({"case-id": 7, uuid: "q-vid"}),
    err => err.reason === "quarantined" && err.status === 403
  );
  assert.equal(dialogs.length, 0, "Quarantined video must NEVER mount /video-viewer.html iframe");

  // 4. downloadFile rejects quarantined file objects before any fetch
  const fetchesBeforeDl = fetchedPaths.length;
  await assert.rejects(
    browser.downloadFile({uuid: "q-img", name: "evidence.png", quarantine_state: "quarantined"}),
    err => err.reason === "quarantined" && err.status === 403
  );
  assert.equal(fetchedPaths.length, fetchesBeforeDl, "downloadFile must not fetch quarantined bytes");
  assert.equal(createdBlobs.length, 0);
});

test("P0 CSP & quarantine gate: chat.js uses real markdown-it without inline style= on aligned tables, uses data: CSS, and gates quarantined attachments/citations/addFiles", async () => {
  const mdUmd = await readFile(new URL("../native/web/vendor/markdown-it.umd.min.js", import.meta.url), "utf8");
  const mdCtx = {window: {}, self: {}};
  mdCtx.window = mdCtx;
  vm.runInNewContext(mdUmd, mdCtx);
  const realMarkdownIt = mdCtx.markdownit;
  assert.equal(typeof realMarkdownIt, "function", "vendor markdown-it must load");

  // Verify markdown-it table alignment rules from chat.js rewrite style="text-align:..." -> data-align="..."
  const rulesMatch = chatScript.match(/const markdown = window\.markdownit\([\s\S]*?markdown\.renderer\.rules\.td_open = renderTableCellOpen;/);
  assert.ok(rulesMatch, "chat.js must define th_open/td_open alignment rules");
  const mdSandbox = {window: {markdownit: realMarkdownIt}};
  vm.runInNewContext(`${rulesMatch[0]}; this.markdown = markdown;`, mdSandbox);
  const tableHtml = mdSandbox.markdown.render("| L | C | R |\n| :--- | :---: | ---: |\n| 1 | 2 | 3 |", {webLinks: true});
  assert.equal(/\bstyle\s*=/i.test(tableHtml), false, `Rendered markdown table must have ZERO inline style= attrs: ${tableHtml}`);
  assert.ok(tableHtml.includes('data-align="left"'), "Left-aligned column must carry data-align='left'");
  assert.ok(tableHtml.includes('data-align="center"'), "Center-aligned column must carry data-align='center'");
  assert.ok(tableHtml.includes('data-align="right"'), "Right-aligned column must carry data-align='right'");

  // Verify chat.css styles [data-align="left|center|right"]
  const webCss = await readFile(new URL("../native/web/chat.css", import.meta.url), "utf8");
  assert.match(webCss, /\.prose\s+:is\(th,\s*td\)\[data-align="left"\]\s*\{\s*text-align:\s*left;\s*\}/);
  assert.match(webCss, /\.prose\s+:is\(th,\s*td\)\[data-align="center"\]\s*\{\s*text-align:\s*center;\s*\}/);
  assert.match(webCss, /\.prose\s+:is\(th,\s*td\)\[data-align="right"\]\s*\{\s*text-align:\s*right;\s*\}/);

  // Verify drawAttachments, citationButton, and addFiles block quarantined files
  const {document} = makeMiniDom();
  const qFnMatch = chatScript.match(/function isQuarantined\(obj\)[\s\S]*?function quarantineMessage\(obj\)[\s\S]*?\n\}/);
  const blockMatch = chatScript.match(/const ARTIFACT_DL_ICON =[\s\S]*?function citationButton\(row, source, index\) \{[\s\S]*?\n\}/);
  const addFilesMatch = chatScript.match(/function addFiles\(files\) \{[\s\S]*?\n\}/);
  assert.ok(qFnMatch && blockMatch && addFilesMatch);

  const opened = [];
  const released = [];
  const notices = [];
  const draftEl = document.createElement("textarea");
  draftEl.id = "draft";
  draftEl.focus = () => {};
  const draftFilesEl = document.createElement("div");
  draftFilesEl.id = "draft-files";
  const noticeEl = document.createElement("div");
  noticeEl.id = "notice";
  const sandbox = {
    window: {cordisBrowser: {openSource: p => opened.push(p)}},
    document,
    byId: id => ({draft: draftEl, "draft-files": draftFilesEl, notice: noticeEl}[id] || document.createElement("div")),
    fetch: async () => new Response(""),
    Intl, URL, Blob, Date, setTimeout, clearTimeout, encodeURIComponent,
    busy: false, offline: false, actionsDirty: false, attachments: [],
    state: {"source-extensions": {png: true, pdf: true, docx: true}},
    workspaceExt: {attachmentActions: () => [document.createElement("button")]},
    element(tag, cls, text) {
      const n = document.createElement(tag);
      if (cls) n.className = cls;
      if (text != null) n.textContent = text;
      return n;
    },
    ensureOnline() {},
    showError(e) { notices.push(e?.message || String(e)); },
    notice(msg) { notices.push(msg); },
    releaseFiles(tokens) { released.push(...tokens); },
    drawDraftFiles() {},
    syncControls() {}
  };
  vm.runInNewContext(`${qFnMatch[0]}\n${blockMatch[0]}\n${addFilesMatch[0]}\nthis.drawAttachments = drawAttachments; this.citationButton = citationButton; this.addFiles = addFiles;`, sandbox);

  const container = document.createElement("div");
  sandbox.drawAttachments(container, [
    {uuid: "q-doc", name: "Draft_Report.docx", quarantined: true, size: 1024},
    {uuid: "ok-doc", name: "Clean.docx", size: 1024}
  ], false);
  const qChip = container.querySelector(".is-quarantined");
  assert.ok(qChip, "Quarantined attachment must carry .is-quarantined");
  assert.equal(qChip.tagName, "DIV", "Quarantined attachment must NOT render as a clickable <button>");
  assert.ok(!qChip.onclick, "Quarantined attachment must not attach onclick");
  assert.equal(container.querySelectorAll("button.k9-dl").length, 1, "Quarantined artifact must NOT render Download button");

  const qCit = sandbox.citationButton({id: 1}, {uuid: "q-cit", name: "photo.png", "quarantine-state": "quarantined"}, 0);
  assert.equal(qCit.tagName, "SPAN", "Quarantined citation must render non-interactive <span>");
  assert.ok(!qCit.onclick, "Quarantined citation must not attach onclick");
  assert.equal(opened.length, 0);

  sandbox.addFiles([
    {token: "tok-q", name: "bad.png", quarantined: true},
    {token: "tok-ok", name: "good.pdf"}
  ]);
  assert.deepEqual(sandbox.attachments.map(f => f.token), ["tok-ok"], "addFiles must exclude quarantined files");
  assert.deepEqual(released, ["tok-q"], "addFiles must release tokens of rejected quarantined files");
  assert.ok(notices.some(m => /quarantined/i.test(m)));
});

test("P0/P1/P2 video-viewer.js: 403/401/404/quarantined never falls back to media-token, expiry retries cap at 1, loadedmetadata never stacks, and open rename dialog does not throw", async () => {
  const viewerJs = await readFile(new URL("../native/web/video-viewer.js", import.meta.url), "utf8");

  // 1. HTTP 403 quarantined status -> ZERO /media-token POSTs, ZERO /transcript GETs, empty video.src
  {
    const paths = [];
    const h = createVideoViewerHarness({
      search: "?uuid=q-vid&t=0",
      hash: "#viewer=grant-q",
      fetchHandler: async (path) => {
        paths.push(path);
        if (path.endsWith("/status")) {
          return {
            ok: false,
            status: 403,
            async json() { return {error: {message: "Quarantined media", reason: "quarantined"}}; }
          };
        }
        assert.fail(`Quarantined 403 must never request ${path}`);
      }
    });
    await h.run(viewerJs);
    assert.deepEqual(paths, ["/v1/media/q-vid/status"]);
    assert.equal(h.document.getElementById("video").src || "", "", "video.src must remain empty for quarantined 403");
    assert.equal(h.document.getElementById("btn-retry").classList.contains("hidden"), true, "Retry must stay hidden for quarantined media");
    assert.equal(h.timers.length, 0, "Polling must stop when quarantined");
  }

  // 2. HTTP 404 status -> never falls back to attachVideoStream(false)
  {
    const paths = [];
    const h = createVideoViewerHarness({
      search: "?uuid=missing-vid&t=0",
      hash: "#viewer=grant-m",
      fetchHandler: async (path) => {
        paths.push(path);
        return {ok: false, status: 404, async json() { return {error: {message: "Not found"}}; }};
      }
    });
    await h.run(viewerJs);
    assert.equal(paths.some(p => p.includes("/media-token")), false, "404 must not fall back to /media-token");
  }

  // 3. Status 200 with quarantined:true -> never fetches /media-token or /transcript
  {
    const paths = [];
    const h = createVideoViewerHarness({
      search: "?uuid=q2&t=0",
      hash: "#viewer=grant-q2",
      fetchHandler: async (path) => {
        paths.push(path);
        if (path.endsWith("/status")) {
          return {
            ok: true,
            status: 200,
            async json() {
              return {state: "READY", playable_direct: true, quarantined: true, "quarantine-reason": "Restricted"};
            }
          };
        }
        assert.fail(`Quarantined status payload must never fetch ${path}`);
      }
    });
    await h.run(viewerJs);
    assert.deepEqual(paths, ["/v1/media/q2/status"]);
    assert.equal(h.document.getElementById("video").src || "", "");
  }

  // 4. Expiry retry cap (max 1 automatic renewal per error cycle) & no stacked loadedmetadata listeners & rename dialog open guard
  {
    let tokenCalls = 0;
    const h = createVideoViewerHarness({
      search: "?uuid=vid-retry&t=12000",
      hash: "#viewer=grant-r",
      fetchHandler: async (path) => {
        if (path.endsWith("/status")) {
          return {
            ok: true,
            status: 200,
            async json() {
              return {state: "READY", playable_direct: true, file_version: 1, transcript_revision: 1, duration_ms: 60000};
            }
          };
        }
        if (path.endsWith("/transcript")) {
          return {
            ok: true,
            status: 200,
            async json() {
              return {
                status: {state: "READY", playable_direct: true, file_version: 1, transcript_revision: 1, duration_ms: 60000},
                speakers: [{speaker_id: "sp1", display_name: "Officer", color_index: 0}],
                segments: [{seq: 1, speaker_id: "sp1", start_ms: 0, end_ms: 2000, text: "Hello", words: []}]
              };
            }
          };
        }
        if (path.endsWith("/media-token")) {
          tokenCalls += 1;
          return {
            ok: true,
            status: 200,
            async json() {
              // Already expired token (1970 epoch, < harness fake clock) to test retry storm cap
              return {url: `/stream/${tokenCalls}.mp4`, "expires-at": new Date(0).toISOString()};
            }
          };
        }
        return {ok: true, status: 200, async json() { return {}; }};
      }
    });
    await h.run(viewerJs);
    const vidEl = h.document.getElementById("video");
    assert.equal(tokenCalls, 1, "Initial stream requests 1 media-token");
    assert.equal((vidEl.listeners.get("loadedmetadata") || []).length, 1, "Exactly 1 loadedmetadata listener attached");

    // Stream #1 errors BEFORE loadedmetadata fires -> automatic renewal #1 attaches and removes prior listener
    vidEl.dispatchEvent({type: "error"});
    await h.flush();
    assert.equal(tokenCalls, 2, "Expired stream triggers at most 1 automatic renewal");
    assert.equal((vidEl.listeners.get("loadedmetadata") || []).length, 1, "Prior loadedmetadata listener must be removed, never stacked");

    // Renewed stream ALSO errors with expired token -> MUST NOT loop infinitely!
    vidEl.dispatchEvent({type: "error"});
    await h.flush();
    assert.equal(tokenCalls, 2, "Second consecutive error must hit retry cap and stop requesting /media-token");
    assert.equal(h.document.getElementById("status-banner").classList.contains("is-error"), true);

    // Rename dialog already open -> clicking speaker chip must NOT throw InvalidStateError
    const renameDlg = h.document.getElementById("rename-speaker");
    renameDlg.open = true;
    renameDlg.showModal = () => { throw new Error("InvalidStateError: dialog already open"); };
    const chip = h.document.getElementById("transcript-list").children[0]?.children?.find?.(c => c.classList?.contains?.("speaker-chip"));
    if (chip) {
      chip.dispatchEvent({type: "click", target: chip});
      await h.flush();
    }
    assert.equal(renameDlg.open, true);
  }
});

test("chat.js model_presets hardcodes Light/Medium/Heavy selector, defaults to Light, and reconciles legacy models", async () => {
  const presets = [
    {label: "Light", model: "google/gemini-4-hydrogen", description: "Fast responses", default: true},
    {label: "Medium", model: "google/gemini-4-neon", description: "Balanced speed and reasoning"},
    {label: "Heavy", model: "google/gemini-4-argon", description: "Deepest reasoning"}
  ];
  const makeEl = (tag, id = "") => {
    const el = {
      tagName: tag.toUpperCase(), id, className: "", textContent: "", value: "", title: "",
      hidden: false, disabled: false, required: false, children: [], dataset: {},
      style: {setProperty() {}, removeProperty() {}},
      attrs: new Map(),
      classList: {
        _set: new Set(),
        toggle(k, force) { force === undefined ? (this._set.has(k) ? this._set.delete(k) : this._set.add(k)) : (force ? this._set.add(k) : this._set.delete(k)); },
        add(k) { this._set.add(k); }, remove(k) { this._set.delete(k); }, contains(k) { return this._set.has(k); }
      },
      setAttribute(k, v) { this.attrs.set(k, String(v)); },
      getAttribute(k) { return this.attrs.get(k) ?? null; },
      removeAttribute(k) { this.attrs.delete(k); },
      append(...nodes) { for (const n of nodes) { if (n && typeof n === "object") n.parentNode = this; this.children.push(n); } },
      replaceChildren(...nodes) { this.children = []; this.append(...nodes); },
      before() {}, remove() {}, focus() {}, select() {}, addEventListener() {},
      closest(sel) { return sel === "main" ? mainEl : sel === "dialog" ? this : null; },
      querySelector(sel) {
        if (sel === 'label[for="model-id"]') return modelIdLabel;
        if (sel === '#model-form button[type="submit"]') return modelSubmitBtn;
        return null;
      },
      querySelectorAll() { return []; },
      showModal() { this.open = true; },
      close() { this.open = false; },
      get firstElementChild() { return this.children[0] || null; }
    };
    return el;
  };
  const elements = new Map();
  const getById = id => {
    if (!elements.has(id)) elements.set(id, makeEl("div", id));
    return elements.get(id);
  };
  const mainEl = makeEl("main");
  const modelIdLabel = makeEl("label");
  const modelSubmitBtn = makeEl("button");
  const apiCalls = [];
  const windowObj = {
    location: {href: "https://app.example.invalid/", origin: "https://app.example.invalid"},
    markdownit: () => ({render: s => s, renderer: {rules: {}}}),
    addEventListener() {}, removeEventListener() {},
    matchMedia: () => ({matches: false, addEventListener() {}}),
    cordisBrowser: {
      apiJson: async (method, path, body) => {
        apiCalls.push({method, path, body});
        if (path === "/v1/threads") return {threads: []};
        if (path === "/v1/state") {
          return {
            thread: null,
            messages: [],
            model: "anthropic/claude-sonnet-4.5",
            computer_use_available: false,
            presentation: {name: "Rodeo", model_presets: presets}
          };
        }
        if (method === "PUT" && path === "/v1/model") return {model: body.model};
        return {};
      },
      onEvent() {}, setSelectedThreadId() {}, getSelectedThreadId: () => null,
      connectEvents() {}, send() {}, stop() {}, openSource() {}, downloadFile() {}, uploadFiles() {}
    }
  };
  const documentObj = {
    title: "",
    body: makeEl("body"),
    head: makeEl("head"),
    documentElement: makeEl("html"),
    getElementById: getById,
    createElement: tag => makeEl(tag),
    addEventListener() {},
    querySelector: () => null,
    querySelectorAll: () => []
  };
  vm.runInNewContext(chatScript, {
    window: windowObj, document: documentObj, URL, Blob, AbortController,
    setTimeout, clearTimeout, requestAnimationFrame: fn => fn(), cancelAnimationFrame() {},
    Promise, Set, Map, Math, Date
  });
  await new Promise(resolve => setImmediate(resolve));
  await new Promise(resolve => setImmediate(resolve));

  // Legacy Sonnet 4.5 is reconciled automatically to Light (google/gemini-4-hydrogen)
  assert.equal(getById("model-name").textContent, "Light");
  assert.equal(getById("choose-model").title, "Model: Light");
  assert.ok(
    apiCalls.some(c => c.method === "PUT" && c.path === "/v1/model" && c.body?.model === "google/gemini-4-hydrogen"),
    "Legacy non-preset model must reconcile to Light (google/gemini-4-hydrogen)"
  );

  // Opening dialog shows strictly Light, Medium, Heavy and hides raw model input & discover
  getById("choose-model").onclick();
  assert.equal(getById("model-dialog").open, true);
  assert.equal(getById("model-dialog").classList.contains("preset-mode"), true);
  assert.equal(getById("model-id").hidden, true);
  assert.equal(getById("discover").hidden, true);
  assert.equal(modelIdLabel.hidden, true);
  assert.equal(modelSubmitBtn.hidden, true);
  const options = getById("catalog").children;
  assert.deepEqual(
    options.map(b => [b.dataset.model, b.children[0].children[0].textContent, b.getAttribute("aria-selected")]),
    [
      ["google/gemini-4-hydrogen", "Light", "true"],
      ["google/gemini-4-neon", "Medium", "false"],
      ["google/gemini-4-argon", "Heavy", "false"]
    ]
  );

  // Clicking Medium updates model to google/gemini-4-neon
  options[1].onclick();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(getById("model-dialog").open, false);
  assert.equal(getById("model-name").textContent, "Medium");
  assert.ok(apiCalls.some(c => c.method === "PUT" && c.path === "/v1/model" && c.body?.model === "google/gemini-4-neon"));

  // Clicking Heavy updates model to google/gemini-4-argon
  getById("choose-model").onclick();
  getById("catalog").children[2].onclick();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(getById("model-name").textContent, "Heavy");
  assert.ok(apiCalls.some(c => c.method === "PUT" && c.path === "/v1/model" && c.body?.model === "google/gemini-4-argon"));
});

test("chat.js forwards msgCtx to attachmentActions for tool/user messages and bridges artifact.created SSE to cordis:artifact-created", async () => {
  const chatScript = await readFile(new URL("../native/web/chat.js", import.meta.url), "utf8");
  const makeEl = (tag) => {
    const classes = new Set();
    const attrs = new Map();
    const node = {
      tagName: String(tag).toUpperCase(),
      id: "",
      textContent: "",
      value: "",
      title: "",
      hidden: false,
      disabled: false,
      open: false,
      children: [],
      dataset: {},
      style: {setProperty() {}, removeProperty() {}},
      classList: {
        add(...cs) { for (const c of cs) if (c) classes.add(c); },
        remove(...cs) { for (const c of cs) classes.delete(c); },
        toggle(c, force) { const on = force === undefined ? !classes.has(c) : Boolean(force); on ? classes.add(c) : classes.delete(c); return on; },
        contains: c => classes.has(c)
      },
      set className(v) { classes.clear(); for (const c of String(v || "").split(/\s+/).filter(Boolean)) classes.add(c); },
      get className() { return [...classes].join(" "); },
      setAttribute(k, v) { attrs.set(k, String(v)); },
      getAttribute: k => attrs.has(k) ? attrs.get(k) : null,
      removeAttribute: k => attrs.delete(k),
      append(...items) {
        for (const item of items) {
          if (item && typeof item === "object") { item.parentNode = node; node.children.push(item); }
        }
      },
      prepend(...items) {
        for (const item of [...items].reverse()) {
          if (item && typeof item === "object") { item.parentNode = node; node.children.unshift(item); }
        }
      },
      before() {},
      replaceChildren(...items) { node.children = []; node.append(...items); },
      get lastElementChild() { return node.children[node.children.length - 1] || null; },
      querySelector(sel) {
        const match = (n) => {
          if (sel === ".tool-log") return n.classList.contains("tool-log");
          if (sel === "summary") return n.tagName === "SUMMARY";
          if (sel === '[data-status="running"]') return n.dataset?.status === "running";
          return false;
        };
        const stack = [...node.children];
        while (stack.length) {
          const cur = stack.shift();
          if (match(cur)) return cur;
          if (cur.children) stack.push(...cur.children);
        }
        return null;
      },
      querySelectorAll(sel) {
        const out = [];
        const stack = [...node.children];
        while (stack.length) {
          const cur = stack.shift();
          if (sel === ".tool-activity" && cur.classList.contains("tool-activity")) out.push(cur);
          else if (sel === '.tool-activity:not([data-status="running"]):not([data-status="succeeded"])'
            && cur.classList.contains("tool-activity")
            && cur.dataset?.status !== "running"
            && cur.dataset?.status !== "succeeded") out.push(cur);
          if (cur.children) stack.push(...cur.children);
        }
        return out;
      },
      closest(sel) {
        let cur = node;
        while (cur) {
          if (sel === ".tool-batch" && cur.classList.contains("tool-batch")) return cur;
          if (sel === "main" && cur.tagName === "MAIN") return cur;
          cur = cur.parentNode;
        }
        return null;
      },
      addEventListener() {},
      removeEventListener() {},
      focus() {},
      select() {},
      close() { node.open = false; },
      showModal() { node.open = true; }
    };
    return node;
  };

  const els = new Map();
  const mainEl = makeEl("main");
  const getById = (id) => {
    if (!els.has(id)) {
      const el = makeEl(id === "composer" || id === "model-form" || id === "thread-form" ? "form"
        : id === "model-dialog" || id === "thread-dialog" ? "dialog" : "div");
      el.id = id;
      if (id === "home-greeting" || id === "reading") el.parentNode = mainEl;
      els.set(id, el);
    }
    return els.get(id);
  };
  for (const id of [
    "sidebar", "threads", "reading", "transcript", "composer", "draft", "draft-files", "attach",
    "send", "stop", "send-hint", "notice", "recovery", "retry", "reload", "fork-root", "title",
    "choose-model", "model-name", "model-dialog", "model-form", "model-id", "discover", "catalog",
    "catalog-status", "thread-dialog", "thread-form", "thread-name", "thread-title", "create",
    "new-thread", "new-thread-label", "toggle-threads", "collapse-sidebar", "scrim", "home-greeting",
    "chat-footer", "upload", "upload-label", "upload-progress", "wordmark", "thread-list-label",
    "drop-hint", "header-context-slot", "header-actions-slot", "sidebar-nav-slot", "sidebar-header-slot",
    "sidebar-footer-slot", "workspace-view-slot", "composer-scope-slot", "composer-actions-slot",
    "composer-status-slot", "home-below-slot"
  ]) getById(id);

  let serverEventHandler = null;
  const dispatchedWindowEvents = [];
  const actionCalls = [];
  class FakeCustomEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.detail = init.detail;
    }
  }
  const initialState = {
    thread: {id: 11, title: "Artifact check"},
    threads: [{id: 11, title: "Artifact check"}],
    messages: [
      {
        id: 101,
        role: "user",
        turn: 1,
        content: "Here is intake.txt",
        attachments: [{uuid: "u-1", name: "intake.txt", size: 120}]
      },
      {
        id: 102,
        role: "tool",
        name: "write_file",
        status: "succeeded",
        turn: 1,
        "call-id": "call-1",
        attachments: [
          {uuid: "t-1", name: "timeline.csv", size: 420},
          {uuid: "t-q", name: "flagged.bin", size: 99, "quarantine-state": "quarantined"}
        ]
      }
    ],
    model: "test-model",
    "source-extensions": true,
    "computer_use_available": false
  };

  const windowObj = {
    markdownit: () => ({render: s => String(s || ""), renderer: {rules: {}}, utils: {escapeHtml: s => String(s || "")}}),
    location: {href: "http://127.0.0.1/", origin: "http://127.0.0.1", search: "", hash: ""},
    navigator: {platform: "MacIntel"},
    matchMedia: () => ({matches: false, addEventListener() {}}),
    addEventListener() {},
    removeEventListener() {},
    dispatchEvent(ev) { dispatchedWindowEvents.push(ev); },
    cordisBrowser: {
      apiJson: async (method, path) => {
        if (method === "GET" && path === "/v1/threads") return {threads: initialState.threads};
        if (method === "GET" && (path === "/v1/state" || path === "/v1/threads/11")) return initialState;
        return {};
      },
      hasHttpApi: () => true,
      onEvent(fn) { serverEventHandler = fn; return () => {}; },
      setSelectedThreadId() {},
      getSelectedThreadId: () => 11,
      connectEvents() {},
      send() {},
      stop() {},
      openSource() {},
      downloadFile() {},
      uploadFiles() {}
    }
  };
  const documentObj = {
    title: "",
    body: makeEl("body"),
    head: makeEl("head"),
    documentElement: makeEl("html"),
    getElementById: getById,
    createElement: tag => makeEl(tag),
    addEventListener() {},
    querySelector: () => null,
    querySelectorAll: () => []
  };

  vm.runInNewContext(chatScript, {
    window: windowObj, document: documentObj, CustomEvent: FakeCustomEvent, URL, Blob, AbortController,
    Intl, setTimeout, clearTimeout, requestAnimationFrame: fn => fn(), cancelAnimationFrame() {},
    Promise, Set, Map, Math, Date
  });
  // Register workspace extension before initial state resolves
  windowObj.cordisHost.registerWorkspace({
    isActive: () => false,
    showChat() {},
    sync() {},
    attachmentActions(file, locked, msgCtx) {
      actionCalls.push({uuid: file.uuid, locked, msgCtx});
      return makeEl("button");
    }
  });
  await new Promise(resolve => setImmediate(resolve));
  await new Promise(resolve => setImmediate(resolve));

  assert.equal(actionCalls.length, 2, "Must call attachmentActions for non-quarantined user & tool attachments only");
  const userCall = actionCalls.find(c => c.uuid === "u-1");
  const toolCall = actionCalls.find(c => c.uuid === "t-1");
  assert.deepEqual({...userCall?.msgCtx}, {role: "user", toolName: "", messageId: 101});
  assert.deepEqual({...toolCall?.msgCtx}, {role: "tool", toolName: "write_file", messageId: 102});
  assert.equal(actionCalls.some(c => c.uuid === "t-q"), false, "Quarantined tool attachments must stay blocked from attachmentActions");

  // SSE artifact.created dispatches CustomEvent("cordis:artifact-created") on window
  assert.equal(typeof serverEventHandler, "function");
  const payload = {"case-ids": [4], "thread-id": 11, files: [{uuid: "t-1", name: "timeline.csv"}]};
  serverEventHandler("artifact.created", payload);
  const bridged = dispatchedWindowEvents.find(ev => ev.type === "cordis:artifact-created");
  assert.ok(bridged, "artifact.created SSE must dispatch cordis:artifact-created CustomEvent on window");
  assert.deepEqual(bridged.detail, payload);
});

test("browser-client forwards run.delta, run.tool, and run.tool-preparing to onEvent listeners for direct API runs", async () => {
  let controller = null;
  const encoder = new TextEncoder();
  const seen = [];

  const {browser, apiJson} = client(
    () => Response.json({}),
    {
      health: () => Response.json({cursor: 1}),
      onEvents() {
        const stream = new ReadableStream({start(c) { controller = c; }});
        return new Response(stream, {status: 200, headers: {"Content-Type": "text/event-stream"}});
      }
    }
  );
  browser.onEvent((type, payload) => {
    if (type.startsWith("run.")) seen.push({type, payload: {...payload}});
  });

  await apiJson("GET", "/v1/state");
  while (!controller) await new Promise(r => setImmediate(r));

  controller.enqueue(encoder.encode(
    `event: run.tool-preparing\ndata: ${JSON.stringify({seq: 2, "run-id": "dock-r1", "thread-id": 42, payload: {}})}\n\n` +
    `event: run.tool\ndata: ${JSON.stringify({seq: 3, "run-id": "dock-r1", "thread-id": 42, payload: {name: "read_pdf", status: "running"}})}\n\n` +
    `event: run.delta\ndata: ${JSON.stringify({seq: 4, "run-id": "dock-r1", "thread-id": 42, payload: {text: "Hello from dock"}})}\n\n` +
    `event: run.completed\ndata: ${JSON.stringify({seq: 5, "run-id": "dock-r1", "thread-id": 42, payload: {status: "completed"}})}\n\n`
  ));
  await new Promise(r => setImmediate(r));
  await new Promise(r => setImmediate(r));

  assert.deepEqual(
    seen.map(s => [s.type, s.payload["run-id"], s.payload["thread-id"]]),
    [
      ["run.tool-preparing", "dock-r1", 42],
      ["run.tool", "dock-r1", 42],
      ["run.delta", "dock-r1", 42],
      ["run.completed", "dock-r1", 42]
    ]
  );
  assert.equal(seen[1].payload.name, "read_pdf");
  assert.equal(seen[2].payload.text, "Hello from dock");
});

