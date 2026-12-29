// Exercise the shipped browser handlers without a phone or a live credential.
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

function tab(fetch, globals = {}) {
  const elements = new Map();
  function element() {
    return {
      textContent: "", value: "", files: [], options: [], children: [], dataset: {},
      setAttribute() {}, removeAttribute() {}, before() {}, querySelector: element, closest: element,
      get selectedOptions() { return this.options.length ? [this.options[0]] : [{text: ""}]; },
      classList: {toggle() {}}, querySelectorAll() { return []; },
      replaceChildren(...nodes) {
        this.options = [];
        this.children = nodes;
        this.value = this.textContent = "";
      },
      append(...nodes) { this.children.push(...nodes); },
      add(option) {
        if (!this.options.length) this.value = option.value;
        this.options.push(option);
      },
      reset() {}, scrollIntoView() {}, after() {}
    };
  }
  const document = {
    addEventListener() {},
    createElement: element,
    querySelector() { return null; },
    querySelectorAll() { return []; },
    getElementById(id) {
      if (!elements.has(id)) elements.set(id, element());
      return elements.get(id);
    }
  };
  document.getElementById("exportFormat").options = [{}, {}];
  const context = vm.createContext({
    ...globals, document, fetch, AbortController, crypto, TextEncoder, TextDecoder, atob, btoa, confirm: () => true,
    Option: class { constructor(text, value) { Object.assign(this, {text, value}); } },
    clearTimeout() {}, setTimeout() { throw Error("unexpected polling after disconnect"); },
    messageViews: {configure() {}, clearDetail() {}, unpin() {}}
  });
  for (const script of ["app", "config", "capture", "extensions", "mutations", "tools", "repeater", "workspace"]) {
    const path = new URL("../../engine/remote_web/" + script + ".js", import.meta.url);
    vm.runInContext(readFileSync(path, "utf8"), context, {filename: script + ".js"});
  }
  const run = code => vm.runInContext(code, context);
  run('token = "old"; page = {sessionId: "session"};');
  return run;
}

const failure = error => ({ok: false, json: async () => ({error})});
const success = body => ({ok: true, json: async () => body});

test("body limits display MiB while keeping KiB values for saved settings", () => {
  const run = tab();
  const options = run('$("appBody").options');
  assert.deepEqual(Array.from(options, option => [option.text, option.value]), [
    ["64 KiB", 64], ["256 KiB", 256], ["1 MiB", 1024], ["2 MiB", 2048],
    ["4 MiB", 4096], ["8 MiB", 8192], ["16 MiB", 16384], ["32 MiB", 32768], ["64 MiB", 65536]
  ]);
});

function repeaterTab(fetch) {
  const run = tab(fetch);
  run('repeater.configure({operations:["records_get","records_inspect","records_compare","records_analyze"],' +
    'detailFields:["url","headers","bodies"],queryFields:["targets"]});' +
    'page = {sessionId:"session",source:"workingSet",version:"list",items:["a","b"].map(recordId=>' +
    '({ref:{instanceId:"instance",sessionId:"session",recordId},atMs:1000,method:"GET"}))};' +
    'reference=page.items[0].ref; messageViews.compare=(...args)=>messageViews.args=args;');
  return run;
}

function repeaterRead(op, q) {
  if (op === "records_get") return success({...q, version:"snapshot", hasRequest:true, hasResponse:true, atMs:1000});
  if (op === "records_inspect") return success({...q, record:{ref:q.ref, message:q.direction === "request" ? "Request" : "Response"},
    fields:[{name:q.part, value:"<p>" + q.ref.recordId + "</p>"}]});
  throw Error("Unexpected operation " + op);
}

