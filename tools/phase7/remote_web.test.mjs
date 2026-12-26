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
    messageViews: {clearDetail() {}, unpin() {}}
  });
  for (const script of ["app", "config", "capture", "extensions", "mutations", "tools", "workspace"]) {
    const path = new URL("../../engine/remote_web/" + script + ".js", import.meta.url);
    vm.runInContext(readFileSync(path, "utf8"), context, {filename: script + ".js"});
  }
  const run = code => vm.runInContext(code, context);
  run('token = "old"; page = {sessionId: "session"};');
  return run;
}

const failure = error => ({ok: false, json: async () => ({error})});
const success = body => ({ok: true, json: async () => body});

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
