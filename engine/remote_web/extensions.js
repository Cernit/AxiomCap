"use strict";

// Like list and comparison, bind each scan to the current page revision.
// A continuation can be a scan checkpoint or the next page of final groups.
const extensions = (() => {
  const labels = {messages: "消息历史", checks: "被动检查", tags: "插件标签"};
  const hints = {
    messages: "按消息时间排序，序号沿用原连接。搜索范围包括主题和已保留的可读正文。",
    checks: "只汇总已有结果，按插件版本、规则和目标分组。每组最多列出 10 条记录，未命中也不能排除风险。",
    tags: "在手机上运行已启用的标签插件。状态统计覆盖列表全部命中，标签明细按所选条件统计，每组最多列出 10 条记录。"
  };
  let next, queryArgs, active, tagRevision;

  function reset() {
    active?.abort();
    active = next = queryArgs = null;
    $("extOutput").replaceChildren();
    text("extStatus", "");
    text("extCount", "");
    text("extClose", "收起");
    $("extNext").disabled = $("extFirst").disabled = true;
    $("extRun").disabled = false;
  }

  function close() {
    reset();
    $("extForm").reset();
    $("extensions").hidden = $("openExtensions").disabled = true;
  }

  function configure(caps) {
    tagRevision = caps.tagRevision;
    const kind = $("extKind");
    kind.replaceChildren();
    for (const [key, name] of Object.entries(labels)) {
      if (caps.operations.includes("records_" + key)) kind.add(new Option(name, key));
    }
    $("openExtensions").hidden = !kind.options.length;
  }

  function checkTags(revision) {
    if (revision === tagRevision) return;
    tagRevision = revision;
    if ($("extensions").hidden || $("extKind").value !== "tags") return;
    reset();
    text("extStatus", "标签插件已变更，请重新扫描。");
  }

  function select() {
    reset();
    $("extForm").reset();
    const kind = $("extKind").value;
    document.querySelectorAll("[data-ext]").forEach(node => {
      node.hidden = !node.dataset.ext.split(" ").includes(kind);
    });
    text("extScope", kind === "messages" ? "正文或主题" : "标签文字或来源插件");
    text("extHint", hints[kind]);
    text("extRun", kind === "checks" ? "汇总已有结果" : kind === "tags" ? "扫描标签" : "查询消息");
  }

  function args(kind) {
    const {sessionId, source, version, filter} = page;
    const params = {sessionId, source, version, filter, limit: 20};
    if (kind === "checks") return params;
    if ($("extTerm").value) {
      params.term = $("extTerm").value;
      params.caseSensitive = $("extCase").checked;
      params.regex = $("extRegex").checked;
      if (kind === "tags") params.negative = $("extNegative").checked;
    } else if (["extCase", "extRegex", "extNegative"].some(id => $(id).checked)) {
      error("请填写搜索词。");
      return;
    }
    if (kind === "messages") {
      if ($("extProtocol").value) params.protocol = $("extProtocol").value;
      if ($("extDirection").value) params.direction = $("extDirection").value;
      if ($("extType").value) params.kind = $("extType").value;
      params.oldest = $("extOldest").checked;
    } else if ($("extTagged").value) params.tags = {tagged: $("extTagged").value === "true"};
    return params;
  }

  function render(result, kind) {
    const output = $("extOutput"), data = result[kind];
    const items = data.items ?? data.counts;
    const metrics = element("div", "");
    metrics.className = "metrics";
    output.replaceChildren(metrics);
    function line(title, ids, note) {
      const row = element("div", "");
      row.className = "extRow";
      row.append(element("b", title));
      if (note) row.append(element("div", note));
      const links = element("div", "");
      links.className = "examples";
      for (const recordId of ids ?? []) {
        const button = element("button", recordId.slice(0, 10));
        button.title = recordId;
        button.onclick = () => run(signal => detail(signal, {
          instanceId: result.instanceId, sessionId: result.sessionId, recordId
        }));
        links.append(button);
      }
      if (links.childElementCount) row.append(links);
      output.append(row);
    }
    let stats;
    if (kind === "messages") {
      stats = {连接: data.connections, 消息总数: data.total, 已保留: data.retained, 匹配消息: data.count};
      for (const m of items) {
        line([clock(m.atMs), m.protocol, m.outgoing ? "发送" : "接收", m.kind, "#" + m.index, m.size + " B",
          m.partial ? "内容不完整" : ""].filter(Boolean).join(" · "), [m.id], [m.topic, m.preview].filter(Boolean).join("  —  "));
      }
    } else if (kind === "checks") {
      stats = {已完成: data.checked, 完成且无发现: data.clean, 未检查: data.unscanned, 等待中: data.pending,
        未完成: data.incomplete, 其中失败: data.failed, 有发现: data.flagged, 含高风险: data.high, 发现项: data.findings};
      for (const {issue, count, ids} of items) {
        const severity = {high: "高", medium: "中", low: "低", info: "提示"}[issue.severity];
        line([severity, issue.title, count + " 条"].join(" · "), ids,
          [issue.name + " v" + issue.version, issue.id, issue.location, issue.evidence, issue.advice].join(" · "));
      }
    } else {
      stats = {有标签: data.tagged.count, 无标签: data.untagged.count, 扫描失败: data.failed.count,
        未扫描: data.unscanned.count, 符合条件: data.selected.count};
      if (data.failed.count) line("未全部成功，已排除在无标签和负向搜索之外", data.failed.ids);
      if (data.selected.count) line("符合条件的记录", data.selected.ids);
      for (const label of items) line(label.text + " · " + label.count + " 条", label.ids, label.source + " · " + label.pluginId);
    }
    for (const [label, number] of Object.entries(stats)) {
      const cell = element("div", "");
      cell.append(element("span", label), element("strong", number));
      metrics.append(cell);
    }
    if (data.truncated) output.append(element("p", "结果超过保留上限，请缩小筛选范围。"));
    text("extCount", "本页 " + items.length + (kind === "messages" ? " 条消息" : " 组"));
  }

  async function load(signal, cursor) {
    const kind = $("extKind").value;
    const continuation = !!cursor;
    const params = continuation ? queryArgs : args(kind);
    if (!params) return;
    reset();
    queryArgs = params;
    active = request;
    $("extRun").disabled = true;
    text("extClose", "取消");
    text("extStatus", "正在扫描…");
    const stop = () => {
      active = null;
      reset();
      text("extStatus", "已取消");
    };
    signal.addEventListener("abort", stop, {once: true});
    try {
      do {
        const result = await api("records_" + kind, {...params, cursor}, signal);
        if (result.version !== params.version || result.sessionId !== params.sessionId || result.source !== params.source)
          throw new Error("revision_conflict");
        const coverage = ["扫描 " + result.scanned + " / " + result.total, "列表命中 " + result.matched];
        if (result.incomplete) coverage.push("覆盖不完整");
        if (result.unreadable) coverage.push("不可读 " + result.unreadable);
        if (result.partialRecords) coverage.push("记录不完整 " + result.partialRecords);
        text("extStatus", coverage.join(" · "));
        cursor = result.nextCursor;
        if (result[kind]) {
          next = cursor;
          render(result, kind);
          $("extNext").disabled = !next;
          break;
        }
      } while (cursor);
    } catch (e) {
      if (!signal.aborted) text("extStatus", "本次分析未完成");
      throw e;
    } finally {
      signal.removeEventListener("abort", stop);
      if (!signal.aborted) {
        active = null;
        text("extClose", "收起");
        $("extFirst").disabled = !continuation;
        $("extRun").disabled = false;
      }
    }
  }

  $("openExtensions").onclick = () => {
    select();
    $("extensions").hidden = false;
    $("extensions").scrollIntoView({block: "nearest"});
  };
  $("extKind").onchange = select;
  $("extForm").oninput = reset;
  $("extForm").onsubmit = event => { event.preventDefault(); run(signal => load(signal)); };
  $("extNext").onclick = () => run(signal => load(signal, next));
  $("extFirst").onclick = () => run(signal => load(signal));
  $("extClose").onclick = () => {
    if (active) active.abort();
    else { close(); $("openExtensions").disabled = !page; }
  };
  return {configure, close, checkTags};
})();