test("repeater reads two panes and follows same-session history without writing or using the list version", async () => {
  const calls = [];
  const run = repeaterTab(async (path, options) => {
    const op = path.slice(4), q = JSON.parse(options.body);
    calls.push([op, q]);
    if (op === "records_analyze") return success({instanceId:"instance",sessionId:q.sessionId,source:q.source,
      version:q.version,scanComplete:true,report:{relations:{replays:{ids:["a","b"],count:2}}}});
    return repeaterRead(op, q);
  });
  await run('$("openRepeater").onclick()');
  assert.equal(run('$("rpRequest").children[2].children[0].textContent'), "query");
  assert.equal(run('$("rpResponse").children[2].children[0].textContent'), "body");
  assert.equal(run('$("rpResponse").children[2].children[1].textContent'), "<p>a</p>");
  await run('$("rpHistory").onclick()');
  assert.equal(run('$("rpRun").options.length'), 2);
  await run('$("rpRun").value = "b"; $("rpRun").onchange()');
  assert.equal(run('$("rpResponse").children[2].children[1].textContent'), "<p>b</p>");
  run('page = null; $("rpCompare").onclick()');
  assert.equal(run("messageViews.args[0].recordId"), "a");
  assert.equal(run("messageViews.args[1].recordId"), "b");
  assert.equal(run("messageViews.args[2].version"), "snapshot");
  assert.deepEqual(calls.map(([op]) => op), ["records_get","records_inspect","records_inspect","records_analyze",
    "records_get","records_inspect","records_inspect"]);
  assert.ok(calls.every(([op, q]) => op === "records_get" || q.version === "snapshot"));
});

test("repeater aborts a superseded read, discards an old response and clears its DOM at disconnect", async () => {
  let finish;
  const run = repeaterTab((path, options) => {
    const q = JSON.parse(options.body);
    if (q.ref.recordId === "a") return new Promise(resolve => { finish = () => resolve(repeaterRead("records_get", q)); });
    return repeaterRead(path.slice(4), q);
  });
  const first = run('$("openRepeater").onclick()');
  await run('reference=page.items[1].ref; $("openRepeater").onclick()');
  finish();
  await first;
  assert.equal(run('$("rpTabs").children.length'), 2);
  assert.equal(run('$("rpRequest").children[2].children[1].textContent'), "<p>b</p>");
  run('disconnect("disconnected")');
  for (const id of ["rpRequest","rpResponse","rpTabs","rpRun","rpPick"])
    assert.equal(run('$("' + id + '").children.length'), 0);
  assert.equal(run('$("rpScope").textContent'), "");
});

test("a mismatched repeater record fails closed and a reduced grant hides unavailable controls", async () => {
  const calls = [];
  const run = repeaterTab((path, options) => {
    const op = path.slice(4), q = JSON.parse(options.body);
    calls.push(op);
    if (op === "records_inspect") q.ref.sessionId = "another";
    return repeaterRead(op, q);
  });
  run('repeater.configure({operations:["records_get","records_inspect"],detailFields:["url"]})');
  await run('$("openRepeater").onclick()');
  assert.deepEqual(calls, ["records_get", "records_inspect"]);
  assert.match(run('$("rpStatus").textContent'), /版本/);
  assert.equal(run('$("rpRequest").children.length'), 0);
  assert.equal(run('$("rpHistory").hidden'), true);
  assert.equal(run('$("rpCompare").hidden'), true);
  run('repeater.configure({operations:["records_get"],detailFields:[]})');
  assert.equal(run('$("repeaterNav").hidden'), true);
});

test("a changed pairing scope clears the repeater even before the next read", async () => {
  const run = repeaterTab((path, options) => repeaterRead(path.slice(4), JSON.parse(options.body)));
  await run('$("openRepeater").onclick()');
  assert.equal(run('$("rpTabs").children.length'), 1);
  run('repeater.configure({operations:["records_get","records_inspect"], detailFields:["url"]})');
  assert.equal(run('$("repeaterDesk").hidden'), true);
  assert.equal(run('$("rpTabs").children.length'), 0);
  assert.equal(run('$("rpResponse").children.length'), 0);
  assert.equal(run('$("rpRequest").children.length'), 0);
});

