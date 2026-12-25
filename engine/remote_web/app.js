"use strict";

// Only this tab has the short-lived credential. Never put a token in a
// URL, cookie, storage, clipboard or error message.
const $ = id => document.getElementById(id);
const text = (id, value) => { $(id).textContent = value; };
const messages = {
  pairing_closed: "新配对已关闭，请在手机上点「再次允许配对 2 分钟」。",
  device_identity_mismatch: "手机身份校验失败，请在手机核对本次地址、完整指纹和两端时间。",
  unauthorized: "授权已失效或请求被拒绝，请重新配对。",
  forbidden: "未获得此操作的授权。",
  needs_device_action: "请打开手机工作区，核对待命状态、权限、配置和等待中的断点。",
  stale_session: "该次抓包已结束，请刷新状态。",
  switch_failed: "手机切换失败，请检查实际采集与防护状态。",
  service_stopped: "手机采集服务已结束。",
  mark_limit: "本次抓包已达 128 个时间标记上限。",
  busy: "手机正在处理其他请求，请稍后重试。",
  not_found: "会话或记录不可用，请刷新会话。",
  history_active: "存档仍在写入，请切换到实时工作集。",
  history_closing: "存档正在收尾，请稍后重试。",
  history_damaged: "存档无法读取。",
  cursor_expired: "分页已失效，请重新查询首页。",
  revision_conflict: "列表版本已变更，请重新查询后核对详情。",
  invalid_argument: "请检查参数或文件格式。查询请求最多 4096 字节。",
  unsupported_scope: "此数据源不支持该查询。",
  output_limit: "输出超过上限，请缩小输入后再试。",
  confirmation_expired: "确认已过期，或该等待项已结束。请重新核对。",
  storage_failed: "手机存储操作失败，请在手机检查文件与可用空间。",
  outcome_unknown: "结果未知，请先在手机核实，切勿重复提交。",
  rejected: "手机已拒绝本次操作。",
  internal_error: "手机读取失败，请稍后重试。",
  timeout: "读取超时，请稍后重试。"
};
let token = "", heartbeat, page, reference, generation = 0, request, targetsAllowed = false;
const clock = ms => new Date(ms).toLocaleTimeString("zh-CN", {hour12: false});
const duration = ms => ms == null ? "未知" : ms + " ms";
const outcome = row => row.isFailure == null ? "未知" : row.isFailure ? "异常" : "正常";

function error(message = "") {
  $("error").hidden = !message;
  text("error", message);
  if (message) {
    ($("workspace").hidden ? $("welcome") : $("filters")).after($("error"));
    $("error").scrollIntoView({block: "nearest"});
  }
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
  analysisTools.selection();
  messageViews.clearDetail();
  recordMutations.clearDetail();
  $("copy").hidden = $("related").hidden = true;
  $("fields").replaceChildren();
  $("pick").hidden = false;
  text("pick", "选择一条记录，按列表版本核对详情。");
  document.querySelector(".selected")?.classList.remove("selected");
}

function clearPage(keepPin = false) {
  clearDetail();
  recordMutations.clearPage(keepPin);
  if (!keepPin) messageViews.unpin();
  extensions.close();
  page = null;
  analysisTools.selection();
  $("analysis").hidden = $("analyze").disabled = true;
  $("report").replaceChildren();
  text("progress", "");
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
  if (!retry) resetFilters();
  $("session").replaceChildren();
  $("connection").className = "";
  text("connection", retry ? "已断开" : "未配对");
  if (!retry) text("code", "");
  text("capture", "");
  captureControls.reset(retry);
  recordMutations.reset(retry);
  analysisTools.reset();
  workspaceConfig.reset();
  $("welcome").hidden = $("pair").disabled = false;
  $("workspace").hidden = true;
  $("code").hidden = !$("code").textContent;
  text("pair", retry ? "重新连接" : "申请配对");
  error(message);
}

// Check only after the caller has discarded stale responses. An old
// request must not clear a newer pairing or keep polling a changed phone.
function authorizationLost(e) {
  return e.message === "unauthorized" || e.message === "device_identity_mismatch";
}

