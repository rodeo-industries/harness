import assert from "node:assert/strict";
import {readFile} from "node:fs/promises";
import test from "node:test";
import vm from "node:vm";

const jsSource = await readFile(new URL("../../integrations/integrations.js", import.meta.url), "utf8");

class FakeClassList {
  constructor(el) {
    this.el = el;
    this.set = new Set();
  }
  _syncFromString(str) {
    this.set = new Set(String(str || "").split(/\s+/).filter(Boolean));
  }
  add(...names) {
    for (const n of names) if (n) this.set.add(n);
    this.el._className = Array.from(this.set).join(" ");
  }
  remove(...names) {
    for (const n of names) this.set.delete(n);
    this.el._className = Array.from(this.set).join(" ");
  }
  toggle(name, force) {
    const next = force === undefined ? !this.set.has(name) : Boolean(force);
    if (next) this.set.add(name);
    else this.set.delete(name);
    this.el._className = Array.from(this.set).join(" ");
    return next;
  }
  contains(name) {
    return this.set.has(name);
  }
}

class FakeElement {
  constructor(tagName) {
    this.tagName = String(tagName).toUpperCase();
    this.children = [];
    this.parentNode = null;
    this.attributes = new Map();
    this.dataset = {};
    this._className = "";
    this.classList = new FakeClassList(this);
    this.hidden = false;
    this.disabled = false;
    this.tabIndex = -1;
    this.title = "";
    this.type = "";
    this.textContent = "";
    this.onclick = null;
    this.scrollTop = 0;
  }
  get id() {
    return this.attributes.get("id") || "";
  }
  set id(v) {
    if (v) this.attributes.set("id", String(v));
    else this.attributes.delete("id");
  }
  get className() {
    return this._className;
  }
  set className(v) {
    this._className = String(v || "");
    this.classList._syncFromString(this._className);
  }
  get isConnected() {
    return Boolean(this.parentNode);
  }
  setAttribute(k, v) {
    if (k === "class") this.className = v;
    else this.attributes.set(k, String(v));
  }
  removeAttribute(k) {
    this.attributes.delete(k);
  }
  getAttribute(k) {
    return this.attributes.has(k) ? this.attributes.get(k) : null;
  }
  append(...nodes) {
    for (const node of nodes) {
      if (node == null) continue;
      if (typeof node === "string") {
        this.textContent += node;
      } else {
        node.parentNode = this;
        this.children.push(node);
      }
    }
  }
  replaceChildren(...nodes) {
    for (const child of this.children) child.parentNode = null;
    this.children = [];
    this.append(...nodes);
  }
  contains(node) {
    if (node === this) return true;
    return this.children.some(c => c.contains(node));
  }
  querySelectorAll(sel) {
    const out = [];
    const visit = el => {
      for (const child of el.children) {
        if (sel === ".cordis-shell-page" && child.classList.contains("cordis-shell-page")) out.push(child);
        else if (sel === "[data-focus-key]" && child.dataset?.focusKey) out.push(child);
        visit(child);
      }
    };
    visit(this);
    return out;
  }
  focus() {}
}

