"use strict";

// This tab owns the editable form. The phone owns the preview and only a
// matching, locally confirmed request can update its durable preferences.
const workspaceConfig = (() => {
  const modes = {include: "指定应用", exclude: "排除应用", all: "全部应用"};
  const status = {
    preview: "请核对变更后提交。", pending: "请在手机的远程连接页面核对设置变更。",
    saving: "手机正在保存…", saved: "已保存，下次抓包生效。", rejected: "手机已拒绝申请。",
    failed: "未保存，请在手机检查应用和可用空间。", expired: "申请已过期，请重新预览。",
    conflict: "设置已变化，请重新读取并核对。"
  };
  const groups = $("appGroups");
  let saved, preview, editing, timer, request;
  const packages = field => field.value.split(/\s+/).filter(Boolean);
  const limit = (n, unit) => n + " " + unit;
  for (const n of [32, 128, 256, 512, 1024, 2048, 4096]) $("appBudget").add(new Option(limit(n, "MiB"), n));
  for (const n of [64, 256, 1024, 2048, 4096, 8192]) $("appBody").add(new Option(limit(n, "KiB"), n));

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

  function patch() {
    const mode = $("appMode").value;
    const draft = {
      target: {mode, packages: mode === "all" ? [] : packages($("appPackages")).sort()},
      groups: Array.from(groups.children, row => ({
        name: row.querySelector("input").value.trim(), packages: packages(row.querySelector("textarea"))
      })),
      recording: {budgetMiB: Number($("appBudget").value), bodyKiB: Number($("appBody").value)}
    };
    for (const key of Object.keys(draft)) {
      if (JSON.stringify(draft[key]) === JSON.stringify(saved.config[key])) delete draft[key];
    }
    return draft;
  }

  function describe(change) {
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
      (effectiveRevision ? " · 本次抓包版本 " + effectiveRevision.slice(0, 8) : ""));
    if (action !== "config_preview") {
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
        ? "上次申请已保存，之后设置又有更新。"
        : status[change.state] ?? "请在手机核对保存状态。");
      if (action === "config_preview" || waiting) {
        text("settingsPreview", describe(change));
        $("settingsPreview").hidden = false;
      }
      if (action === "config_preview" && change.state === "preview") {
        preview = {expectedRevision: change.expectedRevision, confirmationId: change.confirmationId};
        $("applyConfig").hidden = false;
      }
    } else if (config.target.mode !== "all" && !config.target.packages.length) {
      text("settingsStatus", "已保存的应用范围无效，请重新选择目标。");
    }
    $("settingsFields").disabled = $("previewConfig").disabled = !editing || waiting;
    if (waiting) timer = setTimeout(() => send("config_get"), 1500);
  }

  async function send(action, body = {}) {
    clearTimeout(timer);
    request?.abort();
    const current = request = new AbortController();
    $("settingsFields").disabled = $("reloadConfig").disabled = $("previewConfig").disabled = $("applyConfig").disabled = true;
    try {
      const view = await api(action, body, current.signal);
      if (current === request) render(view, action);
    } catch (e) {
      if (current !== request) return;
      if (e.message === "unauthorized") return disconnect(messages.unauthorized);
      if (!messages[e.message] && e.message !== "confirmation_expired") return offline();
      invalidate();
      text("settingsStatus", e.message === "revision_conflict" ? status.conflict :
        e.message === "confirmation_expired" ? status.expired :
        e.message === "invalid_argument" ? "请检查包名、重复分组和配额，变更最多 4096 字节。" : messages[e.message]);
      $("settingsFields").disabled = $("previewConfig").disabled = !editing || !saved || e.message === "revision_conflict";
    } finally {
      if (current === request) $("reloadConfig").disabled = $("applyConfig").disabled = false;
    }
  }

  function reset() {
    clearTimeout(timer);
    request?.abort();
    request = saved = null;
    editing = false;
    $("settingsPanel").hidden = true;
    $("settings").open = false;
    $("settingsFields").disabled = true;
    groups.replaceChildren();
    $("appPackages").value = $("appMode").value = $("appBudget").value = $("appBody").value = "";
    text("settingsVersion", "");
    invalidate();
  }

  function configure(operations) {
    reset();
    if (!operations.includes("config_get")) return;
    editing = operations.includes("config_preview") && operations.includes("config_apply");
    text("settingsMode", editing ? "可申请修改" : "只读");
    $("previewConfig").hidden = !editing;
    $("settingsPanel").hidden = false;
  }

  $("settings").ontoggle = () => { if ($("settings").open && !saved) send("config_get"); };
  $("settingsFields").oninput = invalidate;
  $("addGroup").onclick = () => { add({name: "", packages: []}); invalidate(); };
  $("reloadConfig").onclick = () => send("config_get");
  $("previewConfig").onclick = () => {
    const changes = patch();
    if (!Object.keys(changes).length) return text("settingsStatus", "设置没有变化。");
    send("config_preview", {expectedRevision: saved.savedRevision, patch: changes});
  };
  $("applyConfig").onclick = () => { if (preview) send("config_apply", preview); };
  return {reset, configure};
})();
