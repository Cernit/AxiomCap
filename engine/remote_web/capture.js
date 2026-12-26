"use strict";

// A write outlives a list refresh and possibly its HTTP connection. Keep
// only the ID in this tab and reconcile via operations_get, never replay.
const captureControls = (() => {
  const actions = ["capture_start", "capture_pause", "capture_resume", "capture_mark", "capture_stop"];
  const title = Object.fromEntries(actions.map(name => [name, $(name).textContent]));
  let allowed = [], target, pending = "", timer, epoch = 0, submitting = false;

  function reset(retry) {
    clearTimeout(timer);
    epoch++;
    allowed = [];
    target = null;
    submitting = false;
    if (!retry) pending = "";
    $("capturePanel").hidden = true;
    $("markText").value = "";
    show("");
  }

  function show(value, failed = false) {
    text("operation", value);
    $("operation").hidden = !value;
    $("operation").classList.toggle("bad", failed);
  }

  function render(s) {
    target = s;
    liveList.status(s);
    const state = !s.running ? "未运行" : s.mode === "guard" ? "日常防护" :
      s.capturePaused ? "采集已暂停" : "采集中";
    $("capture").classList.toggle("live", s.running && !s.capturePaused && s.mode === "debug");
    $("capture").classList.toggle("warning", s.restoreFailed || !!s.capturePaused);
    text("capture", state + (s.switching ? " · 正在切换" : "") + (s.restoreFailed ? " · 防护未恢复" : "") +
      (s.standby ? " · 远程待命中" : ""));
    $("capturePanel").hidden = !actions.some(action => allowed.includes(action));
    const live = s.mode === "debug" && s.running && !!s.sessionId;
    const canStart = allowed.includes("capture_start") && s.mode === "off";
    const background = s.standby && s.startRequiresWorkspace === false;
    const blocked = !!pending || s.switching;
    for (const name of actions) {
      const start = name === "capture_start";
      $(name).hidden = !allowed.includes(name) || (start ? !canStart : !live) ||
        (name === "capture_pause" && s.capturePaused) || (name === "capture_resume" && !s.capturePaused);
      $(name).disabled = blocked || (start && !s.workspaceVisible && !background);
    }
    $("markLabel").hidden = $("capture_mark").hidden;
    $("markText").disabled = blocked;
    $("captureRefresh").disabled = submitting;
    text("captureTarget", live ? "当前抓包 " + s.sessionId.slice(0, 8) +
      (s.controlsTraffic ? "" : " · 旁路只读") + (s.resumeGuard ? " · 停止后恢复防护" : "") :
      canStart ? (background ? "手机待命中，将使用已保存的配置。" :
        s.workspaceVisible ? "使用手机当前保存的配置。" : "开始前请打开手机工作区。") :
      "请先在手机切换到抓包模式。");
  }

  function result(r) {
    if (r.state === "pending") {
      show(title[r.action] + "处理中 · " + pending);
      return;
    }
    pending = "";
    if (r.state === "succeeded") {
      show(title[r.action] + "成功" + (r.moment ? " · " + r.moment.Label + " · " + clock(r.moment.At) : "") +
        (r.status.mode === "guard" ? " · 已恢复防护" : ""));
      if (r.moment) $("markText").value = "";
      if (r.action === "capture_start" && r.status.sessionId) loadSessions(r.status.sessionId);
    } else show(messages[r.error] ?? "操作未完成，请在手机核对状态。", true);
  }

  function failed(e) {
    if (authorizationLost(e)) return disconnect(messages[e.message]);
    if (!messages[e.message] || ["timeout", "internal_error"].includes(e.message)) return offline();
    show(e.message === "not_found" ? "无法确认操作结果，请在手机核对。未自动重试。" : messages[e.message], true);
    pending = "";
    if (target) render(target);
  }

  async function refresh(operations = allowed) {
    if (submitting) return;
    allowed = operations;
    clearTimeout(timer);
    const turn = ++epoch;
    try {
      if (pending) {
        const r = await api("operations_get", {operationId: pending});
        if (turn !== epoch) return;
        result(r);
      }
      const status = await api("capture_status");
      if (turn !== epoch) return;
      render(status);
      if (pending || status.switching) timer = setTimeout(() => refresh(), 600);
    } catch (e) {
      if (turn === epoch) {
        failed(e);
        if (turn === epoch && !target) timer = setTimeout(() => refresh(), 600);
      }
    }
  }

  async function submit(name) {
    if (pending || !target || $(name).hidden || $(name).disabled) return;
    if (name === "capture_stop" && !confirm("停采会断开采集中的连接，保留远程连接。是否继续？")) return;
    const turn = ++epoch;
    const body = {operationId: crypto.randomUUID()};
    if (name !== "capture_start") body.sessionId = target.sessionId;
    if (name === "capture_mark") body.label = $("markText").value.trim();
    pending = body.operationId;
    submitting = true;
    render(target);
    show(title[name] + "处理中…");
    try {
      const r = await api(name, body);
      if (turn === epoch) result(r);
    } catch (e) {
      if (turn === epoch) failed(e);
    } finally {
      if (turn === epoch) {
        submitting = false;
        refresh();
      }
    }
  }
  for (const name of actions) $(name).onclick = () => submit(name);
  $("captureRefresh").onclick = () => refresh();
  return {reset, refresh};
})();