function offline() {
  disconnect("连接中断，已清除当前页。请在手机检查远程窗口、待命通知和网络。窗口仍有效时可重新连接核对结果，请勿重复提交变更。", true);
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
    if (authorizationLost(e)) return disconnect(messages[e.message]);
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
      workspaceConfig.configure(caps.operations, caps.configDomains);
      showPermissions(caps.queryFields ?? []);
      messageViews.configure(caps);
      extensions.configure(caps);
      recordMutations.configure(caps);
      loadSessions();
    }
    analysisTools.configure(caps);
    extensions.checkTags(caps.tagRevision);
    text("connection", "已授权 · " + clock(caps.expiresMs) + " 结束");
    $("connection").className = "online";
    if (caps.operations.includes("capture_status")) {
      await captureControls.refresh(caps.operations);
    }
  } catch (e) {
    if (id !== generation) return;
    if (authorizationLost(e)) return disconnect(messages[e.message]);
    if (e.message !== "needs_device_action") return offline();
    text("connection", "等待手机确认");
    if ($("pair").textContent === "重新连接") text("pair", "等待手机确认");
  }
  if (id === generation) heartbeat = setTimeout(() => checkConnection(id), $("workspace").hidden ? 1500 : 10000);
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
    disconnect(e.message === "busy" ? "已有网页申请或授权，请先在手机拒绝或撤销。" : messages[e.message] || "连接失败，请检查手机、局域网连接程序或 ADB 转发。");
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
    $("query").disabled = !sessions.length;
    if (!sessions.length) return text("empty", "暂无可读会话。读取新会话需在手机另行授权。");
    if (sessions.some(s => s.sessionId === previous)) $("session").value = previous;
    else $("source").value = sessions[0].workingSetCount || sessions[0].historyStatus === "active" ? "workingSet" : "closedHistory";
    await query(signal);
  });
}

const fieldLabels = {targets: "应用、地址和响应类型", annotations: "标记和备注", headers: "头和尾部字段", bodies: "正文预览", messages: "消息"};
const scopes = [
  ["all", "全部预览", Object.keys(fieldLabels)],
  ["request", "请求", ["targets", "headers", "bodies"]],
  ["response", "响应", ["targets", "headers", "bodies"]],
  ["headers", "头与尾部", ["headers"]],
  ["requestBody", "请求正文", ["bodies"]],
  ["responseBody", "响应正文", ["bodies"]],
  ["messages", "消息", ["messages"]],
  ["comment", "备注", ["annotations"]]
];

function showPermissions(fields) {
  targetsAllowed = fields.includes("targets");
  const allowed = names => names.every(name => fields.includes(name));
  for (const el of document.querySelectorAll("[data-fields]")) {
    el.hidden = !allowed(el.dataset.fields.split(" "));
  }
  $("textScope").replaceChildren();
  for (const [value, label, required] of scopes) {
    if (allowed(required)) $("textScope").add(new Option(label, value));
  }
  $("textSearch").hidden = !$("textScope").options.length;
  text("grants", fields.length ? "额外允许匹配 " + fields.map(key => fieldLabels[key]).filter(Boolean).join("、") :
    "仅可筛选基础摘要。如需匹配敏感字段，请重新配对并在手机选择额外查询权限。");
}

function resetFilters() {
  for (const el of $("filters").querySelectorAll("input, select")) {
    if (el.id === "session" || el.id === "source") continue;
    if (el.type === "checkbox") el.checked = false;
    else if (el.tagName === "SELECT") el.selectedIndex = 0;
    else el.value = "";
  }
  $("scopeRules").replaceChildren();
  text("applied", "");
}