test("repeater pages the selected message version and closing the last tab clears the history", async () => {
  const calls = [];
  const run = repeaterTab((path, options) => {
    const op = path.slice(4), q = JSON.parse(options.body);
    if (op === "records_get")
      return success({...q, version:"snapshot", hasRequest:true, hasResponse:true, hasDelivered:true, atMs:1000});
    if (op === "records_inspect" && q.direction === "response" && q.actual) {
      calls.push(q);
      return success({...q, record:{ref:q.ref,message:"Delivered"}, nextCursor:q.cursor ? "" : "after",
        fields:[{name:"item",value:q.cursor ? "two" : "one"}]});
    }
    return repeaterRead(op, q);
  });
  await run('$("openRepeater").onclick()');
  await run('const versionMenu = $("rpResponse").children[0].children[1];' +
    'versionMenu.value="Delivered";versionMenu.onchange()');
  assert.equal(run('$("rpResponse").children[2].children[1].textContent'), "one");
  await run('$("rpResponse").children[3].children[2].onclick()');
  assert.equal(run('$("rpResponse").children[2].children[1].textContent'), "two");
  assert.deepEqual(calls.map(q => q.cursor), [undefined, "after"]);
  assert.ok(calls.every(q => q.version === "snapshot" && q.part === "body"));
  await run('$("rpTabs").children[0].children[1].onclick()');
  assert.equal(run('$("rpEmpty").hidden'), false);
  assert.equal(run('$("rpRun").options.length'), 0);
  for (const id of ["rpRequest", "rpResponse", "rpTabs"])
    assert.equal(run('$("' + id + '").children.length'), 0);
});

test("a newer repeater field read wins within the same response pane", async () => {
  let release;
  const run = repeaterTab((path, options) => {
    const op = path.slice(4), q = JSON.parse(options.body);
    if (op === "records_inspect" && q.part === "headers")
      return new Promise(resolve => { release = () => resolve(repeaterRead(op, q)); });
    return repeaterRead(op, q);
  });
  await run('$("openRepeater").onclick()');
  const older = run('const partMenu=$("rpResponse").children[0].children[2];' +
    'partMenu.value="headers";partMenu.onchange()');
  await run('partMenu.value="bytes";partMenu.onchange()');
  release();
  await older;
  assert.equal(run('$("rpResponse").children[2].children[0].textContent'), "bytes");
});

for (const code of ["device_identity_mismatch", "unauthorized"]) {
  for (const action of ['captureControls.refresh()', '$("reloadConfig").onclick()', '$("schemaLoad").onclick()']) {
    test(code + " clears the local connection during " + action, async () => {
      const run = tab(async () => failure(code));
      await run(action);
      assert.equal(run("token"), "");
      assert.equal(run("page"), null);
      assert.equal(run('$("workspace").hidden'), true);
      assert.equal(run('$("error").textContent'), run("messages." + code));
    });
  }
}

test("an old status response cannot tear down a new pairing", async () => {
  let finish;
  const run = tab(() => new Promise(resolve => { finish = resolve; }));
  const pending = run("captureControls.refresh()");
  run('captureControls.reset(false); token = "fresh"');
  finish(failure("device_identity_mismatch"));
  await pending;
  assert.equal(run("token"), "fresh");
});

test("a lost start response resumes by operation ID without a second start", async () => {
  const calls = [];
  const status = {mode: "off", workspaceVisible: true};
  const run = tab(async (path, options) => {
    const op = path.slice(4);
    calls.push([op, JSON.parse(options.body)]);
    if (op === "capture_start") return failure("device_unavailable");
    if (op === "operations_get") return success({action: "capture_start", state: "succeeded", status});
    return success(status);
  });
  await run('captureControls.refresh(["capture_start"])');
  await run('$("capture_start").onclick()');
  assert.equal(run("token"), "old");
  assert.equal(run("page"), null);
  await run('captureControls.refresh(["capture_start"])');
  assert.deepEqual(calls.map(([op]) => op), ["capture_status", "capture_start", "operations_get", "capture_status"]);
  assert.ok(calls[1][1].operationId);
  assert.deepEqual(calls[2][1], calls[1][1]);
});

