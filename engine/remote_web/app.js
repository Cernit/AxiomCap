"use strict";

// Only this tab has the short-lived credential. Never put a token in a
// URL, cookie, storage, clipboard or error message.
const $ = id => document.getElementById(id);
const text = (id, value) => { $(id).textContent = value; };
const messages = {
  unauthorized: "授权已失效或请求被拒绝，请重新配对。",
  forbidden: "未获得此操作的授权。",
  busy: "手机正在处理其他请求，请稍后重试。",
  not_found: "会话或记录不可用，请刷新会话。",
  history_active: "存档仍在写入，请切换到实时工作集。",
  history_closing: "存档正在收尾，请稍后重试。",
  history_damaged: "存档无法读取。",
  cursor_expired: "分页已失效，请重新查询首页。",
  revision_conflict: "列表版本已变更，请重新查询后核对详情。",
  invalid_argument: "请检查查询条件。",
  timeout: "读取超时，请稍后重试。"
};
let token = "", heartbeat, page, reference, generation = 0, request;
const clock = ms => new Date(ms).toLocaleTimeString("zh-CN", {hour12: false});
const duration = ms => ms == null ? "未知" : ms + " ms";
const outcome = row => row.isFailure == null ? "未知" : row.isFailure ? "异常" : "正常";

function error(message = "") {
  $("error").hidden = !message;
  text("error", message);
}

async function api(operation, body = {}, signal) {
  const headers = {"Content-Type": "application/json"};
  if (token) headers.Authorization = "Bearer " + token;
  const response = await fetch("/v1/" + operation, {
    method: "POST", headers, body: JSON.stringify(body), signal,
    credentials: "omit", mode: "same-origin", redirect: "error"
  });
  const result = await response.json();
  signal?.throwIfAborted();
  if (!response.ok) throw new Error(result.error);
  return result;
}

function clearDetail() {
  reference = null;
  $("copy").hidden = true;
  $("fields").replaceChildren();
  $("pick").hidden = false;
  text("pick", "选择一条记录，按列表版本核对详情。");
  document.querySelector(".selected")?.classList.remove("selected");
}

function clearPage() {
  clearDetail();
  page = null;
  $("rows").replaceChildren();
  $("next").disabled = $("first").disabled = true;
  $("empty").hidden = false;
  text("empty", "请查询记录");
  text("coverage", "");
  text("count", "");
}

function disconnect(message, retry = false) {
  clearTimeout(heartbeat);
  request?.abort();
  generation++;
  if (!retry) token = "";
  clearPage();
  $("session").replaceChildren();
  $("connection").className = "";
  text("connection", retry ? "已断开" : "未配对");
  if (!retry) text("code", "");
  text("capture", "");
  $("welcome").hidden = $("pair").disabled = false;
  $("workspace").hidden = true;
  $("code").hidden = !$("code").textContent;
  text("pair", retry ? "重新连接" : "申请配对");
  error(message);
}

function offline() {
  disconnect("连接中断，已清除当前页。请确认原手机和端口转发后再连接。", true);
}

// Cancel superseded reads. A late detail or cursor must never be attached
// to a different session, source, filter, page or authorization.
async function run(action) {
  request?.abort();
  const current = request = new AbortController();
  error();
  $("next").disabled = !page?.nextCursor;
  try {
    await action(current.signal);
  } catch (e) {
    if (current.signal.aborted) return;
    if (e.message === "unauthorized") return disconnect(messages.unauthorized);
    if (["cursor_expired", "revision_conflict"].includes(e.message)) clearPage();
    if (!messages[e.message]) return offline();
    error(messages[e.message]);
  }
}

async function checkConnection(id) {
  if (id !== generation) return;
  try {
    const caps = await api("capabilities");
    if (id !== generation) return;
    if ($("workspace").hidden) {
      $("welcome").hidden = true;
      $("workspace").hidden = false;
      text("code", "");
      loadSessions();
    }
    text("connection", "已授权 · " + clock(caps.expiresMs) + " 结束");
    $("connection").className = "online";
    if (caps.operations.includes("capture_status")) {
      const status = await api("capture_status");
      if (id !== generation) return;
      text("capture", !status.running ? "未运行" : status.mode === "guard" ? "日常防护" :
        status.capturePaused ? "已暂停采集" : "采集中");
    }
  } catch (e) {
    if (id !== generation) return;
    if (e.message === "unauthorized") return disconnect(messages.unauthorized);
    if (e.message !== "needs_device_action") return offline();
    text("connection", "等待手机确认");
    if ($("pair").textContent === "重新连接") text("pair", "等待手机确认");
  }
  heartbeat = setTimeout(() => checkConnection(id), $("workspace").hidden ? 1500 : 10000);
}

$("pair").onclick = async () => {
  error();
  $("pair").disabled = true;
  if (token) return checkConnection(++generation);
  try {
    const result = await api("pair", {client: "web"});
    token = result.token;
    text("code", result.code);
    $("code").hidden = false;
    text("pair", clock(result.expiresMs) + " 前在手机确认");
    checkConnection(++generation);
  } catch (e) {
    disconnect(e.message === "busy" ? "已有网页申请或授权，请先在手机拒绝或撤销。" : "连接失败，请检查手机端口和 ADB 转发。");
  }
};

