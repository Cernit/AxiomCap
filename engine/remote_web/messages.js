"use strict";

// Message reads share the page's cancellation, authorization and revision.
// Keep only references for pinned selections. Render captured data as text.
const messageViews = (() => {
  const labels = {url: "网址与查询参数", headers: "头与 Cookie", bodies: "正文与字节"};
  const versions = {Request: "原始请求", Sent: "实际发送", Response: "上游响应", Delivered: "实际交付"};
  const kinds = {summary: "摘要", query: "网址与查询参数", form: "表单", headers: "头与尾部字段",
    json: "JSON 字段", text: "文本", bytes: "原始字节", missing: "内容不可用"};
  const types = {header: "头", trailer: "尾部", cookie: "Cookie", setCookie: "Set-Cookie",
    string: "字符串", number: "数字", object: "空对象", array: "空数组", boolean: "布尔值", null: "空值"};
  let fields, canCompare, canInspect, pinned, current, selection, next, shown, loading;

  function configure(caps) {
    fields = (caps.detailFields ?? []).filter(key => Object.hasOwn(labels, key));
    canInspect = caps.operations.includes("records_inspect") && fields.length > 0;
    canCompare = caps.operations.includes("records_compare");
    text("messageGrants", canInspect ? "可查看 " + fields.map(key => labels[key]).filter(Boolean).join("、") :
      "可对比摘要。");
  }

  function resetRows() {
    next = null;
    $("showRaw").onchange = null;
    for (const id of ["messageRows", "messageSides", "messageNotes", "messageStatus", "messageCount"])
      $(id).replaceChildren();
    $("messageNext").disabled = $("messageFirst").disabled = true;
  }

  function close() {
    selection = null;
    if ($("messageView").open) $("messageView").close();
    $("messageView").hidden = true;
    resetRows();
    text("messageSource", "");
  }

  function clearDetail() {
    close();
    current = null;
    $("inspect").hidden = $("pin").hidden = $("compare").hidden = $("messageGrants").hidden = true;
  }

  function select(detail) {
    current = detail;
    $("inspect").hidden = !supports("request") && !supports("response");
    $("pin").hidden = !canCompare || pinned?.recordId === detail.ref.recordId;
    const same = !pinned || pinned.recordId === detail.ref.recordId;
    const versions = detail.hasRequest && detail.hasSent || detail.hasResponse && detail.hasDelivered;
    $("compare").hidden = !canCompare || same && !versions;
    $("messageGrants").hidden = !canCompare && !canInspect;
    text("pin", pinned ? "改选为 A" : "选为 A");
    text("compare", same ? "对比此条的两个版本" : "与 A 对比");
  }

  function unpin() {
    pinned = null;
    $("unpin").hidden = true;
    text("unpin", "");
    if (current) select(current);
  }

  function relation(link, anchor, ref, label) {
    if (!canCompare) return link;
    const group = element("span"), button = element("button", "对比");
    group.className = "relation";
    button.setAttribute("aria-label", "对比" + label + " " + ref.recordId.slice(0, 10));
    button.onclick = () => open(anchor, ref);
    group.append(link, button);
    return group;
  }

  function chooseParts(preferred) {
    const response = $("direction").value === "response";
    const parts = [];
    if (selection.right) parts.push("summary");
    if (!response && fields.includes("url")) parts.push("query");
    if (!response && fields.includes("bodies")) parts.push("form");
    if (fields.includes("headers")) parts.push("headers");
    if (fields.includes("bodies")) parts.push("body", "bytes");
    $("part").replaceChildren();
    for (const part of parts) {
      const title = part === "body" ? "正文" : kinds[part];
      $("part").add(new Option(title, part));
    }
    if (parts.includes(preferred)) $("part").value = preferred;
    for (const id of ["leftActual", "rightActual"]) {
      $(id).options[0].textContent = response ? "上游响应" : "原始请求";
      $(id).options[1].textContent = response ? "实际交付" : "实际发送";
    }
  }

  function supports(direction) {
    if (!current || !canInspect) return false;
    return direction === "request" ? current.hasRequest || current.hasSent :
      (current.hasResponse || current.hasDelivered) && (fields.includes("headers") || fields.includes("bodies"));
  }

  function open(left, right, direction, scope = page) {
    const compare = !!right;
    selection = {left, right, scope};
    $("messageView").hidden = false;
    text("messageTitle", compare ? "记录对比" : "报文详情");
    text("messageSource", (scope.source === "workingSet" ? "实时工作集" : "已关闭存档") +
      " · " + scope.sessionId.slice(0, 8) + " · 版本 " + scope.version.slice(0, 8));
    $("swap").hidden = $("rightVersion").hidden = $("onlyLabel").hidden = !compare;
    text("versionLabel", compare ? "A 版本" : "报文版本");
    const same = right?.recordId === left.recordId;
    // A local delivery without an upstream response resolves to Delivered
    // on both sides. Prefer the two request versions in that case.
    const requestFirst = compare ? same && !(current?.hasResponse && current.hasDelivered) :
      !supports("response");
    $("direction").options[0].disabled = !compare && !supports("request");
    $("direction").options[1].disabled = !compare && !supports("response");
    $("direction").value = direction || (requestFirst ? "request" : "response");
    $("leftActual").value = "original";
    $("rightActual").value = same ? "actual" : "original";
    $("onlyChanged").checked = true;
    $("showRaw").checked = false;
    chooseParts(compare ? "summary" : direction === "request" && fields.includes("url") ? "query" : "body");
    $("messageView").showModal();
    read();
  }

  function side(record, slot) {
    const card = element("div");
    const id = element("code", record.ref.recordId);
    const status = record.code ? " · " + record.code : "";
    const version = versions[record.message] ?? "缺少报文";
    const parts = [clock(record.atMs), record.method, duration(record.durationMs)];
    if (record.size != null) parts.push(record.size + " B");
    if (record.messagePartial) parts.push("仅保留 " + record.retainedBytes + " B");
    if (record.decompressed) parts.push("已解压");
    else if (record.decoded) parts.push("来源已解码");
    if (record.simulated) parts.push("模拟");
    if (record.waitMs) parts.push("等待 " + duration(record.waitMs));
    card.append(element("strong", slot + version + status), id, element("span", parts.filter(Boolean).join(" · ")));
    $("messageSides").append(card);
  }

  function fieldRow(name, cut, type) {
    const row = element("div"), key = element("div");
    row.setAttribute("role", "row");
    key.setAttribute("role", "rowheader");
    key.className = "field-name";
    if (type) key.append(element("small", type));
    key.append(element("code", name || "（空名称）"));
    if (cut) key.append(element("small", "已截短"));
    row.append(key);
    return row;
  }

  function valueCell(value, other, bytes) {
    const cell = element("code");
    cell.setAttribute("role", "cell");
    if (value == null || value === "") {
      cell.className = "absent";
      cell.textContent = value == null ? "—" : "（空）";
    } else if (bytes && other !== value) {
      const adjacent = other?.split(" ") ?? [];
      value.split(" ").forEach((byte, i) => {
        if (i) cell.append(" ");
        cell.append(byte === adjacent[i] ? byte : element("mark", byte));
      });
    } else if (!bytes && other && value !== other && Math.max(value.length, other.length) > 32) {
      // Highlight the differing middle on long lines without splitting
      // a surrogate pair. The server's changed flag remains authoritative.
      const a = Array.from(value), b = Array.from(other);
      const n = Math.min(a.length, b.length);
      let start = 0, tail = 0;
      while (start < n && a[start] === b[start]) start++;
      while (tail < n - start && a.at(-1 - tail) === b.at(-1 - tail)) tail++;
      const end = a.length - tail;
      cell.append(a.slice(0, start).join(""));
      if (end > start) cell.append(element("mark", a.slice(start, end).join("")));
      cell.append(a.slice(end).join(""));
    } else cell.textContent = value;
    if (value && !bytes) {
      const content = element("span");
      content.className = "field-value";
      content.append(...cell.childNodes);
      cell.append(content);
    }
    return cell;
  }

  // Measure rendered lines, including wrapped or highlighted text. A value
  // that fits on desktop may need folding when the same dialog narrows.
  function fitValues() {
    const values = [...$("messageRows").querySelectorAll(".field-value:not(.expanded)")];
    const overflow = values.map(node => node.scrollHeight > node.clientHeight + 1);
    values.forEach((node, i) => {
      const actions = node.nextElementSibling;
      if (!overflow[i]) return actions?.remove();
      if (actions) return;
      const bar = element("span"), toggle = element("button", "展开"), copy = element("button", "复制");
      bar.className = "field-actions";
      toggle.setAttribute("aria-expanded", "false");
      toggle.onclick = () => {
        const expanded = node.classList.toggle("expanded");
        toggle.setAttribute("aria-expanded", String(expanded));
        toggle.textContent = expanded ? "收起" : "展开";
        if (!expanded) {
          node.scrollIntoView({block: "nearest"});
          fitValues();
        }
      };
      copy.title = "复制手机返回的字段值，已截短时仅复制返回部分";
      copy.onclick = async () => {
        try {
          await navigator.clipboard.writeText(node.textContent);
          copy.textContent = "已复制";
        } catch { copy.textContent = "请手动复制"; }
        setTimeout(() => { copy.textContent = "复制"; }, 1800);
      };
      bar.append(toggle, copy);
      node.after(bar);
    });
  }
  new ResizeObserver(fitValues).observe($("messageRows"));

  function inspectFields(fields) {
    $("messageRows").replaceChildren();
    for (const f of fields) {
      let {name, value} = f;
      if ($("showRaw").checked && f.raw != null) {
        const equals = f.raw.indexOf("=");
        name = equals < 0 ? f.raw : f.raw.slice(0, equals);
        value = equals < 0 ? "（已截短）" : f.raw.slice(equals + 1);
      }
      const row = fieldRow(name, f.truncated, types[f.kind]);
      row.append(valueCell(f.flag ? "（无等号）" : value));
      $("messageRows").append(row);
    }
    fitValues();
  }

  function render(result, start) {
    const compare = !!selection.right;
    $("messageRows").className = compare ? "comparison" : "inspection";
    if (compare) {
      side(result.left, "A · ");
      side(result.right, "B · ");
    } else side(result.record, "");
    const unit = result.kind === "bytes" ? " 个块" : " 项";
    const status = [kinds[result.kind], result.total + unit];
    if (compare) {
      status.push(result.changed + unit + "不同");
      if (result.byteChanges != null) status.push(result.byteChanges + " 字节不同");
      const delta = result.durationDeltaMs;
      if (delta != null) status.push(delta ? "耗时" + (delta < 0 ? "减少 " : "增加 ") + duration(Math.abs(delta)) : "耗时相同");
    }
    text("messageStatus", status.join(" · "));
    function note(value) {
      if (value) $("messageNotes").append(element("p", value));
    }
    if (result.incomplete) note("覆盖不完整。仅核对当前可读的记录和已采集内容。");
    if (result.truncated) note("本页有过长字段，已截短显示。差异按整个已保留预览计算。");
    note(result.notice);
    for (const message of result.notices ?? []) note(message);
    if (compare && result.left.message && result.left.message === result.right.message &&
        result.left.ref.recordId === result.right.ref.recordId)
      note("两侧指向同一份报文。可切换方向或报文版本。");
    else if (!result.total && !result.notice && !result.notices?.length) note("没有可显示的内容。");
    else if (compare && result.total && !result.changed)
      note(result.incomplete ? "可读部分未见差异，无法核对缺失内容。" : "已比较的内容没有差异。");
    $("messageRows").scrollTop = 0;
    if (compare) {
      if (result.fields.length) {
        const titles = element("div");
        titles.className = "columns";
        titles.setAttribute("role", "row");
        for (const label of [result.kind === "bytes" ? "偏移" : "字段", "A", "B"]) {
          const title = element("span", label);
          title.setAttribute("role", "columnheader");
          titles.append(title);
        }
        $("messageRows").append(titles);
      }
      for (const f of result.fields) {
        const row = fieldRow(f.name, f.truncated);
        if (f.changed) row.className = "changed";
        const bytes = result.kind === "bytes";
        row.append(valueCell(f.a, f.b, bytes), valueCell(f.b, f.a, bytes));
        $("messageRows").append(row);
      }
      fitValues();
    } else {
      inspectFields(result.fields);
      if (!$("rawLabel").hidden) $("showRaw").onchange = () => inspectFields(result.fields);
    }
    shown = start + result.fields.length;
    next = result.nextCursor;
    text("messageCount", result.fields.length ? "第 " + (start + 1) + " – " + shown + " 项" : "");
    $("messageFirst").disabled = !start;
    $("messageNext").disabled = !next;
  }

  function read(cursor, start = 0) {
    const {left, right} = selection;
    const {source, version} = selection.scope;
    const direction = $("direction").value, part = $("part").value;
    const actual = $("leftActual").value === "actual";
    const options = {source, version, direction, part, cursor, limit: 40};
    const args = right ? {...options, left, right, leftActual: actual,
      rightActual: $("rightActual").value === "actual", onlyChanged: $("onlyChanged").checked} :
      {...options, ref: left, actual};
    $("rawLabel").hidden = !!right || !["query", "form"].includes(part);
    // A newer message read supersedes the pending one but keeps this
    // panel open. Other workspace actions cancel and close a pending read.
    loading = null;
    run(async signal => {
      resetRows();
      text("messageStatus", "正在读取…");
      loading = signal;
      const cancel = () => { if (loading === signal) close(); };
      signal.addEventListener("abort", cancel, {once: true});
      try {
        const result = await api(right ? "records_compare" : "records_inspect", args, signal);
        const same = (record, ref) => record.ref.instanceId === ref.instanceId &&
          record.ref.sessionId === ref.sessionId && record.ref.recordId === ref.recordId;
        if (result.source !== source || result.version !== version || result.direction !== direction ||
            result.part !== part || !same(right ? result.left : result.record, left) || right && !same(result.right, right))
          throw new Error("revision_conflict");
        render(result, start);
      } catch (e) {
        if (!signal.aborted) close();
        throw e;
      } finally {
        if (loading === signal) loading = null;
        signal.removeEventListener("abort", cancel);
      }
    });
  }

  $("pin").onclick = () => {
    pinned = current.ref;
    $("unpin").hidden = false;
    text("unpin", "A · " + pinned.recordId.slice(0, 10) + "  ×");
    $("unpin").setAttribute("aria-label", "取消选择 A");
    select(current);
  };
  $("unpin").onclick = unpin;
  $("inspect").onclick = () => open(current.ref);
  $("compare").onclick = () => open(pinned ?? current.ref, current.ref);
  $("closeMessage").onclick = () => {
    if (loading && request?.signal === loading) request.abort();
    close();
  };
  $("messageView").oncancel = event => {
    event.preventDefault();
    $("closeMessage").click();
  };
  $("swap").onclick = () => {
    [selection.left, selection.right] = [selection.right, selection.left];
    const a = $("leftActual"), b = $("rightActual");
    [a.value, b.value] = [b.value, a.value];
    read();
  };
  $("messageSettings").onchange = event => {
    if (event.target.id === "showRaw") return;
    if (event.target.id === "direction") chooseParts($("part").value);
    read();
  };
  $("messageFirst").onclick = () => { read(); $("messageView").scrollIntoView({block: "start"}); };
  $("messageNext").onclick = () => { read(next, shown); $("messageView").scrollIntoView({block: "start"}); };
  return {configure, select, unpin, clearDetail, relation, supports,
    inspect: direction => open(current.ref, null, direction), compare: (left, right, scope) => open(left, right, null, scope)};
})();
