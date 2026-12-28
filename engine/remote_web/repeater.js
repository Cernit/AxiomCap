"use strict";

// This view has no mutation path. Tabs retain record references and UI choices
// only. Read the selected message again on activation, under one phone version.
const repeater = (() => {
  const tabs = [], focused = new Map(), limit = 12;
  const session = () => $("session").value || page?.sessionId || "";
  const inSession = tab => tab.base.sessionId === session();
  let showing = "";
  const parts = [
    ["query", "参数", "url"], ["headers", "头部", "headers"], ["body", "正文", "bodies"],
    ["form", "表单", "bodies"], ["bytes", "字节", "bodies"]
  ];
  const versions = {Request: "请求", Sent: "实际发送", Response: "响应", Delivered: "实际交付"};
  const same = (a, b) => !!a && !!b && a.recordId === b.recordId && a.instanceId === b.instanceId && a.sessionId === b.sessionId;
  let fields = [], grant, canCompare, canRelate, enabled, visible, selected, flight, detail;

  function configure(caps) {
    const has = op => caps.operations.includes(op);
    const nextFields = ["url", "headers", "bodies"].filter(key => caps.detailFields?.includes(key));
    const allow = has("records_get") && has("records_inspect") && nextFields.length > 0;
    const relate = has("records_analyze") && !!caps.queryFields?.includes("targets");
    const next = JSON.stringify([caps.instanceId, allow, has("records_compare"), relate, nextFields]);
    if (grant && next !== grant) {
      if (visible) {
        if ($("messageView").open) $("closeMessage").click();
        desk.dock("");
      }
      reset();
      $("openRepeater").hidden = true;
    }
    grant = next;
    fields = nextFields;
    enabled = allow;
    canCompare = has("records_compare");
    canRelate = relate;
    $("repeaterNav").hidden = !enabled;
  }

  function clearRead() {
    flight?.abort();
    flight = detail = null;
    $("rpRequest").replaceChildren();
    $("rpResponse").replaceChildren();
    $("rpCompare").hidden = $("rpHistory").hidden = true;
    text("rpScope", "");
    text("rpStatus", "");
  }

  function hide() {
    visible = false;
    clearRead();
    $("rpPick").replaceChildren();
    $("rpRun").replaceChildren();
  }

  function reset() {
    hide();
    selected = null;
    showing = "";
    focused.clear();
    grant = null;
    enabled = false;
    fields = [];
    tabs.length = 0;
    $("rpTabs").replaceChildren();
    $("rpActive").hidden = true;
    $("repeaterNav").hidden = true;
  }

  function retain(ids) {
    for (let i = tabs.length - 1; i >= 0; --i) {
      if (!ids.has(tabs[i].base.sessionId)) tabs.splice(i, 1);
    }
    for (const id of focused.keys()) if (!ids.has(id)) focused.delete(id);
    if (selected && !tabs.includes(selected)) {
      selected = null;
      clearRead();
      $("rpRun").replaceChildren();
      strip();
    }
  }

  function pageChanged() {
    if (!visible) return;
    if (showing !== session()) return show();
    const list = $("rpPick");
    list.replaceChildren();
    for (const row of page?.items ?? []) {
      if (row.ref.sessionId !== session()) continue;
      list.add(new Option([row.method, row.clientCode || row.upstreamCode, clock(row.atMs),
        row.ref.recordId.slice(0, 8)].filter(Boolean).join(" · "), row.ref.recordId));
    }
    if (reference) list.value = reference.recordId;
    if (list.selectedIndex === -1 && list.options.length) list.selectedIndex = 0;
    list.hidden = $("rpAdd").hidden = !list.options.length;
    text("rpHint", list.hidden ? "请先从抓包或历史打开会话，再选择一条记录。" :
      "从上方选择一条记录，或在抓包详情中选择「在重发器查看」。");
  }

  function strip() {
    const bar = $("rpTabs");
    bar.replaceChildren();
    bar.hidden = !selected;
    $("rpEmpty").hidden = !!selected;
    $("rpActive").hidden = !selected;
    if (!selected) return;
    for (const tab of tabs.filter(inSession)) {
      const item = element("div"), title = tab.base.recordId.slice(0, 10);
      const button = element("button", [tab.method, title].filter(Boolean).join("  "));
      button.title = tab.base.sessionId + " / " + tab.base.recordId;
      button.setAttribute("aria-pressed", String(tab === selected));
      button.onclick = () => show(tab);
      const close = element("button", "×");
      close.setAttribute("aria-label", "关闭标签 " + title);
      close.onclick = () => {
        const i = tabs.indexOf(tab);
        if (i < 0) return;
        const siblings = tabs.filter(inSession);
        const position = siblings.indexOf(tab);
        if (position < 0) return;
        tabs.splice(i, 1);
        if (selected === tab) return show(siblings[position + 1] ?? siblings[position - 1] ?? null);
        strip();
      };
      item.append(button, close);
      bar.append(item);
      if (tab === selected) button.scrollIntoView({block: "nearest", inline: "nearest"});
    }
  }

  function open(ref, source, method) {
    if (!enabled || !ref || !source || ref.sessionId !== session()) return;
    let tab = tabs.find(t => t.source === source && same(t.base, ref));
    if (!tab) {
      if (tabs.length >= limit) return error("最多打开 12 个重发标签，请先关闭一个。");
      tab = {base: {...ref}, source, method, run: ref.recordId, ids: [ref.recordId], request: {}, response: {}};
      tabs.push(tab);
    }
    return show(tab);
  }

  function failed(e, signal, node) {
    if (signal.aborted) return;
    if (authorizationLost(e)) return disconnect(messages[e.message]);
    if (!messages[e.message]) return offline();
    if (["revision_conflict", "cursor_expired", "not_found", "forbidden"].includes(e.message)) {
      clearRead();
      text("rpStatus", e.message === "revision_conflict" || e.message === "cursor_expired" ?
        "记录版本已变化。请刷新后重新核对。" : messages[e.message]);
    } else node.textContent = messages[e.message];
  }

  function menu(label, items, preferred, choose) {
    const select = element("select");
    select.setAttribute("aria-label", label);
    for (const [key, title] of items) select.add(new Option(title, key));
    if (items.some(item => item[0] === preferred)) select.value = preferred;
    select.onchange = () => choose(select.value);
    return select;
  }

  function pane(d, direction, signal) {
    const response = direction === "response", name = response ? "响应" : "请求";
    const host = $(response ? "rpResponse" : "rpRequest"), choices = selected[direction];
    const head = element("div"), status = element("p"), rows = element("dl"), footer = element("div");
    head.className = "rp-bar";
    head.append(element("h3", name));
    status.className = "note";
    host.replaceChildren(head, status, rows, footer);
    const available = (response ? ["Response", "Delivered"] : ["Request", "Sent"]).filter(key => d["has" + key]);
    const options = parts.filter(([key, , field]) => fields.includes(field) && !(response && ["query", "form"].includes(key)));
    if (!available.length || !options.length) {
      status.textContent = available.length ? "当前授权未提供这些字段。" : "没有可读的" + name + "。";
      return;
    }
    let readId = 0;
    const message = menu(name + "版本", available.map(key => [key, versions[key]]), choices.message, () => read());
    const part = menu(name + "部分", options, choices.part || (response ? "body" : "query"), () => read());
    message.hidden = available.length < 2;
    head.append(message, part);

    async function read(cursor, offset = 0) {
      const id = ++readId;
      choices.message = message.value;
      choices.part = part.value;
      const {ref, source, version} = d, actual = ["Sent", "Delivered"].includes(choices.message);
      status.textContent = "正在读取…";
      rows.replaceChildren();
      footer.replaceChildren();
      try {
        const result = await api("records_inspect", {ref, source, version, direction,
          part: choices.part, actual, cursor, limit: 40}, signal);
        if (signal.aborted || id !== readId) return;
        if (result.source !== source || result.version !== version || result.direction !== direction ||
            result.part !== choices.part || !same(result.record?.ref, ref) ||
            result.record.message && result.record.message !== choices.message) throw new Error("revision_conflict");
        const record = result.record;
        status.textContent = [versions[record.message], record.size == null ? "" : record.size + " B", result.incomplete && "覆盖不完整",
          record.messagePartial && "仅保留部分报文", result.truncated && "内容已截短",
          result.notice, !result.fields.length && "此部分没有可显示的字段"].filter(Boolean).join(" · ");
        for (const field of result.fields) {
          const title = element("dt", (field.name || "—") + (field.truncated ? " · 已截短" : ""));
          const value = element("dd", field.flag ? "（无等号）" : field.value ?? "");
          rows.append(title, value);
        }
        rows.scrollTop = 0;
        const end = offset + result.fields.length;
        if (offset || result.nextCursor) {
          const first = element("button", "首页"), next = element("button", "下一页");
          first.disabled = !offset;
          next.disabled = !result.nextCursor;
          first.onclick = () => read();
          next.onclick = () => read(result.nextCursor, end);
          footer.append(first, element("span", (offset + 1) + " – " + end), next);
        }
      } catch (e) {
        if (id === readId) failed(e, signal, status);
      }
    }
    return read();
  }

  function historyMenu(tab) {
    const select = $("rpRun");
    select.replaceChildren();
    for (const [i, id] of tab.ids.entries())
      select.add(new Option((i ? "同源重放 " + i : "起始记录") + " · " + id.slice(0, 8), id));
    select.value = tab.run;
    select.disabled = tab.ids.length < 2;
  }

  async function show(tab = focused.get(session())) {
    if (!enabled || tab && (!inSession(tab) || !tabs.includes(tab))) return;
    desk.dock("repeater");
    visible = true;
    showing = session();
    if (tab) focused.set(showing, tab);
    else focused.delete(showing);
    selected = tab;
    clearRead();
    pageChanged();
    strip();
    if (!tab) {
      $("rpRun").replaceChildren();
      return;
    }
    historyMenu(tab);
    flight = new AbortController();
    const signal = flight.signal, source = tab.source, ref = {...tab.base, recordId: tab.run};
    text("rpStatus", "正在读取记录…");
    try {
      const d = await api("records_get", {ref, source}, signal);
      if (signal.aborted) return;
      if (!same(d.ref, ref) || d.source !== source || !d.version) throw new Error("revision_conflict");
      detail = d;
      $("rpCompare").hidden = !canCompare || tab.run === tab.base.recordId;
      $("rpHistory").hidden = !canRelate;
      $("rpHistory").disabled = false;
      text("rpScope", [source === "workingSet" ? "实时工作集" : "已关闭存档", ref.sessionId.slice(0, 8),
        clock(d.atMs), d.method, d.upstreamCode || d.clientCode, duration(d.durationMs), d.partial && "部分记录"]
        .filter(Boolean).join(" · "));
      text("rpStatus", "");
      await Promise.all(["request", "response"].map(direction => pane(d, direction, signal)));
    } catch (e) { failed(e, signal, $("rpStatus")); }
  }

  $("rpHistory").onclick = async () => {
    if (!canRelate || !detail) return;
    const tab = selected, {source, version} = detail, ref = tab.base, {sessionId} = ref;
    const signal = flight.signal;
    $("rpHistory").disabled = true;
    text("rpStatus", "正在查询同源重放…");
    try {
      let cursor, result;
      do {
        result = await api("records_analyze", {ref, sessionId, source, filter: {}, version, cursor, limit: 20}, signal);
        if (signal.aborted) return;
        if (result.version !== version || result.source !== source || result.instanceId !== ref.instanceId ||
            result.sessionId !== sessionId) throw new Error("revision_conflict");
        cursor = result.nextCursor;
      } while (cursor);
      const group = result.report?.relations?.replays;
      if (!group) throw new Error("unsupported_scope");
      tab.ids = [...new Set([ref.recordId, ...group.ids, tab.run])];
      historyMenu(tab);
      text("rpStatus", ["同源重放 " + group.count + " 条", group.count > group.ids.length && "最多展示 20 条",
        (result.incomplete || !result.scanComplete) && "覆盖不完整"].filter(Boolean).join(" · "));
    } catch (e) { failed(e, signal, $("rpStatus")); }
    finally { if (!signal.aborted) $("rpHistory").disabled = false; }
  };
  $("rpCompare").onclick = () => {
    if (!canCompare || !detail || selected.run === selected.base.recordId) return;
    messageViews.compare(selected.base, detail.ref,
      {sessionId: detail.ref.sessionId, source: detail.source, version: detail.version});
  };
  $("rpRun").onchange = () => {
    const id = $("rpRun").value;
    if (!selected?.ids.includes(id)) return;
    selected.run = id;
    return show();
  };
  $("rpRefresh").onclick = () => show();
  $("rpAdd").onclick = () => {
    const row = page?.items?.find(item => item.ref.recordId === $("rpPick").value);
    if (row) return open(row.ref, page.source, row.method);
  };
  $("openRepeater").onclick = () => open(reference, page?.source,
    page?.items?.find(item => same(item.ref, reference))?.method);
  return {configure, show, hide, reset, pageChanged, retain};
})();