test("background eligibility is independent of standby and missing eligibility fails closed", async () => {
  const status = {mode: "off", workspaceVisible: false, standby: false};
  const run = tab(async () => success(status));
  for (const [standby, required, disabled] of [
    [false, undefined, true], [false, false, false], [true, false, false], [true, true, true]
  ]) {
    Object.assign(status, {standby, startRequiresWorkspace: required});
    await run('captureControls.refresh(["capture_start"])');
    assert.equal(run('$("capture_start").disabled'), disabled);
  }
});

const submit = '$("toolForm").onsubmit({preventDefault(){}})';

test("a rule reply cannot follow a newly selected record", async () => {
  let reply, sent;
  const run = tab((path, {body}) => {
    assert.equal(path, "/v1/rules_preview");
    sent = JSON.parse(body);
    return new Promise(resolve => { reply = resolve; });
  });
  run(`page = {source:"closedHistory", version:"v1", sessionId:"session"};
    reference = {sessionId:"session", instanceId:"phone", recordId:"first"};
    analysisTools.configure({operations:["rules_preview"]});
    $("draftStage").value = "request";`);
  const waiting = run(submit);
  assert.equal(sent.version, "v1");
  assert.equal(sent.ref.recordId, "first");
  run('reference = {...reference, recordId:"second"}; analysisTools.selection()');
  reply(success({result: "match"}));
  await waiting;
  assert.equal(run('$("toolStatus").textContent'), "");
  assert.match(run('$("toolScope").textContent'), /second/);
  assert.equal(run('$("toolRun").disabled'), false);
});

test("edits and cancellation discard late script results, even after a new pairing", async () => {
  let reply;
  const run = tab(() => new Promise(resolve => { reply = resolve; }));
  run(`analysisTools.configure({operations:["scripts_check"]});
    $("draftScript").value = "return 1"; $("draftStage").value = "request"`);
  assert.equal(run('$("toolRun").hidden'), true);
  assert.equal(run('$("toolCheck").hidden'), false);
  let waiting = run('$("toolCheck").onclick()');
  run('$("draftScript").value = "if ("; $("toolForm").oninput({target:$("draftScript")})');
  reply(success({valid:true}));
  await waiting;
  assert.equal(run('$("toolStatus").textContent'), "");
  waiting = run('$("toolCheck").onclick()');
  run('$("toolCancel").onclick()');
  reply(failure("timeout"));
  await waiting;
  assert.equal(run('$("toolStatus").textContent'), "已取消");
  waiting = run('$("toolCheck").onclick()');
  run('disconnect(""); token = "new"; analysisTools.configure({operations:["plugin_actions"]})');
  reply(failure("unauthorized"));
  await waiting;
  assert.equal(run("token"), "new");
  assert.equal(run('$("toolKind").value'), "plugin_actions");
});

test("a new plugin revision invalidates the old action and pending report", async () => {
  let done;
  const run = tab(async path => {
    if (path === "/v1/plugin_actions") return success({version:"old", total:1, items:[
      {kind:"tools", title:"Inspect", operation:"plugin_tool", actionRef:"old-action"}
    ]});
    assert.equal(path, "/v1/plugin_tool");
    return new Promise(resolve => { done = resolve; });
  });
  await run(`analysisTools.configure({operations:["plugin_actions", "plugin_tool"], pluginRevision:"old"});
    $("toolKind").onchange()`);
  run('$("toolAction").value = "0"; $("toolAction").onchange()');
  assert.equal(run('$("toolRun").hidden'), false);
  const waiting = run(submit);
  run('analysisTools.configure({operations:["plugin_actions"], pluginRevision:"new"})');
  done(success({sections:[{title:"obsolete"}]}));
  await waiting;
  assert.equal(run('$("toolAction").options.length'), 0);
  assert.equal(run('$("toolOutput").children.length'), 0);
  assert.equal(run('$("toolRun").hidden'), true);
  assert.match(run('$("toolStatus").textContent'), /重新选择/);
});