function createHarness({cordisNative} = {}) {
  const body = new FakeElement("body");
  const main = new FakeElement("main");
  const sidebarNav = new FakeElement("div");
  sidebarNav.id = "sidebar-nav-slot";
  sidebarNav.hidden = true;
  const headerActions = new FakeElement("div");
  headerActions.id = "header-actions";
  headerActions.hidden = true;
  body.append(sidebarNav, headerActions, main);

  const findById = (root, id) => {
    if (root.id === id) return root;
    for (const child of root.children) {
      const hit = findById(child, id);
      if (hit) return hit;
    }
    return null;
  };

  const doc = {
    body,
    activeElement: null,
    createElement: tag => new FakeElement(tag),
    createElementNS: (_ns, tag) => new FakeElement(tag),
    getElementById: id => findById(body, id),
    querySelector: sel => (sel === "main" ? main : null),
    querySelectorAll: sel => body.querySelectorAll(sel),
    addEventListener: () => {}
  };

  const apiCalls = [];
  const syncHandlers = [];
  const eventHandlers = [];

  const host = {
    slots: {sidebarNav, headerActions},
    element(tag, className, text) {
      const el = new FakeElement(tag);
      if (className) el.className = className;
      if (text !== undefined) el.textContent = String(text);
      return el;
    },
    status(el, text) {
      el.textContent = text || "";
      el.hidden = !text;
    },
    notice() {},
    syncControls() {},
    hasHttpApi: () => true,
    isOffline: () => false,
    apiJson: async (method, path, bodyArg) => {
      apiCalls.push({method, path, body: bodyArg});
      return {providers: []};
    },
    onEvent: fn => eventHandlers.push(fn),
    onSyncControls: fn => syncHandlers.push(fn)
  };

  const win = {
    cordisHost: host,
    ...(cordisNative !== undefined ? {cordisNative} : {}),
    addEventListener: () => {},
    dispatchEvent: () => {}
  };

  const sandbox = {
    window: win,
    document: doc,
    CustomEvent: class CustomEvent {
      constructor(type, init = {}) {
        this.type = type;
        this.detail = init.detail;
      }
    },
    setInterval,
    clearInterval,
    URL,
    Date,
    Map,
    Set,
    Array,
    Promise,
    String,
    Boolean,
    encodeURIComponent
  };
  vm.runInNewContext(jsSource, sandbox, {filename: "integrations.js"});

  return {win, doc, main, sidebarNav, headerActions, apiCalls, syncHandlers, eventHandlers};
}

test("Integrations sidebar entry and page are hidden on web (no window.cordisNative)", () => {
  const h = createHarness();
  assert.equal(h.win.cordisIntegrations, null, "cordisIntegrations should not initialize on web");
  assert.equal(h.doc.getElementById("open-integrations"), null, "#open-integrations must not be mounted on web");
  assert.equal(h.sidebarNav.children.length, 0, "sidebarNav must remain empty on web");
  assert.equal(h.sidebarNav.hidden, true, "sidebarNav must remain hidden when nothing else populates it");
  assert.equal(h.headerActions.children.length, 0, "headerActions must remain empty on web");
  assert.equal(h.doc.getElementById("integrations-page"), null, "#integrations-page must not be mounted on web");
  assert.equal(h.syncHandlers.length, 0, "no syncControls listener should be registered on web");
  assert.equal(h.apiCalls.length, 0, "no /v1/integrations probe should be fired on web");
});

test("Integrations sidebar entry and page are shown on desktop (window.cordisNative present)", async () => {
  const h = createHarness({cordisNative: {bootstrap: () => Promise.resolve({})}});
  assert.ok(h.win.cordisIntegrations, "cordisIntegrations should initialize on desktop");

  const trigger = h.doc.getElementById("open-integrations");
  assert.ok(trigger, "#open-integrations must be mounted on desktop");
  assert.equal(trigger.parentNode, h.sidebarNav, "#open-integrations should be mounted in sidebarNav");
  assert.equal(h.sidebarNav.hidden, false, "sidebarNav should be visible on desktop");
  assert.equal(trigger.getAttribute("aria-label"), "Integrations");

  const page = h.doc.getElementById("integrations-page");
  assert.ok(page, "#integrations-page must be mounted on desktop");
  assert.equal(page.hidden, true, "#integrations-page starts hidden");

  for (const fn of h.syncHandlers) fn({offline: false});
  await Promise.resolve();
  assert.equal(trigger.disabled, false);
  assert.ok(
    h.apiCalls.some(c => c.method === "GET" && c.path === "/v1/integrations"),
    "desktop should probe GET /v1/integrations once online"
  );

  trigger.onclick();
  assert.equal(h.win.cordisIntegrations.isOpen(), true);
  assert.equal(page.hidden, false);
  h.win.cordisIntegrations.close();
  assert.equal(h.win.cordisIntegrations.isOpen(), false);
  assert.equal(page.hidden, true);
});
