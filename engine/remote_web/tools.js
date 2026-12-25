"use strict";

// The phone owns decoding, matching, the VM and all plugin dispatch.
// Keep drafts ephemeral. Never evaluate code or markup from a phone response.
const analysisTools = (() => {
  const names = {bytes_transform: "字节转换", bytes_smart_decode: "智能解码",
    records_protobuf: "Protobuf 报文", rules_preview: "规则预览", scripts_test: "脚本检查与试跑",
    plugin_actions: "插件动作"};
  const hints = {
    bytes_transform: "输入和输出各限 256 KiB。URL 解码保留 +，表单解码将 + 视为空格。",
    bytes_smart_decode: "逐步尝试常见编码，最多 6 步，每步输出限 256 KiB。",
    records_protobuf: "从当前类型库选取消息。普通报文请留空帧号，流式报文可选择前 32 帧中的数据帧。",
    rules_preview: "只核对当前记录。未填写的条件不限，放行或阻断至少需要一个条件。",
    scripts_test: "手机沙箱限时 150 ms，代码最多 32 KiB。试跑使用原始报文，不保存草稿或发送请求。",
    plugin_actions: "仅列出已启用的动作。插件可以使用自己的设置。运行时从空白临时存储开始，结束后丢弃。"
  };
  const kinds = {tools: "工具", decoders: "解码", encoders: "编码", inspectors: "详情",
    analyzers: "会话分析", exporters: "会话导出", annotations: "标签", passive: "被动检查",
    request: "请求处理", response: "响应处理", responders: "模拟响应", networkProfiles: "网络配置"};
  const labels = {url: "网址", headers: "头字段", bodies: "正文", tags: "插件标签", checks: "被动检查"};
  const operations = ["plugin_tool", "plugin_transform", "plugin_inspect", "plugin_session"];
  const missing = {message_missing: "未保留该方向的报文", incomplete_message: "报文不完整，无法解码",
    not_protobuf: "该内容不是可解码的 Protobuf 数据", incomplete_frame: "该帧不完整", frame_missing: "未找到该帧"};
  const mode = () => $("toolKind").value;
  const output = $("toolOutput");
  let caps, pending, catalog, action;
  const allowed = op => !!caps?.operations.includes(op);
  const sampleTool = op => ["records_protobuf", "rules_preview", "scripts_test", "plugin_inspect"].includes(op);
  const selectedOp = () => mode() === "plugin_actions" ? action?.operation : mode();
  const catalogOp = () => mode() === "records_protobuf" ? "protobuf_types" : mode() === "plugin_actions" ? "plugin_actions" : "";
  const options = {
    url: "URL", form: "表单", base64: "Base64", base64url: "Base64 URL", hex: "十六进制",
    gzip: "Gzip", zlib: "Zlib", html: "HTML", json: "JSON 字符串"
  };
  const codecs = {};
  for (const [key, name] of Object.entries(options)) {
    codecs[key + ".decode"] = name + " 解码";
    codecs[key + ".encode"] = name + " 编码";
  }
  Object.assign(codecs, {"json.pretty": "格式化 JSON", "json.compact": "压缩 JSON", sha256: "SHA-256",
    "html.text": "提取 HTML 文本", "xml.pretty": "格式化 XML", "ndjson.pretty": "格式化 NDJSON",
    "form.pretty": "查看表单", "zip.list": "列出 ZIP 条目"});
  for (const [op, name] of Object.entries(codecs)) $("byteAction").add(new Option(name, op));

  function status(message = "", failed = false) {
    text("toolStatus", message);
    $("toolStatus").classList.toggle("bad", failed);
  }

  function clearResult(message = "") {
    pending?.abort();
    pending = null;
    output.replaceChildren();
    status(message);
  }

  function dropCatalog() {
    action = catalog = null;
    $("protoType").replaceChildren();
    $("toolAction").replaceChildren();
    $("toolParams").replaceChildren();
    text("toolPermission", "");
    $("toolMore").hidden = true;
  }

  function reset() {
    caps = null;
    clearResult();
    dropCatalog();
    for (const id of ["toolScope", "toolSummary", "toolHint"]) text(id, "");
    $("toolKind").replaceChildren();
    $("toolForm").reset();
    $("tools").open = false;
    $("toolPanel").hidden = $("toolSample").hidden = true;
  }

  function update() {
    const op = selectedOp(), plugin = mode() === "plugin_actions", rule = op === "rules_preview";
    const sample = sampleTool(op), session = op === "plugin_session";
    const script = op === "scripts_test", proto = op === "records_protobuf";
    const transform = op === "bytes_transform", smart = op === "bytes_smart_decode";
    const runnable = !plugin || !!action?.actionRef && operations.includes(op);
    const target = caps?.queryFields?.includes("targets");
    $("toolReload").hidden = !catalogOp();
    $("toolReload").disabled = $("toolMore").disabled = !!pending;
    $("toolPlugins").hidden = !plugin;
    $("toolBytes").hidden = !transform && !smart && op !== "plugin_transform";
    $("transformField").hidden = !transform;
    $("stepsField").hidden = !smart;
    $("toolProto").hidden = !proto;
    $("toolDraft").hidden = !rule && !script;
    $("draftScriptField").hidden = !script;
    $("draftIPField").hidden = $("draftHeaderField").hidden = $("draftAllow").hidden = $("draftBlock").hidden = !rule;
    $("draftCodeField").hidden = !rule || $("draftStage").value !== "response";
    for (const id of ["draftApp", "draftHost", "draftPath", "draftIP"]) $(id).disabled = rule && !target;
    $("draftHeader").disabled = !caps?.queryFields?.includes("headers") && !caps?.detailFields?.includes("headers");
    $("toolCheck").hidden = !script || !allowed("scripts_check");
    $("toolCheck").disabled = !!pending;
    $("toolRun").hidden = !runnable || !allowed(op);
    $("toolRun").disabled = !!pending || (sample && !reference) || (session && !page) || (proto && !catalog);
    $("toolCancel").hidden = !pending;
    text("toolRun", rule ? "预览匹配" : script ? "试跑脚本" : proto || smart ? "解码" : plugin ? "运行动作" : "转换");
    const source = page?.source === "workingSet" ? "工作集" : "存档";
    let scope = "";
    if (sample && runnable && allowed(op)) {
      scope = reference ? source + " · 记录 " + reference.recordId.slice(0, 10) : "请先在记录列表中选择一条样本。";
    } else if (session && runnable) {
      scope = page ? source + " · 会话 " + page.sessionId.slice(0, 8) + " 的全部摘要，忽略列表筛选，最多 500 条。" : "请先查询一个会话。";
    }
    if (rule && (!target || $("draftHeader").disabled)) scope += " 灰色条件需要相应的目标或头字段授权。";
    if (proto && !caps?.detailFields?.includes("url")) scope += " 未授权网址，自动模式仅按字段号解码。";
    text("toolScope", scope);
    text("toolHint", hints[mode()] || "");
  }

  function selection() {
    if (!caps) return;
    $("protoFrame").value = "";
    $("toolSample").hidden = !reference || !caps.operations.some(sampleTool);
    if ((sampleTool(selectedOp()) || selectedOp() === "plugin_session") && !pending?.catalog) clearResult();
    update();
  }

  function configure(next) {
    const prior = caps;
    caps = next;
    if (!prior) {
      const picker = $("toolKind");
      picker.replaceChildren();
      for (const [op, title] of Object.entries(names)) {
        if (allowed(op) || (op === "scripts_test" && allowed("scripts_check"))) {
          const name = op === "scripts_test" && !allowed(op) ? "脚本检查" : op === "scripts_test" && !allowed("scripts_check") ? "脚本试跑" : title;
          picker.add(new Option(name, op));
        }
      }
      $("toolPanel").hidden = !picker.options.length;
      text("toolSummary", Array.from(picker.options, o => o.text).join(" · "));
      selection();
    } else if (next.pluginRevision !== prior.pluginRevision && mode() === "plugin_actions") {
      clearResult("插件已变更，请重新选择动作。");
      dropCatalog();
      update();
      if ($("tools").open) loadCatalog();
    }
  }

  class InputError extends Error {}
  async function task(work, loading = false) {
    clearResult(loading ? "正在读取列表…" : "正在手机上运行…");
    const job = pending = new AbortController();
    job.catalog = loading;
    update();
    try {
      await work(job.signal);
    } catch (e) {
      if (job.signal.aborted) return;
      if (authorizationLost(e)) return disconnect(messages[e.message]);
      if (e instanceof InputError) return status(e.message, true);
      if (!Object.hasOwn(messages, e.message)) return offline();
      const stale = ["revision_conflict", "cursor_expired"].includes(e.message);
      if (stale && catalogOp()) dropCatalog();
      const explanation = {
        invalid_argument: "请核对输入格式、类型和长度限制。",
        unsupported_scope: "记录不在插件范围内，或会话超过可分析上限。",
        needs_device_action: "请在手机上检查插件是否就绪。"
      }[e.message];
      status(stale && catalogOp() ? "样本或列表已变化，请刷新并重新选择。" : explanation || messages[e.message], true);
    } finally {
      if (pending === job) {
        pending = null;
        update();
      }
    }
  }

  function chooseAction() {
    action = catalog?.items[$("toolAction").value];
    const panel = $("toolParams");
    panel.replaceChildren();
    const notes = [];
    if (action) {
      notes.push(action.pluginId + " v" + action.version);
      if (action.requiredFields?.length) notes.push("需授权" + action.requiredFields.map(k => labels[k]).join("、"));
      if (action.unavailable) notes.push(action.unavailable === "forbidden" ? "当前无权调用" : "请在手机上配置和使用");
      else if (!action.actionRef) notes.push("请在「扩展分析」中查看" + labels[action.operation?.slice(8)]);
      for (const field of action.fields || []) {
        const label = element("label", field.title);
        const input = element(field.type === "select" ? "select" : field.type === "multiline" ? "textarea" : "input");
        input.id = "param-" + field.id;
        if (field.type === "boolean") {
          input.type = "checkbox";
          label.className = "check";
          input.checked = field.default;
        } else {
          if (field.type === "select") for (const value of field.options) input.add(new Option(value, value));
          else if (field.type === "integer") {
            input.type = "number";
            input.min = 0;
            input.max = field.max ?? 0;
          } else if (field.type === "multiline") input.rows = 4;
          input.value = field.default ?? "";
        }
        label.append(input);
        panel.append(label);
      }
      showConditions();
    }
    text("toolPermission", notes.join(" · "));
    update();
  }

  function showConditions() {
    for (const {id, visibleWhen: when} of action?.fields || []) {
      if (when) $("param-" + id).parentElement.hidden = !when.values.includes($("param-" + when.field).value);
    }
  }

  // maxlength silently truncates pasted drafts and counts UTF-16 code units.
  // Reject the entire input using the same UTF-8 byte limits as the phone.
  const tooLong = (value, limit) => value.length > limit || new TextEncoder().encode(value).length > limit;

  function params() {
    const result = Object.create(null);
    for (const field of action.fields || []) {
      const input = $("param-" + field.id);
      let value = field.type === "boolean" ? input.checked : input.value;
      if (field.type === "integer") {
        if (!/^\d+$/.test(value) || +value > (field.max ?? 0)) throw new InputError("请检查整数参数 " + field.title);
        value = +value;
      }
      if (typeof value === "string" && tooLong(value, 4096))
        throw new InputError(field.title + " 最多 4096 字节。");
      result[field.id] = value;
    }
    return result;
  }

  function loadCatalog(more = false) {
    const op = catalogOp();
    if (!op || !allowed(op)) return;
    if (!more) dropCatalog();
    return task(async signal => {
      const result = await api(op, {cursor: catalog?.nextCursor}, signal);
      if (catalog && catalog.version !== result.version) throw new Error("revision_conflict");
      const proto = op === "protobuf_types";
      // A plugin can be enabled between heartbeats. Refresh both grants
      // and tag state before accepting a newly discovered action.
      if (!proto && result.version !== caps.pluginRevision) {
        const current = await api("capabilities", {}, signal);
        if (current.pluginRevision !== result.version) throw new Error("revision_conflict");
        caps = current;
        extensions.checkTags(caps.tagRevision);
      }
      if (!catalog) {
        catalog = {version: result.version, items: []};
        if (proto) $("protoType").add(new Option("自动选择", ""));
        else $("toolAction").add(new Option("请选择动作", ""));
      }
      for (const item of result.items) {
        if (proto) $("protoType").add(new Option(item, item));
        else $("toolAction").add(new Option([item.name, kinds[item.kind], item.title].join(" · ") +
          (item.unavailable ? "（不可用）" : ""), String(catalog.items.length)));
        catalog.items.push(item);
      }
      catalog.nextCursor = result.nextCursor;
      $("toolMore").hidden = !catalog.nextCursor;
      status(result.total ? "已载入 " + catalog.items.length + " / " + result.total + (proto ? " 个类型" : " 个动作")
        : proto ? "未启用类型库，将按字段号解码。" : "暂无已启用的插件动作，请在手机上管理插件。");
    }, true);
  }

  function selectMode() {
    clearResult();
    dropCatalog();
    if (mode() === "scripts_test" && ["block", "allow"].includes($("draftStage").value)) $("draftStage").value = "request";
    update();
    if (catalogOp()) return loadCatalog();
  }

  function inputBytes() {
    const value = $("byteData").value;
    const limit = 256 * 1024;
    if ($("byteFormat").value === "base64") {
      if (value.length > Math.ceil(limit / 3) * 4) throw new InputError("输入超过 256 KiB。");
      let binary;
      try { binary = atob(value); } catch {}
      if (binary === undefined || btoa(binary) !== value) throw new InputError("请输入带填充的标准 Base64，不能包含空格或换行。");
      if (binary.length > limit) throw new InputError("输入超过 256 KiB。");
      return value;
    }
    if (value.length > limit) throw new InputError("输入超过 256 KiB。");
    const bytes = new TextEncoder().encode(value);
    if (bytes.length > limit) throw new InputError("输入超过 256 KiB。");
    let binary = "";
    for (let i = 0; i < bytes.length; i += 8192) binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
    return btoa(binary);
  }

  function argumentsFor(op) {
    const sample = reference && {ref: reference, source: page.source, version: page.version};
    if (op === "bytes_transform") return {action: $("byteAction").value, data: inputBytes()};
    if (op === "bytes_smart_decode") return {maxSteps: Number($("byteSteps").value), data: inputBytes()};
    if (op === "records_protobuf") {
      const q = {...sample, schemaVersion: catalog.version, direction: $("protoDirection").value,
        actual: $("protoActual").checked, type: $("protoType").value || undefined};
      if ($("protoFrame").value !== "") q.frame = Number($("protoFrame").value);
      return q;
    }
    if (["rules_preview", "scripts_check", "scripts_test"].includes(op)) {
      const draft = {}, stage = $("draftStage").value;
      const sizes = {App: 256, Host: 255, Method: 32, Path: 2048, IP: 45, Header: 4096};
      for (const [field, limit] of Object.entries(sizes)) {
        const input = $("draft" + field);
        if (input.disabled || !input.value || (op !== "rules_preview" && ["IP", "Header"].includes(field))) continue;
        if (tooLong(input.value, limit)) throw new InputError("条件过长，该项最多 " + limit + " 字节。");
        draft[field.toLowerCase()] = input.value;
      }
      if (op === "rules_preview") {
        if (stage === "response" && $("draftCode").value) draft.code = Number($("draftCode").value);
        return {...sample, rule: {action: stage, ...draft}};
      }
      const source = $("draftScript").value;
      if (tooLong(source, 32768) || !source.trim()) throw new InputError("请填写脚本，最多 32 KiB。");
      return {...(op === "scripts_test" ? sample : {}), script: {...draft, stage, source}};
    }
    const actionRef = action?.actionRef;
    if (actionRef && op === action.operation) {
      if (op === "plugin_tool") return {actionRef, params: params()};
      if (op === "plugin_transform") return {actionRef, data: inputBytes()};
      if (op === "plugin_inspect") return {actionRef, ...sample};
      if (op === "plugin_session") return {actionRef, params: params(), instanceId: caps.instanceId,
        sessionId: page.sessionId, source: page.source, version: page.version};
    }
    throw new InputError("请重新选择工具。");
  }

  function details(title, content, open = false) {
    const node = element("details");
    node.open = open;
    node.append(element("summary", title), element("pre", content));
    output.append(node);
  }

  function byteOutput(data, title) {
    const binary = atob(data);
    output.append(element("h3", title + " · " + binary.length + " 字节"));
    try {
      const value = new TextDecoder("utf-8", {fatal: true}).decode(Uint8Array.from(binary, c => c.charCodeAt(0)));
      if (/[\0-\x08\x0b\x0c\x0e-\x1f]/.test(value)) throw new Error();
      output.append(element("pre", value));
      details("查看 Base64", data);
    } catch {
      details("二进制 · Base64", data, true);
    }
    const reuse = element("button", "用作下一次输入");
    reuse.onclick = () => {
      $("byteFormat").value = "base64";
      $("byteData").value = data;
      clearResult("已保留原始字节，选择操作后再运行。");
      update();
      $("byteData").focus();
    };
    output.append(reuse);
  }

  function renderProto(result) {
    const view = result.view;
    const message = {Request: "原始请求", Sent: "实际发出", Response: "原始响应", Delivered: "实际交付"}[result.message];
    status([message, view?.Method, view?.Type, view?.Stream, view?.Unknown && "有未知字段",
      view?.Truncated && "字段已截断", view?.Notice, result.notice, missing[result.unavailable]].filter(Boolean).join(" · "), !!result.unavailable);
    for (const frame of result.frames || []) {
      const button = element("button", "帧 " + frame.index + " · " + frame.kind + (frame.partial ? "（不完整）" : ""));
      button.disabled = frame.index === result.frame || !frame.protobuf || frame.partial;
      button.onclick = () => { $("protoFrame").value = frame.index; execute("records_protobuf"); };
      output.append(button);
    }
    if (view?.JSON) details("JSON", view.JSON, true);
    if (view?.Fields?.length) details("字段树", JSON.stringify(view.Fields, null, 2), !view.JSON);
  }

  function renderPlugin(result) {
    const scope = result.session;
    status(result.notice || (scope ? "使用 " + scope.count + " / " + scope.total + " 条摘要" : "已完成"), !!result.notice);
    if (result.data !== undefined) byteOutput(result.data, "插件输出");
    if (result.text !== undefined) details("报告 · " + result.extension, result.text, true);
    for (const part of result.sections || []) {
      const section = element("details");
      section.open = !part.collapsed;
      section.append(element("summary", [part.title, part.badge].filter(Boolean).join(" · ") || "内容"));
      if (part.warning) {
        const note = element("p", part.warning);
        note.className = "bad";
        section.append(note);
      }
      for (const value of [part.text, part.code, part.json]) if (value) section.append(element("pre", value));
      if (part.rows) section.append(element("pre", part.rows.map(row => row.join("  ·  ")).join("\n")));
      output.append(section);
    }
  }

  function render(op, result) {
    if (result.incomplete) output.append(element("p", "样本覆盖不完整，请结合保留范围核对结果。"));
    if (op === "bytes_transform" || op === "bytes_smart_decode") {
      status(result.notice || "完成 " + result.steps.length + " 步", !!result.notice);
      result.steps.forEach((step, i) => byteOutput(step.data, (i + 1) + ". " + (codecs[step.action] || step.action)));
    } else if (op === "records_protobuf") renderProto(result);
    else if (op === "rules_preview") status({match: "匹配", miss: "不匹配", unknown: "样本缺少必要字段，无法判定。"}[result.result]);
    else if (op === "scripts_check") status(result.valid ? "语法检查通过" : result.notice, !result.valid);
    else if (op === "scripts_test") {
      const p = result.preview;
      if (!p) return status(result.notice, true);
      status([p.matches ? "匹配" : "未匹配", p.changed ? "有变化" : "无变化", duration(p.durationMs)].join(" · "));
      if (p.log) details("日志", p.log, true);
      details("试跑前", JSON.stringify(p.before, null, 2), true);
      details("试跑后", JSON.stringify(p.after, null, 2), true);
    } else renderPlugin(result);
    output.scrollTop = 0;
  }

  function execute(op) {
    if (pending || !allowed(op)) return;
    // Do not let e.g. a previous frame number block a byte transform.
    for (const input of $("toolForm").querySelectorAll("input[type=number]")) {
      if (!input.closest("[hidden]") && !input.reportValidity()) return;
    }
    return task(async signal => {
      const args = argumentsFor(op);
      const result = await api(op, args, signal);
      render(op, result);
    });
  }

  $("tools").ontoggle = () => {
    if (!$("tools").open) {
      clearResult();
      dropCatalog();
      update();
    } else if (!pending && !catalog) selectMode();
  };
  $("toolSample").onclick = () => {
    const preferred = ["records_protobuf", "rules_preview", "scripts_test", "plugin_actions"];
    if (!sampleTool(selectedOp()) || !allowed(selectedOp())) $("toolKind").value = preferred.find(allowed);
    if ($("tools").open) {
      if (!catalog || selectedOp() !== "plugin_inspect") selectMode();
    } else $("tools").open = true;
    $("tools").scrollIntoView({block: "start"});
  };
  $("toolKind").onchange = selectMode;
  $("toolReload").onclick = () => loadCatalog();
  $("toolMore").onclick = () => loadCatalog(true);
  $("toolAction").onchange = chooseAction;
  $("toolForm").oninput = event => {
    if (event.target === $("protoDirection") || event.target === $("protoActual")) $("protoFrame").value = "";
    if (pending?.catalog) return;
    clearResult();
    showConditions();
    update();
  };
  $("toolForm").onsubmit = event => {
    event.preventDefault();
    if (!$("toolRun").hidden && !$("toolRun").disabled) return execute(selectedOp());
  };
  $("toolCheck").onclick = () => execute("scripts_check");
  $("toolCancel").onclick = () => { clearResult("已取消"); update(); };
  return {configure, selection, reset};
})();