test("a tag revision change interrupts a scan without expiring the other tools", async () => {
  let reply;
  const run = tab(() => new Promise(resolve => { reply = resolve; }));
  run(`const caps = {operations:["records_tags", "bytes_transform"], tagRevision:"before"};
    analysisTools.configure(caps); extensions.configure(caps); $("openExtensions").onclick()`);
  const waiting = run('$("extFirst").onclick()');
  run('extensions.checkTags("after")');
  reply(failure("unauthorized"));
  await waiting;
  assert.match(run('$("extStatus").textContent'), /重新扫描/);
  assert.equal(run('$("extRun").disabled'), false);
  assert.equal(run('$("toolPanel").hidden'), false);
  assert.equal(run("token"), "old");
});

test("the local handle leaves the address bar, survives refresh and is removed on revocation", () => {
  const state = new Map();
  const location = {hash: "#" + "A".repeat(26), pathname: "/"};
  let start;
  const globals = {
    window: {addEventListener(name, callback) { assert.equal(name, "DOMContentLoaded"); start = callback; }},
    history: {replaceState(_, __, path) { assert.equal(path, "/"); location.hash = ""; }},
    location,
    sessionStorage: {
      getItem: key => state.get(key), setItem: (key, value) => state.set(key, value),
      removeItem: key => state.delete(key)
    }
  };
  for (const reload of [false, true]) {
    const run = tab(assert.fail, globals);
    run('token = ""; $("pair").onclick = () => { generation++; }');
    start();
    assert.equal(location.hash, "");
    assert.equal(run("token"), "A".repeat(26));
    assert.equal(run("generation"), 1);
    if (reload) run("disconnect(messages.unauthorized)");
  }
  assert.equal(state.size, 0);
  location.hash = "#invalid";
  const run = tab(assert.fail, globals);
  start();
  assert.equal(location.hash, "");
  assert.equal(run("token"), "");
  assert.equal(run("generation"), 0);
});

test("switching sessions isolates tabs, focus, and late reads even for matching record IDs", async () => {
  let finish;
  const run = repeaterTab((path, options) => {
    const q = JSON.parse(options.body), op = path.slice(4);
    if (op === "records_get" && q.ref.sessionId === "session" && !finish)
      return new Promise(resolve => { finish = () => resolve(repeaterRead(op, q)); });
    return repeaterRead(op, q);
  });
  run(`
    function pick(id) {
      $("session").value = page.sessionId = id;
      page.items.forEach(row => row.ref.sessionId = id);
      return repeater.pageChanged();
    }
    $("session").value = "session";
  `);
  const first = run('$("openRepeater").onclick()');
  await run('pick("other")');
  assert.equal(run('$("rpTabs").children.length'), 0);
  assert.equal(run('$("rpRequest").children.length'), 0);
  await run('$("openRepeater").onclick()');
  finish();
  await first;
  assert.equal(run('$("rpTabs").children.length'), 1);
  assert.equal(run('$("rpTabs").children[0].children[0].title'), "other / a");
  await run('$("rpPick").value = "b"; $("rpAdd").onclick()');
  await run('pick("session")');
  assert.equal(run('$("rpTabs").children.length'), 1);
  assert.equal(run('$("rpTabs").children[0].children[0].title'), "session / a");
  await run('$("rpTabs").children[0].children[1].onclick()');
  assert.equal(run('$("rpTabs").children.length'), 0);
  await run('pick("other")');
  assert.equal(run('$("rpTabs").children.length'), 2);
  assert.equal(run('$("rpResponse").children[2].children[1].textContent'), "<p>b</p>");
  run('desk.setSessions([{sessionId:"session"}])');
  assert.equal(run('$("rpTabs").children.length'), 0);
  assert.equal(run('$("rpResponse").children.length'), 0);
});

