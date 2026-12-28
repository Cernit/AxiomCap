"use strict";

// Presentation only. The existing readers own permissions, versions and cancellation.
// All paths are local constants. Phone data is rendered only as text.
const desk = (() => {
  const glyphs = {
    pulse: "M2 12h5l3-9 4 18 3-9h5",
    chart: "M4 19V10m8 9V4m8 15v-6",
    repeat: "m15 2 4 4-4 4M19 6H7a4 4 0 0 0-4 4v3m6 9-4-4 4-4m-4 4h12a4 4 0 0 0 4-4v-3",
    waterfall: "M3 4v16m4-14h5m-2 6h7m-3 6h7",
    branch: "M4 6a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0M15 6a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0M9.5 18a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0M6.5 9v1q0 2 2 2h7q2 0 2-2V9M12 12v3",
    tools: "M4 7h16q2 0 2 2v9q0 2-2 2H4q-2 0-2-2V9q0-2 2-2Zm4 0V5q0-2 2-2h4q2 0 2 2v2M2 12h20M8 11v3m8-3v3",
    history: "M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v5l3 2",
    settings: "M10 2h4l.7 2.6 2.4 1.5 2.7-.6 2 3.5-2 2v2l2 2-2 3.5-2.7-.6-2.4 1.5L14 22h-4l-.7-2.6-2.4-1.5-2.7.6-2-3.5 2-2v-2l-2-2 2-3.5 2.7.6 2.4-1.5ZM8.5 12a3.5 3.5 0 1 0 7 0 3.5 3.5 0 1 0-7 0",
    monitor: "M4 3h16q2 0 2 2v10q0 2-2 2H4q-2 0-2-2V5q0-2 2-2ZM12 17v4m-4 0h8",
    moon: "M21 14A9.5 9.5 0 0 1 10 3a9.2 9.2 0 1 0 11 11Z",
    sun: "M7 12a5 5 0 1 0 10 0 5 5 0 1 0-10 0M12 2v1m0 18v1M2 12h1m18 0h1M5 5l1 1m12 12 1 1M5 19l1-1M18 6l1-1",
    help: "M2.5 12a9.5 9.5 0 1 0 19 0 9.5 9.5 0 1 0-19 0M9 9a3 3 0 1 1 5 2.25l-2 1.5V14m0 3v.1",
    wifi: "M2 8q10-9 20 0M5 12q7-6.5 14 0M8 16q4-4 8 0m-4 3.5v.1",
    usb: "M12 17V3L9 6m3-3 3 3M9.5 19a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0M5 11v2l7 3m7-5v1l-7 2M4 10h2V8H4Zm14 0h2V8h-2Z",
    copy: "M9 8h10q2 0 2 2v10q0 2-2 2H9q-2 0-2-2V10q0-2 2-2Zm7-4q0-2-2-2H5q-2 0-2 2v10q0 2 1 2",
    layers: "m2 7 10-5 10 5-10 5Zm0 5 10 5 10-5M2 17l10 5 10-5",
    refresh: "M4 11a8.3 8.3 0 1 1 1.8 6M4 4v7h7",
    sync: "M3 10a9 9 0 0 1 16-4l2 3m0-6v6h-6M21 14a9 9 0 0 1-16 4l-2-3m0 6v-6h6",
    record: "M5 12a7 7 0 1 0 14 0 7 7 0 1 0-14 0",
    stop: "M5 5h14v14H5Z",
    pause: "M7 5h2v14H7Zm8 0h2v14h-2Z",
    play: "M6 4v16l13-8Z",
    flag: "M5 21V4q4-3 8-1t7 0v11q-3 2-7 0t-8 1",
    blocks: "M3 3h7v7H3Zm11 0h7v7h-7ZM3 14h7v7H3Zm11 0h7v7h-7Z",
    import: "M12 3v12m-5-5 5 5 5-5M3 15v4q0 2 2 2h14q2 0 2-2v-4",
    export: "M12 15V3m-5 5 5-5 5 5M3 15v4q0 2 2 2h14q2 0 2-2v-4",
    more: "M5 12h.1m6.9 0h.1m6.9 0h.1",
    search: "M3 10.5a7.5 7.5 0 1 0 15 0 7.5 7.5 0 1 0-15 0M16 16l5 5",
    sort: "M3 6h12M3 12h8M3 18h4M18 21V7m-4 10 4 4 4-4",
    filter: "M3 7h4m4 0h10M3 17h10m4 0h4M7 5h4v4H7Zm6 10h4v4h-4Z",
    folder: "M2 6q0-2 2-2h6l2 3h8q2 0 2 2v9q0 2-2 2H4q-2 0-2-2Z",
    inbox: "M2 13 6 4h12l4 9v6q0 1-2 1H4q-2 0-2-1Zm0 0h6l1 3h6l1-3h6",
    x: "M6 6l12 12M6 18 18 6", check: "m4 12 5 5L20 6",
    up: "m6 15 6-6 6 6", down: "m6 9 6 6 6-6", right: "m9 6 6 6-6 6", first: "M5 5v14m12-13-6 6 6 6",
    expand: "M4 10V4h6m4 0h6v6M4 14v6h6m4 0h6v-6",
    shrink: "M10 4v6H4m16 0h-6V4M4 14h6v6m4 0v-6h6",
    compare: "M4 8h16l-5-5m5 13H4l5 5"
  };

  const svgNode = tag => document.createElementNS("http://www.w3.org/2000/svg", tag);
  function icon(name) {
    const svg = svgNode("svg"), path = svgNode("path");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    svg.setAttribute("class", "glyph i-" + name);
    path.setAttribute("d", glyphs[name]);
    svg.append(path);
    return svg;
  }

  function pressed(button, active) {
    button.setAttribute("aria-pressed", String(active));
  }

  function theme(value) {
    const next = ["light", "dark"].includes(value) ? value : "auto";
    document.documentElement.dataset.theme = next;
    for (const button of $("themes").children) {
      const selected = button.dataset.theme === next;
      pressed(button, selected);
      if (selected) {
        $("theme").replaceChildren(icon(button.dataset.icon));
        $("theme").title = "主题 · " + button.textContent;
      }
    }
    $("theme").setAttribute("aria-label", $("theme").title);
    $("theme").setAttribute("aria-expanded", "false");
    $("themes").hidden = true;
  }

  function setupGuide() {
    let saved;
    try { saved = localStorage.getItem("axiom-appearance"); } catch {}
    theme(saved);
    $("theme").onclick = () => {
      $("themes").hidden = !$("themes").hidden;
      $("theme").setAttribute("aria-expanded", String(!$("themes").hidden));
    };
    for (const button of $("themes").children) button.onclick = () => {
      theme(button.dataset.theme);
      try { localStorage.setItem("axiom-appearance", button.dataset.theme); } catch {}
      $("theme").focus();
    };
    const dismiss = event => {
      if (!$("themes").hidden && !event.target.closest(".popover")) $("theme").click();
    };
    document.addEventListener("click", dismiss);
    document.addEventListener("focusin", dismiss);
    $("help").onclick = () => $("guide").showModal();

    const [lan, adb] = $("transport").children;
    const phone = $("phoneStep").textContent, pairing = $("pairStep").textContent;
    for (const button of [lan, adb]) button.onclick = () => {
      pressed(lan, button === lan);
      pressed(adb, button === adb);
      $("adbStep").hidden = button !== adb;
      text("phoneStep", button === lan ? phone :
        "用 USB 连接手机，在「工具 → 远程连接」中开启 ADB 转发。在电脑执行转发命令，端口以手机显示为准。");
      text("pairStep", button === lan ? pairing :
        "若端口有变，请使用 127.0.0.1:端口。核对两端的六位码，一致时在手机上点「确认配对」。");
      text("connectCommand", button === lan ? "axiomcap-mcp connect 手机IP" : "axiomcap-mcp connect 127.0.0.1");
      text("copyState", "");
    };
    let feedback;
    for (const button of document.querySelectorAll("[data-copy]")) button.onclick = async () => {
      try {
        await navigator.clipboard.writeText(button.previousElementSibling.textContent);
        text("copyState", "已复制命令");
        button.replaceChildren(icon("check"));
        setTimeout(() => button.replaceChildren(icon("copy")), 1400);
      } catch { text("copyState", "请选中命令后手动复制。"); }
      clearTimeout(feedback);
      feedback = setTimeout(() => text("copyState", ""), 2200);
    };
  }

  let sessions = [], activeDock = "", index = -1, timeline = false;
  const filtersBySession = new Map();
  let currentSession = "";
  const sourceLabel = () => $("source").selectedOptions[0].text;
  const canArchive = s => ["closed", "partial"].includes(s.historyStatus);
  const preferredSource = s => s.workingSetCount || !canArchive(s) ? "workingSet" : "closedHistory";
  const sessionDate = ms => ms ? new Date(ms).toLocaleString("zh-CN", {
    year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false
  }) : "当前会话";

  function historyList() {
    const needle = $("historySearch").value.trim().toLowerCase(), source = $("historyType").value;
    const list = $("historyList");
    list.replaceChildren();
    const states = {active: "采集中", closing: "存档收尾中", closed: "已存档", partial: "部分存档", none: "未存档"};
    for (const s of sessions) {
      if (source === "closedHistory" && !canArchive(s) || source === "workingSet" && !s.workingSetCount ||
          source === "liveHistory" && s.historyStatus !== "active") continue;
      const date = sessionDate(s.startedMs);
      if (needle && !(s.sessionId + " " + date).toLowerCase().includes(needle)) continue;
      const button = element("button"), title = element("strong", date);
      if (s.sessionId === $("session").value) {
        button.setAttribute("aria-current", "true");
        title.append(element("small", "当前"));
      }
      const counts = ["工作集 " + s.workingSetCount, states[s.historyStatus] || "存档状态未知"];
      if (s.historyCount != null) counts.push("存档 " + s.historyCount);
      button.append(title, element("code", s.sessionId), element("span", counts.join(" · ")), icon("right"));
      button.onclick = () => {
        $("history").close();
        dock("");
        switchSession(s, source);
        $("query").click();
      };
      list.append(button);
    }
    if (!list.childElementCount) list.append(element("p", sessions.length ? "没有符合条件的会话。" : "暂无会话。"));
  }

  function setSessions(items) {
    sessions = items;
    const ids = new Set(items.map(s => s.sessionId));
    repeater.retain(ids);
    for (const id of filtersBySession.keys()) if (!ids.has(id)) filtersBySession.delete(id);
    if (currentSession && !ids.has(currentSession)) {
      currentSession = "";
      resetFilters();
    }
    $("source").disabled = $("session").disabled = !items.length;
    $("noSessions").hidden = !!items.length;
    if (!items.length) {
      $("source").value = "workingSet";
      $("session").add(new Option("暂无会话", ""));
    }
    if ($("history").open) historyList();
  }

  function files(panel) {
    if ($("recordTools").hidden) return;
    text("fileScope", page ? sourceLabel() + " · " + page.sessionId + " · " + $("selectionCount").textContent : "尚未选择会话");
    for (const node of $("recordTools").querySelectorAll("details")) node.open = node.id === panel && !node.hidden;
    $("recordTools").append($("fileNotices"));
    $("recordTools").showModal();
    $("recordTools").querySelector(".dialog-content").scrollTop = 0;
  }

  function selection(count) {
    if (count) liveList.stop();
    const boxes = $("rows").querySelectorAll("input[type=checkbox]");
    const visible = [...boxes].filter(box => box.checked).length;
    $("tickPage").checked = !!visible && visible === boxes.length;
    $("tickPage").indeterminate = !!visible && visible < boxes.length;
    $("tickPage").disabled = !boxes.length;
    $("batchBar").classList.toggle("has-selection", count > 0);
    $("showImport").hidden = $("importHistory").hidden = $("emptyImport").hidden = $("importPanel").hidden;
    $("emptySchema").hidden = $("schemaPanel").hidden;
    $("showExport").hidden = $("exportPanel").hidden;
    $("showFiles").hidden = $("recordTools").hidden ||
      ["importPanel", "exportPanel", "schemaPanel", "deletePanel"].every(id => $(id).hidden);
  }

  function configure(caps) {
    repeater.configure(caps);
    $("navigation").hidden = false;
    $("openConfig").hidden = $("settingsPanel").hidden;
    $("rulesNav").hidden = $("settingsPanel").hidden || !caps.configDomains?.includes("rules");
    $("tools").hidden = $("toolPanel").hidden;
    $("extTab").hidden = $("openExtensions").hidden;
    $("analysisNav").hidden = !caps.operations.includes("records_analyze") && $("extTab").hidden;
    $("reportTab").hidden = $("analyze").hidden = !caps.operations.includes("records_analyze");
    $("searchTitle").hidden = $("textSearch").hidden && !caps.queryFields?.includes("annotations");
  }

  function reset() {
    repeater.reset();
    filtersBySession.clear();
    currentSession = "";
    sessions = [];
    timeline = false;
    pressed($("waterfall"), false);
    $("noSessions").hidden = true;
    $("navigation").hidden = $("openConfig").hidden = true;
    for (const dialog of document.querySelectorAll("dialog[open]")) dialog.close();
    $("historyList").replaceChildren();
    $("historySearch").value = "";
    for (const id of ["filterChips", "insights", "fileScope", "analysisScope"]) $(id).replaceChildren();
    dock("");
  }

  // A dock stays in the same document as the list so switching tools never
  // drops the selected record. The full-height layout is explicit on desktop.
  function dock(name) {
    if (name) liveList.stop();
    if (activeDock === "repeater" && name !== "repeater") repeater.hide();
    if (activeDock !== name) expand(false);
    activeDock = name;
    $("analysisDesk").hidden = name !== "analysis";
    $("repeaterDesk").hidden = name !== "repeater";
    // An open tool can stay alongside analysis on wide screens. Only an
    // explicit close releases its catalogue and cancels a pending job.
    if (name !== "analysis") $("tools").open = name === "tools";
    if (name) $("workspace").dataset.dock = name;
    else delete $("workspace").dataset.dock;
    text("dockTitle", name === "repeater" ? "重发记录" : name === "analysis" ? "会话分析" : name === "tools" ? "工具" : "");
    for (const [id, match] of [["trafficNav", ""], ["analysisNav", "analysis"], ["repeaterNav", "repeater"], ["tools", "tools"]]) {
      if (name === match) $(id).setAttribute("aria-current", "page");
      else $(id).removeAttribute("aria-current");
    }
  }

  function hideAnalysis(kind) {
    if (kind && $("analysisDesk").dataset.tab !== kind) return;
    if (activeDock === "analysis") dock($("tools").open ? "tools" : "");
  }

  function expand(full) {
    $("workspace").classList.toggle("expanded", full);
    for (const button of document.querySelectorAll("[data-expand]")) {
      button.title = full ? "还原面板" : "展开面板";
      button.setAttribute("aria-label", button.title);
      button.replaceChildren(icon(full ? "shrink" : "expand"));
    }
  }

  function analysis(kind) {
    dock("analysis");
    const ext = kind === "extensions";
    pressed($("reportTab"), !ext);
    pressed($("extTab"), ext);
    $("analysisDesk").dataset.tab = kind;
    $("noAnalysis").hidden = !!page;
    text("analysisScope", page ? sourceLabel() + " · " + page.sessionId.slice(0, 8) : "");
    $("analysisDesk").querySelector(".dock-body").scrollTop = 0;
  }

  function detailFocus() {
    if ($("workspace").classList.contains("expanded")) expand(false);
    if (activeDock && matchMedia("(max-width: 820px)").matches) dock("");
  }

  function setupNavigation() {
    $("trafficNav").onclick = () => {
      if (!activeDock && !$("inspector").hidden && matchMedia("(max-width: 820px)").matches) $("closeDetail").click();
      else dock("");
    };
    $("tools").querySelector("summary").onclick = event => {
      if (activeDock === "analysis" && $("tools").open) {
        event.preventDefault();
        dock("tools");
      }
    };
    $("tools").addEventListener("toggle", () => {
      if ($("tools").open) dock("tools");
      else if (activeDock === "tools") dock("");
    });
    $("repeaterNav").onclick = () => repeater.show();
    $("analysisNav").onclick = () => {
      if (!page) return analysis("analysis");
      if ($("analyze").hidden) $("openExtensions").click();
      else if ($("analysis").hidden) $("analyze").click();
      else analysis("analysis");
    };
    $("reportTab").onclick = $("analysisNav").onclick;
    $("extTab").onclick = () => {
      if (!page) return analysis("extensions");
      if ($("extensions").hidden) $("openExtensions").click();
      else analysis("extensions");
    };
    for (const button of document.querySelectorAll("[data-undock]")) button.onclick = () => {
      if (button.closest("#repeaterDesk")) return dock("");
      if (button.closest("#toolPanel")) {
        $("tools").open = false;
        return;
      }
      if (activeDock === "analysis") {
        if (!$("closeAnalysis").hidden) $("closeAnalysis").click();
        if (!$("extClose").hidden) $("extClose").click();
      }
      hideAnalysis();
    };
    for (const button of document.querySelectorAll("[data-expand]")) {
      button.onclick = () => {
        if (button.closest("#toolPanel") && activeDock !== "tools") dock("tools");
        expand(!$("workspace").classList.contains("expanded"));
      };
    }
    $("historyNav").onclick = () => {
      $("historySearch").value = $("historyType").value = "";
      historyList();
      $("history").showModal();
    };
    $("historySearch").oninput = $("historyType").onchange = historyList;
    $("rulesNav").onclick = () => workspaceConfig.open("rules");
    $("openConfig").onclick = () => workspaceConfig.open();
    $("emptyRefresh").onclick = () => $("refresh").click();
    $("emptySchema").onclick = () => files("schemaPanel");
    $("showImport").onclick = $("importHistory").onclick = $("emptyImport").onclick = () => {
      $("history").close();
      files("importPanel");
    };
    $("showExport").onclick = () => files("exportPanel");
    $("showFiles").onclick = () => files();
    $("recordTools").onclose = () => {
      if (!$("recordTools").open) $("notices").append($("fileNotices"));
    };
    $("tickPage").onchange = () => {
      if ($("tickPage").checked) $("selectPage").click();
      else for (const box of $("rows").querySelectorAll("input:checked")) box.click();
    };
    for (const button of document.querySelectorAll("[data-close]")) {
      const dialog = button.closest("dialog");
      button.onclick = () => dialog === $("advanced") ? closeFilters(true) : dialog.close();
    }
    for (const dialog of document.querySelectorAll("dialog")) {
      dialog.addEventListener("click", event => {
        if (event.target !== dialog) return;
        const r = dialog.getBoundingClientRect();
        if (event.clientX >= r.left && event.clientX < r.right && event.clientY >= r.top && event.clientY < r.bottom) return;
        if (dialog === $("advanced")) closeFilters(true);
        else if (dialog.requestClose) dialog.requestClose();
        else if (dialog === $("messageView")) $("closeMessage").click();
        else dialog.close();
      });
    }
  }

  // The sheet edits the same typed fields read by the query builder. Keep the
  // original nodes (and rule handlers) until Apply, so Escape is a real cancel.
  function snapshotFilters(root) {
    const rules = [...$("scopeRules").children];
    const state = [...root.querySelectorAll("input,select")].filter(node =>
      node.id !== "session" && node.id !== "source").map(node => [node, node.value, node.checked]);
    return () => {
      $("scopeRules").replaceChildren(...rules);
      for (const [node, value, checked] of state) {
        node.value = value;
        if (node.type === "checkbox") node.checked = checked;
      }
    };
  }

  // Filters and record references live only in the connected browser tab.
  // Never reuse an old result page, selection, cursor or read version.
  function switchSession(item, source) {
    const id = item.sessionId;
    if (currentSession !== id) {
      closeFilters(true);
      if (currentSession) filtersBySession.set(currentSession, snapshotFilters($("filters")));
      resetFilters();
      filtersBySession.get(id)?.();
      filtersBySession.delete(id);
      currentSession = id;
      $("source").value = preferredSource(item);
    }
    $("session").value = id;
    if (source) $("source").value = source;
  }

  let draft;
  function setupFilters() {
    $("showFilters").onclick = () => {
      draft = snapshotFilters($("advanced"));
      $("advanced").showModal();
      $("advanced").querySelector(".dialog-content").scrollTop = 0;
    };
    $("advanced").oncancel = event => {
      event.preventDefault();
      closeFilters(true);
    };
    for (const button of $("categories").children) button.onclick = () => {
      $("category").value = button.dataset.category;
      $("query").click();
    };
    $("clearEmpty").onclick = () => $("reset").click();
    $("session").onchange = () => {
      const item = sessions.find(s => s.sessionId === $("session").value);
      if (item) switchSession(item);
      $("query").click();
    };
    $("source").onchange = $("order").onchange = () => $("query").click();
    $("keyword").addEventListener("search", () => {
      if (!$("keyword").value) {
        $("inline").checked = false;
        $("query").click();
      }
    });
  }

  function closeFilters(cancel = false) {
    if (cancel && draft) {
      draft();
      error();
    }
    draft = null;
    if ($("advanced").open) $("advanced").close();
  }

  function filterState() {
    const chips = $("filterChips");
    chips.replaceChildren();
    for (const button of $("categories").children) pressed(button, button.dataset.category === $("category").value);
    const quick = $("category").value || $("keyword").value || $("upstream").value;
    const groups = [
      ["client"], ["failure"], ["protocols"], ["methods"], ["status"], ["grpcStatus"], ["content"],
      ["minMillis"], ["minBytes"], ["minutes"], ["sinceMs"], ["untilMs"], ["withResponse"], ["breakpoint"],
      ["withParameters"], ["hideStatic"], ["target"], ["host", "exactHost"], ["mime"],
      ["origin", "siteMethod", "sitePath"], ["annotation"], ["inline"], ["term", "textScope", "caseSensitive", "regex", "negative"]
    ];
    function chip(label, clear) {
      const button = element("button", label);
      button.title = "移除筛选 · " + label;
      button.setAttribute("aria-label", button.title);
      button.append(icon("x"));
      button.onclick = () => { clear(); $("query").click(); };
      chips.append(button);
    }
    for (const ids of groups) {
      const field = $(ids[0]), check = field.type === "checkbox";
      if (check ? !field.checked : !field.value) continue;
      const label = field.parentElement;
      const name = check ? label.textContent : label.firstChild.textContent;
      const value = check ? "" : " " + (field.selectedOptions?.[0]?.text ?? field.value);
      chip(name + value, () => {
        for (const id of ids) {
          if ($(id).type === "checkbox") $(id).checked = false;
          else if ($(id).tagName === "SELECT") $(id).selectedIndex = 0;
          else $(id).value = "";
        }
      });
    }
    if ($("scopeRules").children.length) {
      chip("范围规则 " + $("scopeRules").children.length, () => $("scopeRules").replaceChildren());
    }
    const count = chips.childElementCount;
    text("applied", count || "");
    $("showFilters").classList.toggle("active", !!count);
    if (count || quick) {
      const reset = element("button", "清空筛选");
      reset.className = "link";
      reset.onclick = () => $("reset").click();
      chips.append(reset);
    }
  }

  function badge(code) {
    const node = element("span", code || "—");
    if (code) node.className = "badge status-" + Math.floor(code / 100);
    return node;
  }

  function method(row) {
    const label = element("b", row.method || "—");
    label.className = "method";
    if (row.method && row.method !== "GET") label.classList.add("write");
    if (row.method) label.title = row.method;
    return label;
  }

  function time(row) {
    return clock(row.atMs) + "." + String(row.atMs % 1000).padStart(3, "0");
  }

  function addRow(row, maxDuration) {
    const tr = $("rows").insertRow(), id = row.ref.recordId;
    const cell = (name, content) => {
      const td = tr.insertCell();
      td.className = name;
      td.append(content);
      return td;
    };
    recordMutations.addSelector(row, cell("select-col", ""));
    cell("timestamp", time(row));
    cell("verb", method(row));
    cell("upstream", badge(row.upstreamCode));
    cell("client", badge(row.clientCode));
    const verdict = cell("verdict", outcome(row));
    if (row.isFailure != null) verdict.classList.add(row.isFailure ? "failed" : "ok");
    if (row.grpcStatus != null) verdict.append(element("small", "gRPC " + row.grpcStatus));
    if (row.partial) verdict.append(element("small", "不完整"));
    const elapsed = cell("duration", duration(row.durationMs));
    if (row.durationMs != null && maxDuration > 0) {
      const track = element("progress");
      track.max = maxDuration;
      track.value = row.durationMs;
      track.setAttribute("aria-hidden", "true");
      elapsed.append(track);
    }
    const button = element("button");
    button.append(element("span", id.slice(0, 10)));
    button.title = id;
    button.setAttribute("aria-label", "查看记录 " + button.textContent);
    cell("record-id", button);
    tr.onclick = () => run(signal => detail(signal, row.ref, tr));
  }

  // Use the same time scale for all rows, independent of list order.
  // Only draw the interval when the summary has real duration data.
  function drawTimeline() {
    const items = page.items;
    $("waterfall").disabled = !items.length;
    pressed($("waterfall"), timeline);
    $("recordList").classList.toggle("waterfall", timeline && !!items.length);
    if (!timeline || !items.length) return text("timeScale", "记录 ID");
    const first = Math.min(...items.map(row => row.atMs));
    const span = Math.max(...items.map(row => row.atMs - first + (row.durationMs ?? 0)));
    const percent = value => 100 * value / Math.max(span, 1) + "%";
    text("timeScale", "0 – " + duration(span));
    for (const [i, row] of items.entries()) {
      const button = $("rows").rows[i].querySelector("button");
      if (button.querySelector("svg")) continue;
      const plot = svgNode("svg"), mark = svgNode(row.durationMs == null ? "circle" : "line");
      plot.setAttribute("aria-hidden", "true");
      const start = percent(row.atMs - first);
      const attributes = row.durationMs == null ? {cx: start, cy: 9, r: 3} :
        {x1: start, y1: 9, x2: percent(row.atMs - first + row.durationMs), y2: 9};
      for (const [key, value] of Object.entries(attributes)) mark.setAttribute(key, value);
      if (row.isFailure) plot.classList.add("failed");
      plot.append(mark);
      button.append(plot);
    }
  }

  function overview(items) {
    const root = $("insights");
    root.replaceChildren();
    if (!items.length) return;
    const failed = items.filter(row => row.isFailure).length;
    const timed = items.filter(row => row.durationMs != null);
    const peak = Math.max(0, ...timed.map(row => row.durationMs));
    const summary = element("div");
    summary.className = "metrics";
    for (const [label, value] of [["记录", items.length], ["异常", failed], ["最长耗时", timed.length ? duration(peak) : "—"]]) {
      const box = element("div");
      box.append(element("span", label), element("strong", value));
      if (label === "异常" && failed) box.className = "bad";
      summary.append(box);
    }
    root.append(summary);
    for (const row of items) addRow(row, peak);
    if (timed.length) {
      const title = element("h3", "记录耗时");
      const legend = element("span", "按开始时间排列");
      title.append(legend);
      const bars = element("div");
      bars.className = "latency";
      const byTime = items.map((row, i) => ({row, i})).filter(item => item.row.durationMs != null)
        .sort((a, b) => a.row.atMs - b.row.atMs);
      const label = element("div");
      label.className = "range";
      label.append(element("span", time(byTime[0].row)), element("span", byTime.length > 1 ? time(byTime.at(-1).row) : ""));
      for (const {row, i} of byTime) {
        const bar = element("button");
        bar.title = [time(row), row.method, duration(row.durationMs), outcome(row)].filter(Boolean).join(" · ");
        bar.setAttribute("aria-label", "查看记录 " + bar.title);
        if (row.isFailure) bar.className = "failed";
        const meter = element("progress");
        meter.max = Math.max(peak, 1);
        meter.value = row.durationMs;
        meter.setAttribute("aria-hidden", "true");
        bar.append(meter);
        bar.onmouseenter = bar.onfocus = () => { textLegend(time(row) + " · " + duration(row.durationMs), true); };
        bar.onmouseleave = bar.onblur = () => { textLegend("按开始时间排列", false); };
        function textLegend(value, highlight) {
          legend.textContent = value;
          $("rows").rows[i]?.classList.toggle("pointed", highlight);
        }
        bar.onclick = () => jump(i);
        bars.append(bar);
      }
      root.append(title, bars, label);
    }
    const breakdown = new Map();
    for (const row of items) {
      const key = row.clientCode ? Math.floor(row.clientCode / 100) : 0;
      breakdown.set(key, (breakdown.get(key) || 0) + 1);
    }
    root.append(element("h3", "交付状态分布"));
    for (const [key, count] of [...breakdown].sort()) {
      const line = element("div");
      line.className = "distribution status-" + key;
      const meter = element("progress");
      meter.max = items.length;
      meter.value = count;
      meter.setAttribute("aria-hidden", "true");
      line.append(element("span", key ? key + "xx" : "无状态"), meter, element("b", count + " 条"));
      root.append(line);
    }
  }

  function pageCleared(keep) {
    repeater.pageChanged();
    $("insights").replaceChildren();
    $("waterfall").disabled = true;
    $("recordList").classList.toggle("waterfall", false);
    text("timeScale", "记录 ID");
    text("pick", "查询后可查看本页记录的耗时和交付状态。");
    $("clearEmpty").hidden = true;
    hideAnalysis();
    if (!keep) selection(0);
    text("analysisScope", "");
  }

  function showPage() {
    repeater.pageChanged();
    overview(page.items);
    drawTimeline();
    text("pick", page.items.length ? "选择一条记录查看详情" : "本页暂无可统计的记录。");
    $("clearEmpty").hidden = !!page.items.length || !!page.nextCursor || !$("filterChips").childElementCount;
    $("rows").closest(".scroll").scrollTop = 0;
  }

  function jump(i) {
    const tr = $("rows").rows[i];
    if (!tr) return;
    tr.querySelector("button").focus({preventScroll: true});
    tr.scrollIntoView({block: "nearest"});
    tr.click();
  }

  function detailTab(actions) {
    $("detailSummary").hidden = actions;
    $("inspector").classList.toggle("actions-mode", actions);
    for (const button of $("detailTabs").children) pressed(button, button.dataset.detail === (actions ? "actions" : "overview"));
  }

  function clearInspector() {
    index = -1;
    $("overview").hidden = false;
    $("inspector").hidden = true;
    $("inspector").classList.toggle("loading", false);
    $("detailHeader").replaceChildren();
  }

  // Highlight immediately, even when another keypress arrives before the
  // details. The active row and the last completed read are different states.
  function startInspector(tr, ref) {
    detailFocus();
    tr ??= [...$("rows").rows].find(row => row.querySelector("button").title === ref.recordId);
    index = tr ? tr.sectionRowIndex : -1;
    if (tr) {
      tr.classList.add("selected");
      tr.scrollIntoView({block: "nearest"});
    }
    $("prevRow").disabled = index <= 0;
    $("nextRow").disabled = index < 0 || index === page.items.length - 1;
    $("overview").hidden = true;
    $("inspector").hidden = false;
    $("inspector").classList.add("loading");
    text("detailHeader", "正在读取记录…");
  }

  function inspector(d) {
    $("inspector").classList.remove("loading");
    const title = $("detailHeader");
    title.replaceChildren(method(d), badge(d.clientCode), element("span", time(d)), element("strong", duration(d.durationMs)));
    for (const button of $("detailTabs").children) {
      const kind = button.dataset.detail;
      if (kind === "actions") {
        button.hidden = $("recordActions").hidden;
        button.textContent = d.pending ? "待处理" : "操作";
      }
      if (kind === "request" || kind === "response") {
        button.hidden = !messageViews.supports(kind);
        button.onclick = () => messageViews.inspect(kind);
      } else button.onclick = () => detailTab(kind === "actions");
    }
    detailTab(!!d.pending && !$("recordActions").hidden);
    $("inspector").parentElement.scrollTop = 0;
    if (matchMedia("(max-width: 820px)").matches) $("closeDetail").focus();
  }

  function key(event) {
    if (event.isComposing || event.defaultPrevented || event.ctrlKey || event.altKey || event.metaKey ||
        document.querySelector("dialog[open]")) return;
    const edit = event.target.matches("input, select, textarea");
    if (event.key === "Escape" && !$("themes").hidden) {
      $("theme").click();
      $("theme").focus();
    } else if (event.key === "?" && !edit) $("help").click();
    else if ($("workspace").hidden || edit) return;
    else if (event.key === "Escape") {
      if (activeDock) document.querySelector(".dock:not([hidden]) [data-undock]").click();
      else if (!$("inspector").hidden) $("closeDetail").click();
    } else if (event.key === "/" && $("noSessions").hidden && !$("keyword").parentElement.hidden) {
      event.preventDefault();
      dock("");
      if (!$("inspector").hidden && matchMedia("(max-width: 820px)").matches) $("closeDetail").click();
      $("keyword").focus();
      $("keyword").select();
    } else if (activeDock !== "repeater" && ["ArrowUp", "ArrowDown"].includes(event.key) && page?.items.length &&
               !event.target.closest(".dock") && !$("workspace").classList.contains("expanded")) {
      event.preventDefault();
      jump(index < 0 ? 0 : index + (event.key === "ArrowDown" ? 1 : -1));
    }
  }

  function init() {
    for (const node of document.querySelectorAll("[data-icon]")) {
      node.prepend(icon(node.dataset.icon));
      if (node.title) node.setAttribute("aria-label", node.title);
    }
    setupGuide();
    setupNavigation();
    setupFilters();
    const scroll = $("rows").closest(".scroll");
    scroll.addEventListener("scroll", () => { if (scroll.scrollTop) liveList.stop(); });
    $("waterfall").onclick = () => {
      timeline = !timeline;
      drawTimeline();
    };
    $("prevRow").onclick = () => jump(index - 1);
    $("nextRow").onclick = () => jump(index + 1);
    $("closeDetail").onclick = () => {
      const back = $("rows").rows[index]?.querySelector("button");
      if ($("inspector").classList.contains("loading")) request?.abort();
      clearDetail();
      back?.focus({preventScroll: true});
      back?.scrollIntoView({block: "nearest"});
    };
    document.addEventListener("keydown", key);
  }

  return {init, configure, reset, setSessions, switchSession, preferredSource, filterState, closeFilters, pageCleared, showPage,
    clearInspector, startInspector, inspector, selection, analysis, hideAnalysis, dock};
})();
document.addEventListener("DOMContentLoaded", desk.init);