function readFilter() {
  for (const el of $("filters").querySelectorAll("input")) {
    if (!el.checkValidity()) {
      if (el.closest("details")) $("advanced").open = true;
      el.reportValidity();
      return;
    }
  }
  const value = id => $(id).value.trim();
  const filter = {order: value("order")};
  for (const key of ["upstream", "client"]) {
    if (value(key)) filter[key + "Code"] = Number(value(key));
  }
  if (value("failure")) filter.isFailure = value("failure") === "true";
  const top = Object.keys(filter).length;
  for (const key of ["category", "content", "annotation", "host", "target", "mime"]) {
    if (value(key)) filter[key] = value(key);
  }
  for (const key of ["grpcStatus", "status", "minMillis", "minBytes", "minutes"]) {
    if (value(key)) filter[key] = Number(value(key));
  }
  for (const key of ["methods", "protocols"]) {
    const choices = value(key).split(/[,，]/).map(s => s.trim()).filter(Boolean);
    if (choices.length) filter[key] = [...new Set(choices)];
  }
  for (const key of ["withResponse", "breakpoint", "exactHost", "hideStatic", "withParameters", "inline"]) {
    if ($(key).checked) filter[key] = true;
  }
  for (const key of ["sinceMs", "untilMs"]) {
    if (!value(key)) continue;
    const ms = new Date(value(key)).getTime();
    if (!Number.isSafeInteger(ms) || ms <= 0) return error("请输入 1970 年 1 月 1 日之后的有效时间。");
    filter[key] = ms;
  }
  if (filter.untilMs <= filter.sinceMs) return error("结束时间须晚于开始时间。");
  if (filter.minBytes > Number.MAX_SAFE_INTEGER || filter.minMillis > Number.MAX_SAFE_INTEGER)
    return error("耗时或内容大小超出了浏览器支持的整数范围。");
  if (filter.minutes) filter.nowMs = Date.now();
  if (value("origin") || value("siteMethod") || value("sitePath")) {
    filter.site = {origin: value("origin"), method: value("siteMethod"), path: value("sitePath")};
  }
  const rules = [...$("scopeRules").children].map(row => {
    const rule = {address: row.querySelector("input").value.trim()};
    for (const el of row.querySelectorAll(":checked")) rule[el.name] = true;
    return rule;
  });
  if (rules.length) filter.scope = rules;
  if (value("keyword")) {
    filter.query = value("keyword");
    filter.timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  }
  if ($("term").value) {
    filter.text = {term: $("term").value, scope: value("textScope")};
    for (const key of ["caseSensitive", "regex", "negative"]) {
      if ($(key).checked) filter.text[key] = true;
    }
  }
  if (filter.inline && !filter.query || filter.exactHost && !filter.host ||
      !filter.text && ["regex", "caseSensitive", "negative"].some(key => $(key).checked)) {
    error("请填写所选条件对应的关键词、全文搜索词或域名。");
    return;
  }
  if (filter.site && !filter.site.origin || filter.site?.method && !filter.site.path) {
    error("请填写站点 Origin。指定路由方法时还需填写完整的编码路径。");
    return;
  }
  text("applied", Object.keys(filter).length > top ? "已启用" : "");
  return filter;
}

async function query(signal, cursor) {
  const sessionId = $("session").value;
  if (!sessionId) return;
  // Reuse the exact conditions, especially the relative clock, until a
  // new first page is requested. Never read a moving clock mid-scan.
  const filter = cursor ? page.filter : readFilter();
  if (!filter) return;
  const source = $("source").value;
  if (!cursor) clearPage();
  $("next").disabled = true;
  try {
    const result = await api("records_list", {sessionId, source, filter, cursor, limit: 40}, signal);
    if (cursor && result.version !== page?.version) throw new Error("cursor_expired");
    clearPage(!!cursor);
    page = {...result, filter, sessionId};
    recordMutations.pageReady();
    analysisTools.selection();
    $("openExtensions").disabled = $("analyze").disabled = false;
    const scanning = !page.items.length && page.nextCursor;
    text("next", scanning ? "继续扫描" : "下一页");
    const info = ["已匹配 " + page.matched, "扫描 " + page.scanned + " / " + page.total];
    if (!page.scanComplete) info.push("扫描未完成");
    if (page.incomplete) info.push("覆盖不完整");
    for (const [key, label] of Object.entries({evicted:"淘汰", recordingMissed:"漏记更新", bodyMisses:"正文缺失", unreadable:"不可读", unknownFailures:"异常未知", partialRecords:"记录不完整"})) {
      if (page[key]) info.push(label + " " + page[key]);
    }
    text("coverage", info.join("  ·  "));
    text("count", "本页 " + page.items.length + " 条");
    $("first").disabled = !cursor;
    $("empty").hidden = !!page.items.length;
    text("empty", scanning ? "正在分批检查存档。继续扫描后，按全局顺序显示记录。" : "当前可读范围没有匹配记录。");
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
      const cell = tr.insertCell();
      recordMutations.addSelector(row, cell);
      cell.append(button);
      tr.onclick = () => run(sig => detail(sig, row.ref, tr));
    }
    document.querySelector(".scroll").scrollTop = 0;
    if ($("advanced").open && $("coverage").getBoundingClientRect().top > window.innerHeight - 160)
      $("coverage").scrollIntoView({block: "start"});
  } finally {
    if (!signal.aborted) $("next").disabled = !page?.nextCursor;
  }
}

