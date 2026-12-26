"use strict";

// A selection belongs to one version of one source. A write belongs to the
// paired computer, independent of navigation. Only its ID is needed to resume polling.
const recordMutations = (() => {
  const colors = {"": "无色标", orange: "橙色", red: "红色", green: "绿色", blue: "蓝色", purple: "紫色"};
  const names = {records_annotate: "更新标注", session_export: "导出会话", session_import: "导入会话",
    session_delete: "删除会话", schema_import: "导入类型库", schema_select: "切换类型库", schema_remove: "移除类型库",
    pending_resolve: "处置断点", records_replay: "独立重放"};
  const unavailable = {
    closed_history: "请在工作集中选择记录。", not_waiting: "当前记录没有等待中的断点。",
    imported_session: "导入的 HAR 和 JSON 会话仅供查看。", in_progress: "请等待当前交换结束。",
    no_request: "没有可用的请求。", incomplete_request: "请求正文不完整或超过 64 KiB。",
    protocol_upgrade: "不支持协议升级请求。"
  };
  const selected = new Map();
  let caps, timer, pending = "", busy = false, loadingSchemas = false, epoch = 0, file;
  const allowed = name => !!caps?.operations.includes(name);
  const field = name => !!caps?.detailFields.includes(name);
  const editable = () => allowed("records_annotate") && page?.source === "workingSet";
  const canExport = () => allowed("session_export") && field("url") && field("headers");
  const scope = () => ({instanceId: caps.instanceId, sessionId: page.sessionId, source: page.source});

  function show(value = "", failed = false) {
    text("mutationStatus", value);
    $("mutationStatus").hidden = !value;
    $("mutationStatus").classList.toggle("bad", failed);
  }

  function update() {
    const blocked = busy || !!pending;
    for (const button of document.querySelectorAll("[data-write]")) button.disabled = blocked;
    $("schemaLoad").disabled = blocked || loadingSchemas;
    $("downloadFile").hidden = !file;
    if (file) text("downloadFile", "下载 " + file.sessionId.slice(0, 8) + " · " + file.preview.format.toUpperCase() +
      " · " + clock(file.fileExpiresMs) + " 前");
    $("downloadFile").disabled = blocked;
    $("selectPage").disabled = !page?.items.length;
    $("unselect").disabled = !selected.size;
    $("batchSave").disabled = blocked || !selected.size;
    $("batchCompare").hidden = !allowed("records_compare") || selected.size !== 2;
    $("requestExport").disabled = blocked || ($("exportScope").value === "selected" && !selected.size);
    $("requestImport").disabled = blocked || !$("sessionFile").files.length;
    $("schemaImport").disabled = blocked || !$("schemaFiles").files.length;
    text("selectionCount", "已选 " + selected.size + " 条");
    desk.selection(selected.size);
    const json = $("exportFormat").value === "json";
    $("exportVersionLabel").hidden = json;
    $("exportBodies").disabled = !field("bodies") || (json && !field("messages"));
    if ($("exportBodies").disabled) $("exportBodies").checked = false;
    $("exportComments").disabled = !field("notes");
  }

  function reset(retry) {
    epoch++;
    clearTimeout(timer);
    caps = null;
    busy = loadingSchemas = false;
    if (!retry) {
      pending = "";
      file = null;
    }
    for (const node of $("recordTools").querySelectorAll("details")) node.open = false;
    for (const node of $("recordTools").querySelectorAll("input")) {
      if (node.type === "checkbox") node.checked = false;
      else node.value = "";
    }
    $("exportFormat").selectedIndex = $("exportVersion").selectedIndex = 0;
    $("schemaGroups").replaceChildren();
    text("schemaStatus", "");
    $("recordTools").hidden = $("schemaUpload").hidden = true;
    show();
  }

  function configure(capabilities) {
    caps = capabilities;
    $("recordTools").hidden = !Object.keys(names).some(allowed) && !allowed("schema_list");
    $("importPanel").hidden = !allowed("session_import");
    $("schemaPanel").hidden = !allowed("schema_list");
    $("exportFormat").options[1].disabled = !field("notes") || !field("checks");
    update();
    if (pending) poll(epoch);
  }

  function clearDetail() {
    $("recordActions").replaceChildren();
    $("recordActions").hidden = true;
  }

  function clearPage(keepSelection) {
    if (!keepSelection) {
      selected.clear();
      $("exportScope").selectedIndex = $("batchColor").selectedIndex = 0;
      $("exportPanel").open = $("deletePanel").open = false;
    }
    $("batchBar").hidden = $("exportPanel").hidden = $("deletePanel").hidden = true;
    if ($("recordTools").open) $("recordTools").close();
    text("deleteHint", "");
  }

  function pageReady() {
    $("batchBar").hidden = !editable() && !canExport() && !allowed("records_compare");
    $("batchSave").hidden = $("colorLabel").hidden = !editable();
    $("exportPanel").hidden = !canExport();
    $("deletePanel").hidden = !allowed("session_delete");
    text("deleteHint", "会话 " + page.sessionId + " 的工作集、存档、正文与标注将全部删除，忽略筛选和勾选。无法撤销。");
    update();
  }

  function addSelector(row, cell) {
    if ($("batchBar").hidden) return;
    const input = element("input"), id = row.ref.recordId;
    input.type = "checkbox";
    input.setAttribute("aria-label", "选择记录 " + id);
    input.checked = selected.has(id);
    input.onclick = event => event.stopPropagation();
    input.onchange = () => {
      if (input.checked && selected.size >= 500) {
        input.checked = false;
        return error("单次最多选择 500 条记录。");
      }
      if (input.checked) selected.set(id, {recordId: id, revision: row.revision});
      else selected.delete(id);
      update();
    };
    cell.append(input);
  }

  function writeButton(label, click, danger = false) {
    const button = element("button", label);
    if (danger) button.className = "bad";
    button.dataset.write = "";
    button.onclick = click;
    return button;
  }

  function fillColors(select) {
    for (const [value, name] of Object.entries(colors)) select.add(new Option(name, value));
  }

  function select(d) {
    const box = $("recordActions");
    if (d.annotation && editable() && d.revision) {
      const color = element("select"), note = element("textarea");
      fillColors(color);
      color.value = d.annotation.highlight;
      color.setAttribute("aria-label", "色标");
      note.value = d.annotation.comment;
      note.placeholder = "备注（最多 500 字）";
      note.setAttribute("aria-label", "记录备注");
      note.rows = 3;
      box.append(color, note, writeButton("保存这条标注", () => {
        if (Array.from(note.value).length > 500) return error("备注最多 500 字。");
        submit("records_annotate", {...scope(), targets: [{recordId: d.ref.recordId, revision: d.revision}],
          highlight: color.value, comment: note.value});
      }));
    } else if (d.annotation) {
      box.append(element("p", colors[d.annotation.highlight] + " · " + (d.annotation.comment || "无备注")));
    }
    const target = {ref: d.ref, revision: d.revision, source: d.source};
    if (d.pending && allowed("pending_resolve")) {
      const {stage, deadlineMs} = d.pending;
      box.append(element("p", (stage === "request" ? "请求" : "响应") + "断点 · " + clock(deadlineMs) + " 截止"));
      for (const [decision, label] of [["pass", "原样放行"], ["abort", "中止"]]) {
        box.append(writeButton(label, () => submit("pending_resolve", {...target, stage, decision}), decision === "abort"));
      }
    }
    if (d.replayVariants?.length && allowed("records_replay")) {
      box.append(element("p", "重放会向记录中的目标再次发送请求。请先核对地址和报文。"));
      for (const variant of d.replayVariants) {
        box.append(writeButton(variant === "request" ? "重放原始请求" : "重放已发请求",
          () => submit("records_replay", {...target, variant})));
      }
    }
    for (const [action, reason] of [["pending_resolve", d.pendingUnavailable], ["records_replay", d.replayUnavailable]]) {
      if (reason && allowed(action)) {
        box.append(element("p", names[action] + "不可用 · " + (unavailable[reason] || messages[reason] || "请重新核对记录。")));
      }
    }
    box.hidden = !box.childElementCount;
    update();
  }

  function result(r) {
    const parts = [names[r.action]];
    if (r.action === "records_annotate" && r.changed != null) parts.push("改动 " + r.changed + " 条");
    if (r.preview) {
      if (r.count != null) parts.push("数量 " + r.count);
      for (const [key, label] of Object.entries({bytes: "字节", partial: "不完整", skipped: "跳过", evictions: "淘汰",
        workingSetCount: "工作集", historyCount: "存档"})) {
        if (r.preview[key]) parts.push(label + " " + r.preview[key]);
      }
    }
    if (r.action === "records_replay" && r.sourceRecordId && r.recordId) parts.push("新记录 " + r.recordId);
    if (["preparing", "pending", "executing"].includes(r.state)) {
      parts.push("正在处理");
      const id = epoch;
      timer = setTimeout(() => poll(id), 1200);
    } else {
      pending = "";
      if (r.state === "succeeded") {
        parts.push("已完成");
        if (r.fileId) file = r;
        if (r.action.startsWith("schema_")) loadSchemas();
        if (r.action === "session_delete" || r.action === "session_import") loadSessions(r.sessionId);
        else if (r.sessionId === page?.sessionId && r.action !== "session_export" && page) {
          run(signal => query(signal));
        }
      } else parts.push(messages[r.error] || messages.outcome_unknown);
    }
    show([...parts, r.operationId].join(" · "), !pending && r.state !== "succeeded");
    update();
  }

  function failed(e, querying = false) {
    if (authorizationLost(e)) return disconnect(messages[e.message]);
    if (!messages[e.message] || ["timeout", "internal_error"].includes(e.message)) return offline();
    if (querying && e.message === "busy") {
      const id = epoch;
      timer = setTimeout(() => poll(id), 2000);
      return;
    }
    const reason = querying ? messages.outcome_unknown + " · " + pending : messages[e.message];
    pending = "";
    show(reason, true);
    update();
  }

  async function poll(id) {
    if (id !== epoch || !pending) return;
    try {
      const r = await api("operations_get", {operationId: pending});
      if (id === epoch) result(r);
    } catch (e) { if (id === epoch) failed(e, true); }
  }

  async function submit(action, body, files) {
    if (!allowed(action) || busy || pending) return;
    if (action === "session_delete" && !confirm("删除整个会话 " + body.sessionId + "？记录、正文和标记将永久删除。")) return;
    if (action === "records_replay" && !confirm("再次发送这条请求？这可能会重复提交数据。")) return;
    if (action === "schema_remove" && !confirm("移除这个 Protobuf 类型分组？")) return;
    const id = epoch;
    busy = true;
    error();
    update();
    show(names[action] + " · 正在准备");
    $("mutationStatus").scrollIntoView({block: "nearest"});
    try {
      if (files) {
        const ids = await stage(files, id);
        if (id !== epoch) return;
        if (action === "schema_import") body.fileIds = ids;
        else body.fileId = ids[0];
      }
      pending = crypto.randomUUID();
      const r = await api(action, {...body, operationId: pending});
      if (id === epoch) result(r);
    } catch (e) { if (id === epoch) failed(e); }
    finally {
      if (id === epoch) {
        busy = false;
        update();
      }
    }
  }

  async function stage(files, id) {
    if (!files.length || files.length > 32 || files.some(f => !f.size) ||
        files.reduce((total, f) => total + f.size, 0) > 32 * 1024 * 1024) throw new Error("invalid_argument");
    const ids = [];
    for (const f of files) {
      const uploadId = crypto.randomUUID();
      let offset = 0, fileId;
      while (offset < f.size) {
        const bytes = new Uint8Array(await f.slice(offset, offset + 192 * 1024).arrayBuffer());
        if (id !== epoch) return;
        let chunk = "";
        for (let i = 0; i < bytes.length; i += 8192) chunk += String.fromCharCode(...bytes.subarray(i, i + 8192));
        const r = await api("files_stage", {uploadId, name: f.name, size: f.size, offset, data: btoa(chunk)});
        if (id !== epoch) return;
        if (r.size !== f.size || r.next !== offset + bytes.length || !r.fileId || fileId && fileId !== r.fileId)
          throw new Error("revision_conflict");
        fileId = r.fileId;
        offset = r.next;
        show("上传 " + (ids.length + 1) + " / " + files.length + " · " + Math.floor(offset / f.size * 100) + "%");
      }
      ids.push(fileId);
    }
    return ids;
  }

  $("downloadFile").onclick = async () => {
    if (!file || busy || pending) return;
    const id = epoch, {fileId, preview, sessionId} = file, chunks = [];
    busy = true;
    update();
    try {
      let offset = 0;
      while (offset < preview.bytes) {
        const r = await api("files_read", {fileId, offset});
        if (id !== epoch) return;
        const bytes = Uint8Array.from(atob(r.data), c => c.charCodeAt(0));
        if (!bytes.length || fileId !== r.fileId || preview.bytes !== r.size ||
            r.next > r.size || r.next !== offset + bytes.length) throw new Error("revision_conflict");
        chunks.push(bytes);
        offset = r.next;
        show("正在读取文件 · " + Math.floor(offset / r.size * 100) + "%");
      }
      const link = element("a");
      link.href = URL.createObjectURL(new Blob(chunks, {type: "application/octet-stream"}));
      link.download = "AxiomCap-" + sessionId + "." + preview.format;
      link.click();
      setTimeout(() => URL.revokeObjectURL(link.href), 30000);
      show("已交给浏览器下载 · 文件可能包含敏感数据，请妥善保存。");
    } catch (e) {
      if (id === epoch) {
        if (e.message === "not_found") file = null;
        failed(e);
      }
    } finally {
      if (id === epoch) {
        busy = false;
        update();
      }
    }
  };

  async function loadSchemas() {
    if (loadingSchemas) return;
    loadingSchemas = true;
    const id = epoch;
    $("schemaGroups").replaceChildren();
    $("schemaUpload").hidden = true;
    $("schemaLoad").disabled = true;
    text("schemaStatus", "正在读取…");
    try {
      const {revision, active, groups} = await api("schema_list");
      if (id !== epoch) return;
      text("schemaStatus", groups.length + " 组 · " + (active ? "已启用用户类型" : "未启用用户类型"));
      for (const g of groups) {
        const row = element("div");
        row.className = "checks";
        const tag = element("span", (active === g.groupId ? "当前 · " : "") + g.name +
          " · 消息 " + g.messages + " · 方法 " + g.methods + " · " + g.groupId.slice(0, 10));
        tag.title = g.groupId;
        row.append(tag);
        const request = {expectedRevision: revision, groupId: g.groupId};
        if (allowed("schema_select")) {
          const on = active === g.groupId;
          row.append(writeButton(on ? "停用" : "启用",
            () => submit("schema_select", {...request, groupId: on ? "" : g.groupId})));
        }
        if (allowed("schema_remove")) row.append(writeButton("移除", () => submit("schema_remove", request), true));
        $("schemaGroups").append(row);
      }
      $("schemaUpload").hidden = !allowed("schema_import");
      $("schemaImport").onclick = () => submit("schema_import", {expectedRevision: revision}, [...$("schemaFiles").files]);
    } catch (e) {
      if (id !== epoch) return;
      if (authorizationLost(e)) return disconnect(messages[e.message]);
      text("schemaStatus", messages[e.message] ?? "读取失败，请检查连接。");
    } finally {
      if (id === epoch) {
        loadingSchemas = false;
        update();
      }
    }
  }

  fillColors($("batchColor"));
  $("schemaLoad").onclick = loadSchemas;
  $("selectPage").onclick = () => {
    for (const box of $("rows").querySelectorAll("input:not(:checked)")) {
      if (selected.size === 500) break;
      box.click();
    }
  };
  $("unselect").onclick = () => {
    selected.clear();
    for (const box of $("rows").querySelectorAll("input:checked")) box.checked = false;
    update();
  };
  $("batchCompare").onclick = () => {
    if (selected.size !== 2 || !allowed("records_compare")) return;
    const refs = [...selected.keys()].map(recordId => ({instanceId: caps.instanceId, sessionId: page.sessionId, recordId}));
    messageViews.compare(...refs);
  };
  $("batchSave").onclick = () => submit("records_annotate",
    {...scope(), targets: [...selected.values()], highlight: $("batchColor").value});
  for (const id of ["exportScope", "exportFormat", "sessionFile", "schemaFiles"]) $(id).onchange = update;
  $("requestExport").onclick = () => {
    const format = $("exportFormat").value;
    const selection = $("exportScope").value === "whole" ? {wholeSource: true} : {recordIds: [...selected.keys()]};
    submit("session_export", {...scope(), ...selection, version: page.version, format,
      includeQuery: $("exportQuery").checked, includeBodies: $("exportBodies").checked,
      includeComments: $("exportComments").checked, actual: format === "har" && $("exportVersion").value === "actual"});
  };
  $("requestImport").onclick = () => submit("session_import", {}, [...$("sessionFile").files]);
  $("requestDelete").onclick = () => submit("session_delete", {instanceId: caps.instanceId, sessionId: page.sessionId});

  return {reset, configure, clearDetail, clearPage, pageReady, addSelector, select, syncSelection: () => desk.selection(selected.size)};
})();