function loadSessions() {
  run(async signal => {
    clearPage();
    const previous = $("session").value;
    const sessions = (await api("sessions_list", {}, signal)).items;
    $("session").replaceChildren();
    for (const s of sessions) {
      const date = s.startedMs ? new Date(s.startedMs).toLocaleString("zh-CN", {month:"2-digit", day:"2-digit", hour:"2-digit", minute:"2-digit", hour12:false}) : "当前";
      $("session").add(new Option(date + " · " + s.sessionId.slice(0, 8) + " · 工作集 " + s.workingSetCount, s.sessionId));
    }
    if (!sessions.length) return text("empty", "暂无可用会话");
    if (sessions.some(s => s.sessionId === previous)) $("session").value = previous;
    else $("source").value = sessions[0].workingSetCount || sessions[0].historyStatus === "active" ? "workingSet" : "closedHistory";
    await query(signal);
  });
}

async function query(signal, cursor) {
  const sessionId = $("session").value;
  if (!sessionId) return;
  const filter = {};
  for (const key of ["upstream", "client"]) {
    if (!$(key).reportValidity()) return;
    if ($(key).value) filter[key + "Code"] = Number($(key).value);
  }
  if ($("failure").value) filter.isFailure = $("failure").value === "true";
  const source = $("source").value;
  if (!cursor) clearPage();
  $("next").disabled = true;
  try {
    const result = await api("records_list", {sessionId, source, filter, cursor, limit: 40}, signal);
    if (cursor && result.version !== page?.version) throw new Error("cursor_expired");
    clearPage();
    page = result;
    const info = ["已匹配 " + page.matched, "扫描 " + page.scanned + " / " + page.total];
    if (!page.scanComplete) info.push("扫描未完成");
    if (page.incomplete) info.push("覆盖不完整");
    for (const [key, label] of Object.entries({evicted:"淘汰", recordingMissed:"漏记更新", bodyMisses:"正文缺失", unreadable:"不可读", unknownFailures:"异常未知"})) {
      if (page[key]) info.push(label + " " + page[key]);
    }
    text("coverage", info.join("  ·  "));
    text("count", "本页 " + page.items.length + " 条");
    $("first").disabled = !cursor;
    $("empty").hidden = !!page.items.length;
    text("empty", page.nextCursor ? "本页没有匹配，请继续翻页。" : "当前范围没有匹配记录。");
    for (const row of page.items) {
      const tr = $("rows").insertRow();
      for (const value of [clock(row.atMs), row.method, row.upstreamCode, row.clientCode, outcome(row), duration(row.durationMs)]) {
        tr.insertCell().textContent = value ?? "—";
      }
      if (row.upstreamCode >= 400) tr.cells[2].className = "bad";
      if (row.isFailure) tr.cells[4].className = "bad";
      const button = document.createElement("button");
      button.textContent = row.ref.recordId.slice(0, 10);
      button.title = row.ref.recordId;
      tr.insertCell().append(button);
      tr.onclick = () => run(sig => detail(sig, row.ref, tr));
    }
    document.querySelector(".scroll").scrollTop = 0;
  } finally {
    if (!signal.aborted) $("next").disabled = !page?.nextCursor;
  }
}

async function detail(signal, ref, tr) {
  clearDetail();
  tr.classList.add("selected");
  const d = await api("records_get", {ref, source: page.source, version: page.version}, signal);
  const parts = ["Request", "Sent", "Response", "Delivered"].flatMap((key, i) =>
    d["has" + key] ? [["请求", "发出", "响应", "交付"][i]] : []);
  const fields = {
    方法: d.method, 上游: d.upstreamCode, 交付: d.clientCode, gRPC: d.grpcStatus,
    判定: outcome(d), 耗时: duration(d.durationMs), 等待: duration(d.waitMs),
    模拟: d.simulated ? "是" : "否", 部分记录: d.partial ? "是" : "否",
    报文: parts.join(" · ") || "无", "记录 ID": ref.recordId, 会话: ref.sessionId, 实例: ref.instanceId
  };
  for (const [label, value] of Object.entries(fields)) {
    const dt = document.createElement("dt"), dd = document.createElement("dd");
    dt.textContent = label;
    dd.textContent = value ?? "—";
    $("fields").append(dt, dd);
  }
  reference = ref;
  $("pick").hidden = true;
  $("copy").hidden = false;
  text("copy", "复制完整引用");
}

$("copy").onclick = async () => {
  try {
    await navigator.clipboard.writeText(JSON.stringify(reference));
    text("copy", "已复制引用");
  } catch { error("无法访问剪贴板，请手动复制引用。"); }
};
$("refresh").onclick = loadSessions;
$("first").onclick = $("query").onclick = () => run(signal => query(signal));
$("next").onclick = () => run(signal => query(signal, page.nextCursor));
for (const key of ["session", "source", "failure", "upstream", "client"]) {
  $(key).oninput = () => {
    request?.abort();
    clearPage();
    if ($(key).tagName === "SELECT") $("query").click();
  };
  $(key).onkeydown = event => { if (event.key === "Enter") $("query").click(); };
}