async function detail(signal, ref, tr) {
  clearDetail();
  tr?.classList.add("selected");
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
  analysisTools.selection();
  messageViews.select(d);
  recordMutations.select(d);
  $("pick").hidden = true;
  $("copy").hidden = false;
  $("related").hidden = !targetsAllowed;
  if (!tr) $("fields").scrollIntoView({block: "nearest"});
  text("copy", "复制完整引用");
}

$("copy").onclick = async () => {
  try {
    await navigator.clipboard.writeText(JSON.stringify(reference));
    text("copy", "已复制引用");
  } catch { error("无法访问剪贴板，请手动复制引用。"); }
};
$("refresh").onclick = loadSessions;
$("first").onclick = $("apply").onclick = $("query").onclick = () => run(signal => query(signal));
$("next").onclick = () => run(signal => query(signal, page.nextCursor));
function changed() {
  request?.abort();
  clearPage();
  error();
  text("applied", "");
}

$("filters").oninput = event => {
  changed();
  if (event.target.matches(".controls select")) $("query").click();
};
$("filters").onkeydown = event => {
  if (event.key === "Enter" && !event.isComposing && event.target.matches("input")) $("query").click();
};
$("reset").onclick = () => {
  resetFilters();
  $("query").click();
};
$("addScope").onclick = () => {
  if ($("scopeRules").children.length >= 64) return error("最多可添加 64 条范围规则。");
  changed();
  const rule = $("scopeTemplate").content.firstElementChild.cloneNode(true);
  rule.querySelector("button").onclick = () => { rule.remove(); changed(); };
  $("scopeRules").append(rule);
  rule.querySelector("input").focus();
};

const diagnoses = {
  captured: "采集记录", parsed: "HTTP 请求", https: "已解析 HTTPS", http: "已解析明文 HTTP",
  failure: "连接或上游异常", unknownApp: "未确认应用归属", partial: "截断或不完整", skipped: "断点或扩展跳过",
  tls: "握手与透传", handshake: "调试握手失败", ca: "证书未就绪", owner: "归属未知", sni: "缺少服务器名",
  alpn: "未匹配协议", scope: "范围外", excluded: "已排除", bypass: "全部透传", target: "目标不符",
  readonly: "只读", otherTLS: "其他 TLS 原因"
};

function element(tag, value) {
  const node = document.createElement(tag);
  if (value !== undefined) node.textContent = value;
  return node;
}

