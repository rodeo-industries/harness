"use strict";

window.cordisIntegrations = (() => {
  const host = window.cordisHost;
  if (!host) return null;
  // Integrations require native desktop secret storage for OAuth credentials;
  // hide the sidebar entry and page when running in the web UI.
  if (!window.cordisNative) return null;

  const {element, status, notice, syncControls} = host;
  const FLOW_TIMEOUT_MS = 5 * 60 * 1000;
  const PENDING_POLL_MS = 4000;
  const SVG_NS = "http://www.w3.org/2000/svg";
  const ICON_INTEGRATIONS = "M12 12c-2-2.7-4-4-6-4a4 4 0 0 0 0 8c2 0 4-1.3 6-4zm0 0c2 2.7 4 4 6 4a4 4 0 0 0 0-8c-2 0-4 1.3-6 4z";
  const ICON_PLUG = "M9 3v5M15 3v5M6 8h12v3a6 6 0 0 1-12 0zM12 17v4";
  const ICON_CLOSE = "M18 6 6 18M6 6l12 12";

  function svgIcon(pathData, size = 18, strokeWidth = 1.7, className = null) {
    const svg = document.createElementNS(SVG_NS, "svg");
    svg.setAttribute("width", String(size));
    svg.setAttribute("height", String(size));
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("fill", "none");
    svg.setAttribute("stroke", "currentColor");
    svg.setAttribute("stroke-width", String(strokeWidth));
    svg.setAttribute("stroke-linecap", "round");
    svg.setAttribute("stroke-linejoin", "round");
    svg.setAttribute("aria-hidden", "true");
    if (className) svg.setAttribute("class", className);
    const path = document.createElementNS(SVG_NS, "path");
    path.setAttribute("d", pathData);
    svg.append(path);
    return svg;
  }

  function providerIconSvg(provider) {
    const id = String(provider?.id || "").toLowerCase();
    const label = String(provider?.label || "").toLowerCase();
    if (id.includes("google") || label.includes("google")) {
      const svg = document.createElementNS(SVG_NS, "svg");
      svg.setAttribute("width", "18");
      svg.setAttribute("height", "18");
      svg.setAttribute("viewBox", "0 0 24 24");
      svg.setAttribute("fill", "none");
      svg.setAttribute("aria-hidden", "true");
      const segs = [
        ["#4285F4", "M21.8 12.23c0-.72-.06-1.42-.18-2.09H12v3.96h5.5a4.7 4.7 0 0 1-2.04 3.09v2.57h3.3c1.93-1.78 3.04-4.4 3.04-7.53z"],
        ["#34A853", "M12 22c2.76 0 5.07-.91 6.76-2.47l-3.3-2.57c-.92.61-2.09.98-3.46.98-2.66 0-4.92-1.8-5.73-4.21H2.86v2.65A10.2 10.2 0 0 0 12 22z"],
        ["#FBBC05", "M6.27 13.73A6.13 6.13 0 0 1 5.95 12c0-.6.11-1.18.32-1.73V7.62H2.86A10.2 10.2 0 0 0 1.8 12c0 1.64.39 3.2 1.06 4.38l3.41-2.65z"],
        ["#EA4335", "M12 6.06c1.5 0 2.85.52 3.91 1.53l2.93-2.93C17.06 3.01 14.76 2 12 2A10.2 10.2 0 0 0 2.86 7.62l3.41 2.65C7.08 7.86 9.34 6.06 12 6.06z"]
      ];
      for (const [fill, d] of segs) {
        const p = document.createElementNS(SVG_NS, "path");
        p.setAttribute("fill", fill);
        p.setAttribute("d", d);
        svg.append(p);
      }
      return svg;
    }
    if (id.includes("microsoft") || id.includes("m365") || label.includes("microsoft") || label.includes("365")) {
      const svg = document.createElementNS(SVG_NS, "svg");
      svg.setAttribute("width", "17");
      svg.setAttribute("height", "17");
      svg.setAttribute("viewBox", "0 0 24 24");
      svg.setAttribute("fill", "none");
      svg.setAttribute("aria-hidden", "true");
      const rects = [
        ["#F25022", "2", "2", "9.5", "9.5"],
        ["#7FBA00", "12.5", "2", "9.5", "9.5"],
        ["#00A4EF", "2", "12.5", "9.5", "9.5"],
        ["#FFB900", "12.5", "12.5", "9.5", "9.5"]
      ];
      for (const [fill, x, y, w, h] of rects) {
        const r = document.createElementNS(SVG_NS, "rect");
        r.setAttribute("fill", fill);
        r.setAttribute("x", x);
        r.setAttribute("y", y);
        r.setAttribute("width", w);
        r.setAttribute("height", h);
        r.setAttribute("rx", "1");
        svg.append(r);
      }
      return svg;
    }
    return svgIcon(ICON_PLUG, 19, 1.6);
  }

  // The trigger is a quiet sidebar row (themed by the presentation); it only falls back to an
  // outline button when the host has no sidebar navigation slot. It deliberately does not carry
  // the host's `.action` class: opening the dialog is harmless while a reply streams, and it is
  // only disabled when the service is offline.
  const triggerBtn = element("button");
  triggerBtn.id = "open-integrations";
  triggerBtn.type = "button";
  triggerBtn.setAttribute("aria-label", "Integrations");
  triggerBtn.dataset.tip = "Integrations";
  triggerBtn.title = "Connect and manage Google Workspace and Microsoft 365 accounts";
  const triggerLabel = element("span", "lbl", "Integrations");
  const triggerDot = element("i", "on-dot");
  triggerDot.setAttribute("aria-hidden", "true");
  triggerDot.hidden = true;
  triggerBtn.append(svgIcon(ICON_INTEGRATIONS, 18, 1.7, "integrations-icon"), triggerLabel, triggerDot);

  if (host.slots?.sidebarNav) {
    triggerBtn.className = "integrations-trigger sidebar-link";
    host.slots.sidebarNav.append(triggerBtn);
    host.slots.sidebarNav.hidden = false;
  } else if (host.slots?.headerActions) {
    triggerBtn.className = "integrations-trigger outline";
    host.slots.headerActions.append(triggerBtn);
    host.slots.headerActions.hidden = false;
  }

  const page = element("section", "cordis-shell-page integrations-page");
  page.id = "integrations-page";
  page.tabIndex = -1;
  page.hidden = true;
  page.setAttribute("aria-labelledby", "integrations-page-title");
  page.setAttribute("aria-describedby", "integrations-page-intro");
  let pageOpen = false;

  function ensurePageMounted() {
    if (page.parentNode) return;
    const hostMain = document.querySelector?.("main") || document.body;
    hostMain?.append?.(page);
  }
  ensurePageMounted();

  let providers = [];
  let loaded = false;
  let loading = false;
  let initialProbeDone = false;
  let dialogError = "";
  let refreshGen = 0;
  let pollTimer = null;
  let confirmKey = null;                // "providerId/accountId" awaiting disconnect confirmation
  const activeFlows = new Map();        // providerId -> {flow_id, auth_url, startedAt}
  const busy = new Set();               // in-flight keys: "connect:<pid>", "account:<pid>/<aid>"
  const drafts = new Map();             // providerId -> {label, cloud, tenant} typed into connect forms

  // Persistent skeleton: the header, live regions and list container survive every update so
  // focus, scroll position and screen-reader announcements are not reset by refreshes.
  const panel = element("div", "integrations-panel");
  const titleRow = element("header", "integrations-header");
  const headerText = element("div", "integrations-header-text");
  const heading = element("h1", null, "Integrations");
  heading.id = "integrations-page-title";
  const intro = element("p", "integrations-intro",
    "Connect Google Workspace or Microsoft 365 accounts through your system browser. Sign-in tokens are stored locally in encrypted storage.");
  intro.id = "integrations-page-intro";
  headerText.append(heading, intro);
  titleRow.append(headerText);

  const body = element("div", "integrations-body");
  const statusLine = element("p", "integrations-status");
  statusLine.setAttribute("role", "status");
  statusLine.hidden = true;
  const errorLine = element("p", "integrations-error");
  errorLine.setAttribute("role", "alert");
  errorLine.hidden = true;
  const list = element("div", "integrations-list");
  body.append(statusLine, errorLine, list);
  panel.append(titleRow, body);
  page.append(panel);

  const flowPath = (providerId, flowId) =>
    `/v1/integrations/${encodeURIComponent(providerId)}/flows/${encodeURIComponent(flowId)}`;
  const accountPath = (providerId, accountId) =>
    `/v1/integrations/${encodeURIComponent(providerId)}/accounts/${encodeURIComponent(accountId)}`;

  function syncTrigger() {
    const hasPending = activeFlows.size > 0;
    const hasConnected = providers.some(p =>
      Array.isArray(p.accounts) && p.accounts.some(a => a.enabled !== false && !a.needs_reauth));
    triggerBtn.dataset.pending = hasPending ? "true" : "false";
    triggerBtn.dataset.connected = hasConnected ? "true" : "false";
    triggerBtn.classList.toggle("on", pageOpen);
    if (pageOpen) triggerBtn.setAttribute("aria-current", "page");
    else triggerBtn.removeAttribute("aria-current");
    if (hasPending) {
      triggerDot.hidden = false;
      triggerDot.dataset.status = "pending";
    } else if (hasConnected) {
      triggerDot.hidden = false;
      triggerDot.dataset.status = "connected";
    } else {
      triggerDot.hidden = true;
      delete triggerDot.dataset.status;
    }
  }

  function expireFlows() {
    const now = Date.now();
    for (const [providerId, flow] of activeFlows) {
      if (now - flow.startedAt > FLOW_TIMEOUT_MS) {
        activeFlows.delete(providerId);
        dialogError = "Sign-in timed out. Start again when you are ready.";
      }
    }
    syncTrigger();
  }

  function syncPolling() {
    const wanted = pageOpen && activeFlows.size > 0;
    if (wanted && pollTimer === null) {
      pollTimer = setInterval(() => {
        expireFlows();
        if (!pageOpen || !activeFlows.size) { syncPolling(); render(); return; }
        void refresh({quiet: true});
      }, PENDING_POLL_MS);
    } else if (!wanted && pollTimer !== null) {
      clearInterval(pollTimer);
      pollTimer = null;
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

  function hasVisibleShellPage() {
    const pages = document.querySelectorAll?.(".cordis-shell-page") || [];
    for (const node of pages) {
      if (node && !node.hidden) return true;
    }
    return false;
  }

  function dismissOpenOverlays() {
    try { window.cordisProgress?.closeMenu?.(); } catch (_) {}
    try {
      const ev = typeof CustomEvent === "function"
        ? new CustomEvent("cordis:close-overlays", {detail: {source: "integrations"}})
        : {type: "cordis:close-overlays", detail: {source: "integrations"}};
      window.dispatchEvent?.(ev);
    } catch (_) {}
  }

  function closeMobileSidebar() {
    document.body?.classList?.remove?.("with-sidebar");
    const scrim = document.getElementById("scrim");
    if (scrim) scrim.hidden = true;
    const toggle = document.getElementById("toggle-threads");
    toggle?.setAttribute?.("aria-expanded", "false");
  }

  function closePage() {
    if (!pageOpen) return;
    pageOpen = false;
    confirmKey = null;
    page.hidden = true;
    page.classList.remove("is-open");
    const mainEl = document.querySelector?.("main");
    if (mainEl && !hasVisibleShellPage()) {
      mainEl.classList.remove("with-shell-page");
    }
    syncTrigger();
    syncPolling();
    syncControls();
  }

  function openPage() {
    ensurePageMounted();
    dialogError = "";
    confirmKey = null;
    if (!pageOpen) {
      emitViewChange("integrations");
      try { window.caseWorkspace?.showChat?.(); } catch (_) {}
      dismissOpenOverlays();
      closeMobileSidebar();
      pageOpen = true;
      page.hidden = false;
      page.classList.add("is-open");
      if (typeof page.scrollTop === "number") page.scrollTop = 0;
      const mainEl = document.querySelector?.("main");
      mainEl?.classList?.remove?.("with-workspace");
      mainEl?.classList?.add?.("with-shell-page");
      page.focus?.({preventScroll: true});
    }
    syncTrigger();
    render();
    syncControls();
    void refresh();
  }

  window.addEventListener?.("cordis:view-change", event => {
    const view = event?.detail?.view;
    if (pageOpen && view && view !== "integrations") {
      closePage();
    }
  });

  document.addEventListener?.("click", event => {
    if (!pageOpen) return;
    const target = event?.target;
    if (!target || typeof target.closest !== "function") return;
    if (target.closest("#open-integrations")) return;
    if (target.closest("#new-thread, #workspace-nav button, #threads button, #user-pill")) {
      closePage();
    }
  }, true);

  async function refresh({quiet = false} = {}) {
    if (!host.hasHttpApi()) {
      loaded = true;
      syncTrigger();
      if (pageOpen) render();
      return;
    }
    const gen = ++refreshGen;
    if (!quiet) {
      loading = true;
      if (pageOpen) render();
    }
    try {
      const data = await host.apiJson("GET", "/v1/integrations");
      if (gen !== refreshGen) return;
      providers = Array.isArray(data?.providers) ? data.providers : [];
      loaded = true;
      if (!quiet) dialogError = "";
      syncTrigger();
    } catch (err) {
      if (gen !== refreshGen) return;
      if (!quiet || pageOpen) {
        dialogError = err?.message || "Could not load integrations.";
      }
    } finally {
      if (gen === refreshGen) {
        loading = false;
        if (pageOpen) render();
      }
    }
  }

  async function guarded(key, work) {
    if (busy.has(key)) return;
    busy.add(key);
    dialogError = "";
    render();
    try { await work(); }
    finally {
      busy.delete(key);
      render();
    }
  }

  function startConnect(provider, opts = {}) {
    if (!host.hasHttpApi() || activeFlows.has(provider.id)) return Promise.resolve();
    return guarded("connect:" + provider.id, async () => {
      try {
        const res = await host.apiJson(
          "POST",
          `/v1/integrations/${encodeURIComponent(provider.id)}/connect`,
          opts
        );
        activeFlows.set(provider.id, {flow_id: res.flow_id, auth_url: res.auth_url, startedAt: Date.now()});
        drafts.delete(provider.id);
        syncTrigger();
        syncPolling();
        try {
          await host.openExternal(res.auth_url);
        } catch (_) {
          // The pending banner keeps an "Open sign-in page" fallback link.
        }
      } catch (err) {
        dialogError = err?.message || `Could not start ${provider.label || provider.id} sign-in.`;
      }
    });
  }

  async function cancelFlow(providerId) {
    const flow = activeFlows.get(providerId);
    activeFlows.delete(providerId);
    syncTrigger();
    syncPolling();
    render();
    if (flow?.flow_id && host.hasHttpApi()) {
      try { await host.apiJson("DELETE", flowPath(providerId, flow.flow_id)); } catch (_) {}
    }
  }

  function patchAccount(providerId, accountId, updates) {
    if (!host.hasHttpApi()) return Promise.resolve();
    return guarded(`account:${providerId}/${accountId}`, async () => {
      try {
        await host.apiJson("PATCH", accountPath(providerId, accountId), updates);
        await refresh({quiet: true});
      } catch (err) {
        dialogError = err?.message || "Could not update the account.";
      }
    });
  }

  function disconnectAccount(providerId, account) {
    if (!host.hasHttpApi()) return Promise.resolve();
    confirmKey = null;
    return guarded(`account:${providerId}/${account.id}`, async () => {
      try {
        await host.apiJson("DELETE", accountPath(providerId, account.id));
        notice(`Disconnected ${account.email || account.id}`);
        await refresh({quiet: true});
      } catch (err) {
        dialogError = err?.message || "Could not disconnect the account.";
      }
    });
  }

  function smallButton(label, className, focusKey, onClick) {
    const node = element("button", "outline small" + (className ? " " + className : ""), label);
    node.type = "button";
    node.dataset.focusKey = focusKey;
    node.onclick = onClick;
    return node;
  }

  function statusBadge(label, tone) {
    return element("span", `integration-badge status-${tone}`, label);
  }

  function providerStatus(provider, accounts, pending) {
    if (pending) return {label: "Pending", tone: "pending"};
    if (accounts.some(a => a.needs_reauth)) return {label: "Needs attention", tone: "warn"};
    const enabledCount = accounts.filter(a => a.enabled !== false).length;
    if (enabledCount > 0) {
      return {label: enabledCount > 1 ? `Connected (${enabledCount})` : "Connected", tone: "good"};
    }
    if (accounts.length > 0) return {label: "Disabled", tone: "muted"};
    return {label: "Not connected", tone: "muted"};
  }

  function renderAccount(provider, acc, accounts) {
    const key = `${provider.id}/${acc.id}`;
    const accountBusy = busy.has("account:" + key);
    const li = element("li", "integration-account");
    li.dataset.state = acc.needs_reauth ? "warn" : acc.enabled === false ? "disabled" : "ok";
    const meta = element("div", "integration-account-meta");
    const nameLine = element("div", "integration-account-name");
    nameLine.append(element("span", "integration-account-email", acc.email || acc.id));
    if (acc.label) nameLine.append(element("span", "integration-badge tag", acc.label));
    if (acc.default) nameLine.append(element("span", "integration-badge tag default", "Default"));
    if (acc.cloud && acc.cloud !== "commercial") {
      nameLine.append(element("span", "integration-badge tag", String(acc.cloud).toUpperCase()));
    }
    if (acc.enabled === false) nameLine.append(statusBadge("Disabled", "muted"));
    if (acc.needs_reauth) nameLine.append(element("span", "integration-badge warn status-warn", "Needs attention"));
    meta.append(nameLine);
    if (acc.display_name && acc.display_name !== acc.email) {
      meta.append(element("div", "integration-account-sub", acc.display_name));
    }

    const actions = element("div", "integration-account-actions");
    if (confirmKey === key) {
      const prompt = element("span", "integration-confirm-text", "Disconnect and remove the saved sign-in?");
      const keep = smallButton("Keep", null, `keep:${key}`, () => {
        confirmKey = null;
        render(`disconnect:${key}`);
      });
      const confirm = smallButton("Disconnect", "danger confirm", `confirm:${key}`,
        () => void disconnectAccount(provider.id, acc));
      confirm.disabled = accountBusy;
      actions.append(prompt, keep, confirm);
    } else {
      const toggle = smallButton(acc.enabled ? "Disable" : "Enable", null, `toggle:${key}`,
        () => void patchAccount(provider.id, acc.id, {enabled: !acc.enabled}));
      toggle.disabled = accountBusy;
      actions.append(toggle);
      if (!acc.default && accounts.length > 1) {
        const makeDefault = smallButton("Set default", null, `default:${key}`,
          () => void patchAccount(provider.id, acc.id, {default: true}));
        makeDefault.disabled = accountBusy;
        actions.append(makeDefault);
      }
      const remove = smallButton(accountBusy ? "Working…" : "Disconnect", "danger", `disconnect:${key}`, () => {
        confirmKey = key;
        render(`confirm:${key}`);
      });
      remove.disabled = accountBusy;
      actions.append(remove);
    }
    li.append(meta, actions);
    return li;
  }

  function renderNotConfigured(provider) {
    const box = element("div", "integration-unconfigured");
    box.append(element("p", "integration-hint",
      `${provider.label || provider.id} is not set up yet. Ask your administrator to add an OAuth client for this app.`));
    if (provider.missing_config_hint) {
      const details = element("details", "integration-setup");
      const summary = element("summary", null, "Setup details for administrators");
      summary.dataset.focusKey = `setup:${provider.id}`;
      details.append(summary, element("code", null, provider.missing_config_hint));
      box.append(details);
    }
    return box;
  }

  function renderConnectForm(provider, accounts) {
    const draft = drafts.get(provider.id) || {};
    const remember = () => drafts.set(provider.id, {
      label: labelInput.value,
      cloud: cloudSelect?.value,
      tenant: tenantInput?.value
    });
    const connecting = busy.has("connect:" + provider.id);
    const form = element("form", "integration-connect-form");
    const labelInput = element("input", "field");
    labelInput.type = "text";
    labelInput.placeholder = "Optional label (e.g. work)";
    labelInput.maxLength = 40;
    labelInput.value = draft.label || "";
    labelInput.dataset.focusKey = `label:${provider.id}`;
    labelInput.setAttribute("aria-label", `${provider.label || provider.id} account label`);
    labelInput.oninput = remember;
    form.append(labelInput);

    let cloudSelect = null;
    let tenantInput = null;
    if (Array.isArray(provider.clouds) && provider.clouds.length > 0) {
      cloudSelect = element("select", "field");
      cloudSelect.dataset.focusKey = `cloud:${provider.id}`;
      cloudSelect.setAttribute("aria-label", `${provider.label || provider.id} cloud environment`);
      for (const c of provider.clouds) {
        const opt = element("option", null, c);
        opt.value = c;
        cloudSelect.append(opt);
      }
      cloudSelect.value = draft.cloud || provider.cloud || "commercial";
      cloudSelect.onchange = remember;
      tenantInput = element("input", "field");
      tenantInput.type = "text";
      tenantInput.placeholder = `Tenant (${provider.tenant || "common"})`;
      tenantInput.maxLength = 128;
      tenantInput.value = draft.tenant || "";
      tenantInput.dataset.focusKey = `tenant:${provider.id}`;
      tenantInput.setAttribute("aria-label", `${provider.label || provider.id} tenant`);
      tenantInput.oninput = remember;
      form.append(cloudSelect, tenantInput);
    }

    const idleLabel = accounts.length > 0 ? "Add another account" : `Connect ${provider.label || provider.id}`;
    const connectBtn = element("button", "primary", connecting ? "Opening browser…" : idleLabel);
    connectBtn.type = "submit";
    connectBtn.disabled = connecting;
    connectBtn.dataset.focusKey = `connect:${provider.id}`;
    form.append(connectBtn);
    form.onsubmit = event => {
      event.preventDefault();
      const opts = {};
      const label = labelInput.value.trim();
      if (label) opts.label = label;
      if (cloudSelect?.value) opts.cloud = cloudSelect.value;
      const tenant = tenantInput?.value.trim();
      if (tenant) opts.tenant = tenant;
      void startConnect(provider, opts);
    };
    return form;
  }

  function renderPending(provider, pending) {
    const banner = element("div", "integration-pending");
    banner.append(element("span", "integration-pending-text", "Finish signing in in your browser…"));
    const actions = element("div", "integration-pending-actions");
    const openLink = element("a", "integration-pending-link", "Open sign-in page");
    openLink.href = pending.auth_url;
    openLink.target = "_blank";
    openLink.rel = "noopener noreferrer";
    openLink.dataset.focusKey = `reopen:${provider.id}`;
    openLink.onclick = event => {
      event.preventDefault();
      host.openExternal(pending.auth_url).catch(() => {});
    };
    const cancel = smallButton("Cancel sign-in", null, `cancel:${provider.id}`, () => void cancelFlow(provider.id));
    actions.append(openLink, cancel);
    banner.append(actions);
    return banner;
  }

  function renderProviderCard(provider) {
    const accounts = Array.isArray(provider.accounts) ? provider.accounts : [];
    const pending = activeFlows.get(provider.id);
    const cardStatus = providerStatus(provider, accounts, pending);

    const card = element("section", "integration-card");
    card.setAttribute("aria-labelledby", `integration-${provider.id}-title`);
    card.dataset.status = cardStatus.tone;

    const header = element("div", "integration-card-header");
    const iconTile = element("span", "integration-card-icon");
    iconTile.setAttribute("aria-hidden", "true");
    iconTile.append(providerIconSvg(provider));

    const title = element("h3", null, provider.label || provider.id);
    title.id = `integration-${provider.id}-title`;
    const badge = statusBadge(cardStatus.label, cardStatus.tone);
    header.append(iconTile, title, badge);
    card.append(header);

    if (provider.description) {
      card.append(element("p", "integration-desc", provider.description));
    }

    const footer = element("div", "integration-card-footer");
    if (accounts.length > 0) {
      const accountList = element("ul", "integration-accounts");
      for (const acc of accounts) accountList.append(renderAccount(provider, acc, accounts));
      footer.append(accountList);
    }

    if (pending) footer.append(renderPending(provider, pending));
    else if (!provider.configured) footer.append(renderNotConfigured(provider));
    else footer.append(renderConnectForm(provider, accounts));
    card.append(footer);
    return card;
  }

  // Re-render the provider list in place. Focus is restored by `data-focus-key` (or moved to
  // `focusTarget`) so keyboard users never fall back to <body> when data refreshes.
  function render(focusTarget) {
    expireFlows();
    const active = document.activeElement;
    const focusKey = focusTarget || (page.contains(active) ? active?.dataset?.focusKey : null);
    const selection = active && typeof active.selectionStart === "number" && active.dataset?.focusKey === focusKey
      ? [active.selectionStart, active.selectionEnd] : null;
    const openSetup = new Set(Array.from(list.querySelectorAll("details[open] > summary"), s => s.dataset.focusKey));

    if (dialogError) {
      status(errorLine, dialogError);
    } else {
      status(errorLine, "");
    }
    status(statusLine, loading && !loaded ? "Loading integrations…" : "");

    const cards = [];
    if (loaded && providers.length === 0) {
      cards.push(element("p", "integration-hint", host.hasHttpApi()
        ? "No integrations are available in this build."
        : "Integrations are only available when the local service is reachable."));
    } else {
      for (const provider of providers) cards.push(renderProviderCard(provider));
    }
    list.replaceChildren(...cards);
    for (const summary of list.querySelectorAll("details > summary")) {
      if (openSetup.has(summary.dataset.focusKey)) summary.parentElement.open = true;
    }

    if (focusKey) {
      const next = Array.from(page.querySelectorAll("[data-focus-key]")).find(node => node.dataset.focusKey === focusKey);
      if (next && !next.disabled) {
        next.focus({preventScroll: true});
        if (selection && typeof next.setSelectionRange === "function") {
          try { next.setSelectionRange(selection[0], selection[1]); } catch (_) {}
        }
      } else if (page.contains(active) && !active.isConnected) {
        page.focus({preventScroll: true});
      }
    }
    syncPolling();
  }

  triggerBtn.onclick = () => openPage();

  host.onEvent((eventType, payload = {}) => {
    if (eventType === "integration.connected") {
      const activeFlowId = payload.provider ? activeFlows.get(payload.provider)?.flow_id : null;
      if (activeFlowId && payload.flow_id !== activeFlowId) return;
      if (payload.provider) activeFlows.delete(payload.provider);
      syncTrigger();
      const email = payload.account?.email || payload.account?.id || payload.provider || "account";
      notice(`Connected ${email}`);
      if (host.hasHttpApi()) void refresh({quiet: true});
    } else if (eventType === "integration.error") {
      const activeFlowId = payload.provider ? activeFlows.get(payload.provider)?.flow_id : null;
      if (activeFlowId && payload.flow_id !== activeFlowId) return;
      if (payload.provider) activeFlows.delete(payload.provider);
      syncTrigger();
      dialogError = payload.message || "Integration sign-in failed.";
      notice(dialogError, "error");
      if (pageOpen) render();
    } else if (eventType === "integration.updated" || eventType === "integration.disconnected") {
      if (host.hasHttpApi()) void refresh({quiet: true});
    }
  });

  host.onSyncControls(ctrl => {
    const offline = Boolean(ctrl?.offline ?? host.isOffline());
    triggerBtn.disabled = offline;
    if (!offline && !initialProbeDone && !loaded && host.hasHttpApi()) {
      initialProbeDone = true;
      void refresh({quiet: true});
    }
  });
  syncTrigger();

  return {
    open: openPage,
    close: closePage,
    isOpen: () => pageOpen,
    refresh
  };
})();