test("each session retains its own filters only while connected and still listed", () => {
  const run = tab(() => { throw Error("unexpected request"); });
  run(`
    const labels = [{sessionId:"a"}, {sessionId:"b"}];
    const keyword = $("keyword"), flag = $("hideStatic");
    flag.type = "checkbox";
    $("filters").querySelectorAll = () => [keyword, flag];
    desk.setSessions(labels);
    desk.switchSession(labels[0]);
    keyword.value = "alpha";
    flag.checked = true;
    $("scopeRules").append({name:"first"});
    desk.switchSession(labels[1]);
  `);
  assert.equal(run('keyword.value'), "");
  assert.equal(run('flag.checked'), false);
  assert.equal(run('$("scopeRules").children.length'), 0);
  run('keyword.value="beta"; desk.switchSession(labels[0])');
  assert.equal(run('keyword.value'), "alpha");
  assert.equal(run('flag.checked'), true);
  assert.equal(run('$("scopeRules").children[0].name'), "first");
  run('desk.setSessions([labels[0]]); desk.setSessions(labels); desk.switchSession(labels[1])');
  assert.equal(run("keyword.value"), "");
  run('disconnect(""); desk.setSessions(labels); desk.switchSession(labels[0])');
  assert.equal(run('keyword.value'), "");
  assert.equal(run('$("scopeRules").children.length'), 0);
});

test("the session selector traverses the full list and preserves a selection on a later page", async () => {
  const cursors = [];
  const run = tab(async (path, {body}) => {
    assert.equal(path, "/v1/sessions_list");
    const {limit, cursor} = JSON.parse(body);
    assert.equal(limit, 80);
    cursors.push(cursor);
    return success(cursor ? {items: [{sessionId: "selected"}]} :
      {items: [{sessionId: "new"}], nextCursor: "more"});
  });
  run('$("session").value = "selected"; query = async () => {}; loadSessions()');
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(cursors, [undefined, "more"]);
  assert.equal(run('$("session").value'), "selected");
  assert.equal(run('$("session").options.length'), 2);
  assert.equal(run('$("query").disabled'), false);
});

test("live updates use a first page request and never replace a new selection", async () => {
  let reply, params;
  const run = tab((path, {body}) => {
    assert.equal(path, "/v1/records_list");
    params = JSON.parse(body);
    return new Promise(resolve => { reply = resolve; });
  });
  run(`
    let jobs = [];
    setTimeout = (fn, delay) => jobs.push({fn, delay});
    page = {sessionId: "session", source: "workingSet", version: "old", filter: {order: "newest"}};
    $("session").value = page.sessionId;
    $("source").value = page.source;
    $("first").disabled = true;
    liveList.status({running: true, mode: "debug", sessionId: page.sessionId});
  `);
  assert.equal(run('$("followLabel").hidden'), false);
  assert.equal(run("jobs.length"), 0);
  run('$("follow").checked = true; $("follow").onchange()');
  assert.equal(run("jobs[0].delay"), 3000);
  const waiting = run("jobs[0].fn()");
  assert.deepEqual(params, {sessionId: "session", source: "workingSet", filter: {order: "newest"}, limit: 40});
  run("desk.selection(1)");
  reply(success({version: "new", items: []}));
  await waiting;
  assert.equal(run("page.version"), "old");
  assert.equal(run('$("follow").checked'), false);
  assert.equal(run("jobs.length"), 1);
  run('page.source = "closedHistory"; liveList.sync()');
  assert.equal(run('$("followLabel").hidden'), true);
});

test("analysis separates matched outcomes from scan coverage and supports older phones", () => {
  const run = tab();
  run(`const analysisResult = {matched:5, unknownFailures:12, partialRecords:9,
    report:{http:4, failures:1, ranked:[], findings:0, latency:{count:3}, diagnosis:{},
            outcomes:{unknown:2, partialRecords:3, encryptedConnections:1}}};
    showReport(analysisResult);`);
  assert.equal(run('$("report").children[0].children[1].children[0].textContent'), "已确认异常");
  const note = run('$("report").children[1].textContent');
  assert.match(note, /2 条无法判断/);
  assert.match(note, /3 条内容不完整/);
  assert.match(note, /1 条为未解析/);
  run('delete analysisResult.report.outcomes; $("report").replaceChildren(); showReport(analysisResult)');
  assert.match(run('$("report").children[1].textContent'), /3 条计入分位数/);
});
