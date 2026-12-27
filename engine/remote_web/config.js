"use strict";

// The tab holds drafts. Apply the exact phone preview against its saved revision.
const workspaceConfig = (() => {
  const modes = {include: "指定应用", exclude: "排除应用", all: "全部应用"};
  const status = {
    preview: "请核对变更后提交。", pending: "已提交，等待保存。",
    saving: "手机正在保存…", saved: "手机已保存设置。",
    failed: "未保存，请在手机查看失败原因。", expired: "预览已过期，请重新预览。",
    conflict: "设置已变化，请重新读取并核对。"
  };
  const groups = $("appGroups");
  let saved, preview, editing, timer, request;
  const packages = field => field.value.split(/\s+/).filter(Boolean);
  const limit = (n, unit) => n + " " + unit;
  for (const n of [32, 128, 256, 512, 1024, 2048, 4096]) $("appBudget").add(new Option(limit(n, "MiB"), n));
  for (const n of [64, 256, 1024, 2048, 4096, 8192]) $("appBody").add(new Option(limit(n, "KiB"), n));

  const domain = $("configDomain");
  const fields = $("domainFields");
  const domains = {
    "": ["下次抓包设置", "使用已保存的设置开始下次抓包。"],
    backend: ["采集后端", "下次启动生效。不会申请权限或重新连接。"],
    https: ["HTTPS 解析范围", "仅影响 VPN 或 Root 代理的后续连接。每行一个域名，可使用 *.example.test，排除优先。"],
    rules: ["断点与日常防护规则", "按列表顺序替换持久规则。保存可能立即影响防护或断点，临时拦截不变。"],
    analysis: ["分析范围与预设", "只保存条件。应用预设时使用当前会话重新搜索。"],
    extensions: ["脚本与改写顺序", "新建或修改脚本请先停用并保存，再单独启用。顺序按阶段排列，首个匹配项生效。"],
    display: ["显示与通知", "外观和列表设置立即保存。开启悬浮控件或断点提醒前，请在手机授予对应权限。"],
    observer: ["旁路订阅", "下次旁路采集使用。手动订阅仅连接手机本机端口，范围为 1 至 65535。"],
    guard: ["日常防护目标", "只影响日常防护。清空包名表示全部应用，正在防护或等待恢复时不可更改。"],
    standby: ["远程待命", "开启时需要手机允许通知。只在手机已打开远程连接时维持前台服务。"],
    sources: ["插件订阅源", "新增、换公钥或勾选刷新后，手机将联网校验签名。安装和授权需在手机另行确认。"]
  };
  let readDomain, currentDomain = "";

  // Controls retain drafts locally. Build typed values only at preview time.
  function element(parent, tag, content, cls) {
    const el = document.createElement(tag);
    if (cls) el.className = cls;
    if (content) el.textContent = content;
    parent.append(el);
    return el;
  }
  function button(parent, label, run) {
    element(parent, "button", label).onclick = () => { run(); invalidate(); };
  }
  function input(parent, title, value, options) {
    const label = element(parent, "label", title);
    const field = element(label, options ? "select" : "input");
    if (options) for (const [key, text] of Object.entries(options)) field.add(new Option(text, key));
    else if (typeof value === "boolean") {
      label.className = "check";
      field.type = "checkbox";
      field.checked = value;
      return () => field.checked;
    } else if (typeof value === "number") field.type = "number";
    field.value = value;
    field.autocomplete = "off";
    return () => typeof value === "number" ? Number(field.value) : field.value;
  }
  function area(parent, title, value, rows = 4) {
    const field = element(element(parent, "label", title), "textarea");
    field.value = value;
    field.autocomplete = "off";
    field.spellcheck = false;
    field.rows = rows;
    return () => field.value;
  }
  function list(title, items, create, editor) {
    const header = element(fields, "div", "", "heading");
    element(header, "h2", title);
    const container = element(fields, "div");
    const readers = new WeakMap();
    function append(item, open) {
      const row = element(container, "details");
      row.open = open;
      const summary = item.Name || item.Address || item.url || "新增";
      element(row, "summary", summary + (item.Enabled == null ? "" : item.Enabled ? " · 已启用" : " · 已停用"));
      readers.set(row, editor(row, item));
      const controls = element(row, "div", "", "actions");
      button(controls, "上移", () => { if (row.previousElementSibling) container.insertBefore(row, row.previousElementSibling); });
      button(controls, "移除", () => row.remove());
    }
    button(header, "添加", () => append(create(), true));
    items.forEach(item => append(item, false));
    return () => Array.from(container.children, row => readers.get(row)());
  }
  function order(title, keys, names) {
    element(fields, "h2", title);
    const rows = element(fields, "div");
    for (const key of keys) {
      const row = element(rows, "div", "", "order");
      row.dataset.key = key;
      button(row, "上移", () => { if (row.previousElementSibling) rows.insertBefore(row, row.previousElementSibling); });
      element(row, "span", names.get(key) || key);
    }
    return () => Array.from(rows.children, row => row.dataset.key);
  }
  function editor(kind, config) {
    const id = () => crypto.randomUUID();
    switch (kind) {
      case "display": {
        const appearance = input(fields, "外观", config.appearance, {SYSTEM: "跟随系统", LIGHT: "浅色", DARK: "深色"});
        const toggles = {compactRows: "紧凑列表", showRate: "显示速率", floatingControls: "悬浮控件", pendingAlerts: "断点通知"};
        const readers = Object.entries(toggles).map(([key, title]) => [key, input(fields, title, config[key])]);
        return () => ({appearance: appearance(), ...Object.fromEntries(readers.map(([key, read]) => [key, read()]))});
      }
      case "observer": {
        const auto = input(fields, "自动托管", config.autoObserver);
        const port = input(fields, "订阅端口", config.observerPort);
        return () => ({autoObserver: auto(), observerPort: port()});
      }
      case "guard": {
        const target = input(fields, "防护应用包名", config.guardTarget);
        return () => ({guardTarget: target().trim()});
      }
      case "standby": {
        const value = input(fields, "启用远程待命", config.standby);
        return () => ({standby: value()});
      }
      case "backend": {
        const value = input(fields, "下次采集", config.backend, {vpn: "本地 VPN", tproxy: "Root 透明代理", ecapture: "eBPF 旁路（只读）"});
        return () => ({backend: value()});
      }
      case "https": {
        const p = config.httpsPolicy;
        const bypass = input(fields, "全部透传", p.Bypass);
        const only = area(fields, "仅解析这些域名，留空表示不限", p.Only.join("\n"));
        const exclude = area(fields, "始终透传", p.Exclude.join("\n"));
        const lines = read => [...new Set(read().split(/\s+/).filter(Boolean))];
        return () => ({httpsPolicy: {Bypass: bypass(), Only: lines(only), Exclude: lines(exclude)}});
      }
      case "sources": {
        const sources = list("已信任的目录", config.sources, () => ({url: "", key: ""}), (row, s) => {
          const url = input(row, "HTTPS 目录文件地址", s.url);
          const key = input(row, "Ed25519 公钥（Base64）", s.key);
          const refresh = input(row, "刷新目录", false);
          return () => ({url: url().trim(), key: key().trim(), ...(refresh() && {refresh: true})});
        });
        return () => ({sources: sources()});
      }
      case "analysis": {
        const scope = list("目标范围", config.scope, () => ({Address: "", Enabled: true}), (row, s) => {
          const address = input(row, "主机或网址", s.Address);
          const controls = element(row, "div", "", "conditions");
          const flags = Object.entries({Exclude: "排除", Children: "包含子域名", Exact: "精确路径", Enabled: "启用"})
            .map(([key, label]) => [key, input(controls, label, !!s[key])]);
          return () => ({Address: address().trim(), ...Object.fromEntries(flags.map(([key, read]) => [key, read()]))});
        });
        const presets = list("筛选预设", config.presets, () => ({Name: "", Category: 0, Order: "NEWEST", Query: ""}), (row, item) => {
          const {Name, Category, Order, Query, ...extra} = item;
          const controls = element(row, "div", "", "conditions");
          const name = input(controls, "名称", Name);
          const category = input(controls, "分类", Category, {0: "全部", 1: "HTTP", 2: "连接", 3: "异常"});
          const sort = input(controls, "排序", Order, {NEWEST: "最新", OLDEST: "最早", DURATION: "耗时", SIZE: "大小"});
          const query = input(controls, "关键词", Query);
          const more = area(row, "其他条件（JSON 对象）", JSON.stringify(extra, null, 2));
          return () => ({Name: name(), Category: category(), Order: sort(), Query: query(), ...JSON.parse(more())});
        });
        return () => ({scope: scope(), presets: presets()});
      }
      case "rules":
      case "extensions": {
        const scripts = kind === "extensions";
        const items = scripts ? config.scripts : config.rules;
        const actions = scripts ? {request: "请求", response: "响应"} :
          {request: "请求断点", response: "响应断点", allow: "防护放行", block: "防护阻断"};
        const read = list(scripts ? "改写脚本" : "持久规则", items, () => ({ID: id(), Action: "request", Enabled: false}), (row, item) => {
          const controls = element(row, "div", "", "conditions");
          const attrs = {Name: "名称", App: "应用包名", Host: "主机", Method: "方法", Path: "路径"};
          if (!scripts) Object.assign(attrs, {IP: "IP 地址", Header: "请求头", Code: "响应状态（0 为不限）"});
          const props = Object.entries(attrs).map(([key, label]) => [key, input(controls, label, item[key] ?? (key === "Code" ? 0 : ""))]);
          const action = input(controls, "动作", item.Action, actions);
          const enabled = input(controls, "启用", item.Enabled);
          const form = item.PacketPlugin ? "PacketPlugin" : item.Changes ? "Changes" : "";
          const source = scripts && (form ? area(row, "改写表单（JSON，代码由手机重新生成）", JSON.stringify(item[form], null, 2), 9)
            : area(row, "JavaScript", item.Source || "", 8));
          return () => {
            const entry = {...item, Action: action(), Enabled: enabled()};
            for (const [key, value] of props) entry[key] = value();
            if (form) entry[form] = JSON.parse(source());
            else if (scripts) entry.Source = source();
            return entry;
          };
        });
        if (!scripts) return () => ({rules: read()});
        const names = new Map(items.map(s => ["script:" + s.ID, s.Name]));
        const req = order("请求优先级", config.rewriteOrder.request, names);
        const res = order("响应优先级", config.rewriteOrder.response, names);
        return () => ({scripts: read(), rewriteOrder: {request: req(), response: res()}});
      }
    }
  }

  function invalidate() {
    preview = null;
    $("applyConfig").hidden = $("settingsPreview").hidden = true;
    text("settingsPreview", "");
    text("settingsStatus", "");
    $("packageLabel").hidden = $("appMode").value === "all";
  }

  function add(group) {
    const row = $("appGroupTemplate").content.firstElementChild.cloneNode(true);
    const members = row.querySelector("textarea");
    row.querySelector("input").value = group.name;
    members.value = group.packages.join("\n");
    const [use, up, remove] = row.querySelectorAll("button");
    use.onclick = () => {
      if ($("appMode").value === "all") $("appMode").value = "include";
      $("appPackages").value = members.value;
      invalidate();
    };
    up.onclick = () => {
      if (row.previousElementSibling) groups.insertBefore(row, row.previousElementSibling);
      invalidate();
    };
    remove.onclick = () => { row.remove(); invalidate(); };
    groups.append(row);
  }

  function equivalent(a, b) {
    if (a === b) return true;
    if (!a || !b || typeof a !== "object" || typeof b !== "object" || Array.isArray(a) !== Array.isArray(b)) return false;
    const keys = Object.keys(a);
    return keys.length === Object.keys(b).length && keys.every(k => Object.hasOwn(b, k) && equivalent(a[k], b[k]));
  }

  function patch() {
    const mode = $("appMode").value;
    const draft = readDomain ? readDomain() : {
      target: {mode, packages: mode === "all" ? [] : packages($("appPackages")).sort()},
      groups: Array.from(groups.children, row => ({
        name: row.querySelector("input").value.trim(), packages: packages(row.querySelector("textarea"))
      })),
      recording: {budgetMiB: Number($("appBudget").value), bodyKiB: Number($("appBody").value)}
    };
    for (const key of Object.keys(draft)) {
      if (equivalent(draft[key], saved.config[key])) delete draft[key];
    }
    return draft;
  }

  function describe(change) {
    if (change.domain) return domains[change.domain][1] + "\n" + JSON.stringify(change.patch, null, 2);
    const lines = [];
    const {target, groups, recording} = change.patch;
    if (target) lines.push([modes[target.mode], ...target.packages].join("  "));
    if (groups) lines.push("替换全部分组（" + groups.length + "）", ...groups.map(g => "「" + g.name + "」 " + g.packages.join("  ")));
    if (recording) lines.push("存储上限 " + recording.budgetMiB + " MiB · 单侧正文 " + recording.bodyKiB + " KiB");
    return lines.join("\n");
  }

  function render(view, action) {
    saved = view;
    const {config, change, savedRevision, effectiveRevision} = view;
    const waiting = ["pending", "saving"].includes(change?.state);
    text("settingsVersion", "已保存版本 " + savedRevision.slice(0, 8) +
      (effectiveRevision ? " · 生效版本 " + effectiveRevision.slice(0, 8) : ""));
    if (action !== "config_preview" && domain.value) {
      fields.replaceChildren();
      readDomain = editor(domain.value, config);
    } else if (action !== "config_preview") {
      $("appMode").value = config.target.mode;
      $("appPackages").value = config.target.packages.join("\n");
      $("appBudget").value = config.recording.budgetMiB;
      $("appBody").value = config.recording.bodyKiB;
      groups.replaceChildren();
      config.groups.forEach(add);
    }
    invalidate();
    if (change && (action === "config_preview" || change.state !== "preview")) {
      text("settingsStatus", change.state === "saved" && change.savedRevision !== savedRevision
        ? "上次变更已保存，之后设置又有更新。"
        : change.blocker === "needs_device_action" ? "请先在手机检查所需权限或应用状态，再重新预览。"
        : status[change.state] ?? "请在手机核对保存状态。");
      if (action === "config_preview" || waiting) {
        text("settingsPreview", describe(change));
        $("settingsPreview").hidden = false;
      }
      if (action === "config_preview" && change.state === "preview") {
        preview = {expectedRevision: change.expectedRevision, confirmationId: change.confirmationId};
        $("applyConfig").hidden = false;
      }
    } else if (!domain.value && config.target.mode !== "all" && !config.target.packages.length) {
      text("settingsStatus", "已保存的应用范围无效，请重新选择目标。");
    }
    $("settingsFields").disabled = $("previewConfig").disabled = !editing || waiting;
    domain.disabled = waiting;
    if (waiting) timer = setTimeout(() => send("config_get"), 1500);
  }

  async function send(action, body = {}) {
    if (domain.value && action !== "config_apply") body.domain = domain.value;
    clearTimeout(timer);
    request?.abort();
    const current = request = new AbortController();
    domain.disabled = $("settingsFields").disabled = $("reloadConfig").disabled = $("previewConfig").disabled = $("applyConfig").disabled = true;
    try {
      const view = await api(action, body, current.signal);
      if (current === request) render(view, action);
    } catch (e) {
      if (current !== request) return;
      if (authorizationLost(e)) return disconnect(messages[e.message]);
      if (!messages[e.message] && e.message !== "confirmation_expired") return offline();
      domain.disabled = false;
      invalidate();
      text("settingsStatus", e.message === "revision_conflict" ? status.conflict :
        e.message === "confirmation_expired" ? status.expired :
        e.message === "unsupported_scope" ? "配置过大，请在手机编辑。" :
        e.message === "invalid_argument" ? (domain.value ? "请检查条件、重复项和代码。新建或改动脚本须先停用，整个请求最多 1 MiB。" :
          "请检查包名、重复分组和配额，整个请求最多 1 MiB。") : messages[e.message]);
      $("settingsFields").disabled = $("previewConfig").disabled = !editing || !saved || e.message === "revision_conflict";
    } finally {
      if (current === request) $("reloadConfig").disabled = $("applyConfig").disabled = false;
    }
  }

  function reset() {
    clearTimeout(timer);
    request?.abort();
    request = saved = readDomain = null;
    fields.replaceChildren();
    domain.replaceChildren();
    domain.disabled = false;
    editing = false;
    $("settingsPanel").hidden = true;
    if ($("settingsPanel").open) $("settingsPanel").close();
    $("settingsFields").disabled = true;
    groups.replaceChildren();
    $("appPackages").value = $("appMode").value = $("appBudget").value = $("appBody").value = "";
    text("settingsVersion", "");
    invalidate();
  }

  function selectDomain() {
    currentDomain = domain.value;
    saved = readDomain = null;
    fields.replaceChildren();
    $("captureFields").hidden = !!domain.value;
    text("configHint", domains[domain.value][1]);
    text("settingsVersion", "");
    invalidate();
  }
  function discardDraft() {
    if (!saved || !editing || $("settingsFields").disabled) return true;
    try { if (!Object.keys(patch()).length) return true; } catch {}
    return confirm("此类别有未保存的修改。放弃修改并继续？");
  }
  domain.onchange = () => {
    if (!discardDraft()) {
      domain.value = currentDomain;
      return;
    }
    selectDomain();
    send("config_get");
  };

  function open(kind = currentDomain) {
    if ($("settingsPanel").hidden) return;
    const change = kind !== currentDomain && !domain.disabled;
    if (change && !discardDraft()) return;
    if (change) {
      domain.value = kind;
      selectDomain();
    }
    $("settingsPanel").showModal();
    if (!saved && !domain.disabled) send("config_get");
  }

  function configure(operations, allowed = []) {
    reset();
    if (!operations.includes("config_get")) return;
    for (const key of ["", ...allowed]) if (domains[key]) domain.add(new Option(domains[key][0], key));
    $("domainLabel").hidden = !allowed.length;
    selectDomain();
    editing = operations.includes("config_preview") && operations.includes("config_apply");
    text("settingsMode", editing ? "可编辑" : "只读");
    $("previewConfig").hidden = !editing;
    $("settingsPanel").hidden = false;
  }

  $("settingsFields").oninput = invalidate;
  $("addGroup").onclick = () => { add({name: "", packages: []}); invalidate(); };
  $("reloadConfig").onclick = () => { if (discardDraft()) return send("config_get"); };
  $("previewConfig").onclick = () => {
    let changes;
    try { changes = patch(); } catch {
      return text("settingsStatus", "请检查表单里的 JSON 格式。");
    }
    if (!Object.keys(changes).length) return text("settingsStatus", "设置没有变化。");
    send("config_preview", {expectedRevision: saved.savedRevision, patch: changes});
  };
  $("applyConfig").onclick = () => { if (preview) send("config_apply", preview); };
  return {reset, configure, open};
})();