function showReport(result, anchor) {
  const report = $("report");
  const {http, failures, latency, ranked, sites, relations, diagnosis, messages, findings, spanMs} = result.report;
  const metrics = element("div");
  metrics.className = "metrics";
  const values = [
    ["HTTP 请求", http], ["异常", failures], ["P50", duration(latency.p50Ms)], ["P95", duration(latency.p95Ms)],
    ["最长耗时", duration(latency.longestMs)], ["时间跨度", duration(spanMs)]
  ];
  if (sites) values.push(["站点", sites.origins], ["路由", sites.routes]);
  for (const [name, value] of values) {
    const metric = element("div");
    metric.append(element("span", name), element("strong", value));
    metrics.append(metric);
  }
  report.append(metrics);
  const note = element("p", latency.count + " 条计入分位数和排行，排除断点等待、模拟和缺失计时。时间跨度包含等待。");
  note.className = "note";
  report.append(note);

  function link(id, label = "") {
    const button = element("button", label + id.slice(0, 10));
    button.title = id;
    const ref = {instanceId: result.instanceId, sessionId: result.sessionId, recordId: id};
    button.onclick = () => run(signal => detail(signal, ref));
    return button;
  }
  function section(title, open = false) {
    const part = element("details");
    part.open = open;
    part.append(element("summary", title));
    report.append(part);
    return part;
  }
  function line(part, label, ...links) {
    const row = element("div");
    row.className = "examples";
    row.append(element("span", label), ...links);
    part.append(row);
  }
  if (relations) {
    const part = section("会话内关联 · " + anchor.recordId.slice(0, 10), true);
    for (const [key, label] of [["sameRoute", "同路由候选"], ["laterSameTarget", "后续同目标请求"], ["replays", "同源重放"]]) {
      const group = relations[key];
      const links = group.ids.map(id => {
        const ref = {...anchor, recordId: id};
        return messageViews.relation(link(id), anchor, ref, label);
      });
      line(part, label + " · " + group.count, ...links);
    }
    part.append(element("p", "关联查找覆盖所选来源的整个会话。相同目标和时间顺序不足以确认业务重试。"));
  }
  if (ranked.length) {
    const part = section("耗时排行 · 前 " + ranked.length + " 条", !relations);
    line(part, "核对详情", ...ranked.map(item => link(item.id, duration(item.durationMs) + " · ")));
  }
  if (sites?.origins) {
    const part = section("站点和路由 · 按请求数排序");
    part.append(element("p", "分组用代表记录标识。统计中不显示原始地址。"));
    for (const site of sites.topSites) {
      line(part, "站点 · " + site.routes + " 条路由 · " + site.count + " 次 · 异常 " + site.failures, link(site.id));
    }
    for (const route of sites.topRoutes) {
      line(part, "路由 · " + route.count + " 次 · 异常 " + route.failures + " · P95 " + duration(route.latency.p95Ms),
        link(route.id), link(route.originId, "所属站点 "));
    }
  }
  const part = section("抓包诊断 · 不含独立重放");
  for (const [key, label] of Object.entries(diagnoses)) {
    const group = diagnosis[key];
    if (group) line(part, label + " · " + group.count, ...group.ids.map(id => link(id)));
  }
  part.append(element("p", "全部命中共 " + findings + " 项检查提示" + (messages == null ? "" : "、" + messages + " 条消息") +
    "。各组最多展示 10 条示例，点击记录 ID 核对详情。"));
}

// Follow the phone's bounded scan, without folding page statistics or
// reading a new clock. A superseded request cannot repopulate the panel.
async function analyze(signal, ref) {
  const {sessionId, source, filter, version} = page;
  $("analysis").hidden = false;
  $("report").replaceChildren();
  text("closeAnalysis", "取消");
  text("progress", "正在分析全部命中…");
  const cancel = () => { $("analysis").hidden = true; };
  signal.addEventListener("abort", cancel, {once: true});
  try {
    let cursor;
    do {
      const result = await api("records_analyze", {sessionId, source, filter, version, ref, cursor}, signal);
      if (result.version !== version || result.sessionId !== sessionId || result.source !== source)
        throw new Error("revision_conflict");
      cursor = result.nextCursor;
      const info = ["命中 " + result.matched, "已扫描 " + result.scanned + " / " + result.total];
      if (result.incomplete) info.push("覆盖不完整");
      if (result.unknownFailures) info.push("异常未知 " + result.unknownFailures);
      if (result.unreadable) info.push("不可读 " + result.unreadable);
      if (cursor) info.push("继续扫描中…");
      else if (!result.scanComplete) info.push("仅统计可读记录");
      text("progress", info.join(" · "));
      if (!cursor) showReport(result, ref);
    } while (cursor);
    text("closeAnalysis", "收起");
  } catch (e) {
    cancel();
    throw e;
  } finally {
    signal.removeEventListener("abort", cancel);
  }
}

$("analyze").onclick = () => run(signal => analyze(signal));
$("related").onclick = () => {
  run(signal => analyze(signal, reference));
  $("analysis").scrollIntoView({block: "start"});
};
$("closeAnalysis").onclick = () => {
  if ($("closeAnalysis").textContent === "取消") request?.abort();
  $("analysis").hidden = true;
};
