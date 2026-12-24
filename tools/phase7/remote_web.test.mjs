// Exercise the shipped browser handlers without a phone or a live credential.
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

function tab(fetch) {
  const elements = new Map();
  const document = {
    querySelector() { return null; },
    querySelectorAll() { return []; },
    getElementById(id) {
      if (!elements.has(id)) elements.set(id, {
        textContent: "", value: "", files: [], options: [{}, {}],
        classList: {toggle() {}}, querySelectorAll() { return []; },
        replaceChildren() {}, scrollIntoView() {}, after() {}, add() {}
      });
      return elements.get(id);
    }
  };
  const context = vm.createContext({
    document, fetch, AbortController, Option: class {}, crypto, confirm: () => true,
    clearTimeout() {}, setTimeout() { throw Error("unexpected polling after disconnect"); },
    messageViews: {clearDetail() {}, unpin() {}}, extensions: {close() {}}
  });
  for (const script of ["app", "config", "capture", "mutations"]) {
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
    test(code + " clears the grant during " + action, async () => {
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
