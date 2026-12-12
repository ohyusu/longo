import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { setImmediate as nextTurn } from "node:timers/promises";
import test from "node:test";
import vm from "node:vm";

// Execute the packaged IIFE unchanged. The small DOM/fetch adapters exercise its
// events and visible state; they do not implement recovery or emulate a browser.
// Run: node --test scripts/operations-response.test.mjs
const resources = new URL("../services/longo-service/src/main/resources/operations/", import.meta.url);
const source = readFileSync(new URL("operations.js", resources), "utf8");
const html = readFileSync(new URL("operations.html", resources), "utf8");
const digest = value => createHash("sha256").update(value).digest("hex");
console.log("OPERATIONS_RESPONSE_SOURCE " + JSON.stringify({
  nodeVersion: process.version, scriptSha256: digest(source), htmlSha256: digest(html),
  testSha256: digest(readFileSync(new URL(import.meta.url)))
}));

const RUN = "527995b0-870a-4f3b-905c-954c3ec5cf6d";
const OTHER_RUN = "827995b0-870a-4f3b-905c-954c3ec5cf6d";
const EFFECT = "047995b0-870a-4f3b-905c-954c3ec5cf6d";
const OTHER_EFFECT = "147995b0-870a-4f3b-905c-954c3ec5cf6d";
const CANARY = "original-private-tool-input";
const runView = (runId = RUN, status = "WAITING") => ({
  runId, status, control: "ACTIVE", hasUnsettledWork: true,
  createdAt: "2026-11-29T00:00:00Z", updatedAt: "2026-11-29T00:00:01Z"
});
const unresolved = (proofKind = "UNKNOWN") => ({ run: runView(), proofKind, resultSubmitted: false });
const submitted = (toolOutcome = "SUCCEEDED", status = "CANCELLED") => ({
  run: runView(RUN, status), proofKind: "OPERATION_RESULT", resultSubmitted: true, toolOutcome
});
const notAttempted = (code = "INVALID_REQUEST") => ({
  code, reconciliationOutcome: "NOT_ATTEMPTED", nextAction: "CORRECT_REQUEST_OR_AUTHORITY"
});
const response = (body, status = 200) => ({ body, status });

class Element {
  constructor(tagName, attributes = "") {
    this.tagName = tagName;
    this.hidden = /\bhidden\b/.test(attributes);
    this.disabled = /\bdisabled\b/.test(attributes);
    this.value = "";
    this.children = [];
    this.listeners = new Map();
    this.text = "";
  }
  get textContent() { return this.text + this.children.map(child => child.textContent).join(""); }
  set textContent(value) { this.text = value === null ? "" : String(value); this.children = []; }
  replaceChildren(...children) { this.text = ""; this.children = [...children]; }
  append(...children) { this.children.push(...children); }
  addEventListener(type, listener) {
    const listeners = this.listeners.get(type) || [];
    listeners.push(listener); this.listeners.set(type, listeners);
  }
  dispatch(type) {
    for (const listener of this.listeners.get(type) || []) listener({ preventDefault() {} });
  }
  requestSubmit() { this.dispatch("submit"); }
  focus() {}
}

function page(replies, readReplies = {}) {
  const elements = new Map();
  for (const match of html.matchAll(/<([a-z][a-z0-9]*)\b([^>]*\bid="([^"]+)"[^>]*)>/g)) {
    elements.set(match[3], new Element(match[1], match[2]));
  }
  const element = id => {
    assert.ok(elements.has(id), "The real HTML must define " + id);
    return elements.get(id);
  };
  const pending = [...replies], requests = [], observations = [], timers = new Map();
  const context = vm.createContext({
    URL, URLSearchParams, AbortController, TypeError,
    document: { baseURI: "https://operations.example.test/agent-operations/",
      getElementById: element, createElement: tag => new Element(tag) },
    location: { hash: "" }, history: { replaceState() {} },
    setTimeout(callback, delay) {
      const timer = setTimeout(callback, delay); timers.set(timer, { callback, delay }); return timer;
    },
    clearTimeout(timer) { clearTimeout(timer); timers.delete(timer); },
    async fetch(url, options) {
      const route = new URL(url).pathname;
      observations.push({ url: String(url), options, deadlineTimers: [...timers.keys()] });
      let reply;
      if (route.endsWith("/reconcile")) {
        requests.push({ route, method: options.method, body: options.body });
        assert.equal(options.method, "POST");
        assert.equal(options.headers["X-CFA-Operations"], "1");
        reply = pending.shift();
        assert.ok(reply, "Every reconciliation requires an explicit response vector");
      } else {
        const match = route.match(/\/v1\/runs\/([^/]+)(.*)$/);
        assert.ok(match, "Unexpected real-script route: " + route);
        const runId = match[1], effectId = runId === RUN ? EFFECT : OTHER_EFFECT;
        if (match[2] === "") reply = response(runView(runId));
        else if (match[2] === "/work") reply = response({ items: [{
          kind: "EFFECT", effectId, effectRef: Buffer.from(effectId).toString("base64url"),
          status: "UNKNOWN", reviewRequired: true, reviewRevision: runId === RUN ? "9" : "19"
        }] });
        else if (match[2] === "/timeline") reply = response({ runId, snapshotSequence: "1", items: [] });
        else if (match[2].endsWith("/inspection")) reply = response({ runId, input: CANARY });
        else assert.fail("Unexpected real-script route: " + route);
        reply = readReplies[match[2].split("/").at(-1)] || reply;
      }
      if (typeof reply === "function") reply = await reply(options);
      return { status: reply.status, ok: reply.status >= 200 && reply.status < 300,
        async json() {
          if (reply.bodyReadError) throw reply.bodyReadError;
          return JSON.parse(JSON.stringify(reply.body));
        } };
    }
  });
  vm.runInContext(source, context, { filename: "operations.js", timeout: 1000 });
  const idle = async () => {
    // Each actual api() observation owns a deadline until its finally block.
    // Wait for that semantic completion, not a fixed number of authenticate calls.
    for (let turn = 0; turn < 100; turn++) {
      await nextTurn();
      if (timers.size === 0) return;
    }
    assert.fail("The real UI did not finish its HTTP observations");
  };
  const findButton = node => node.tagName === "button" ? node
    : node.children.map(findButton).find(Boolean);
  return {
    element, requests, observations, idle,
    expireRequest() {
      assert.equal(timers.size, 1);
      const [{ callback, delay }] = [...timers.values()];
      assert.equal(delay, 30_000);
      callback();
    },
    async load(runId = RUN) {
      element("run-id").value = runId; element("lookup").dispatch("submit"); await idle();
      assert.equal(element("work-section").hidden, false);
    },
    choose() {
      const button = findButton(element("work"));
      assert.ok(button, "The actual work response must render a selection button");
      button.dispatch("click");
    },
    async inspect() { element("inspect").dispatch("click"); await idle(); },
    async submit() {
      element("reason").value = "Verify the original receipt";
      element("audit-context").value = "incident-original";
      element("reconcile").dispatch("submit"); await idle();
    },
    async retry() { element("retry").dispatch("click"); await idle(); },
    close() { for (const timer of timers.keys()) clearTimeout(timer); timers.clear(); }
  };
}

async function start(t, replies, readReplies) {
  const app = page(replies, readReplies);
  t.after(() => app.close());
  await app.load(); app.choose();
  return app;
}
function assertUnknown(app) {
  assert.equal(app.element("retry").hidden, false, "The original request must remain available");
  assert.equal(app.element("confirm").disabled, true, "Unknown outcome must block a replacement command");
  assert.equal(app.element("reason").disabled, true, "The original command body must stay frozen");
  assert.match(app.element("reconcile-result").textContent, /未确认/);
}
async function assertOriginalRetrySurvivesAnotherSelection(app) {
  const original = { ...app.requests[0] };
  await app.load(OTHER_RUN); app.choose();
  await app.submit();
  assert.equal(app.requests.length, 1, "Another selection must not overwrite the unresolved request");
  await app.retry();
  assert.equal(app.requests.length, 2);
  assert.deepEqual(app.requests[1], original, "Retry must use the original run, effect and complete request body");
  assert.equal(app.element("retry").hidden, true);
  assert.equal(app.element("reason").disabled, false);
}

const workAt = revision => response({ items: revision ? [{ kind: "EFFECT", effectId: EFFECT,
  effectRef: Buffer.from(EFFECT).toString("base64url"), status: "UNKNOWN", reviewRequired: true,
  reviewRevision: revision }] : [] });

for (const revision of [null, "10", "9"]) {
  test("Refresh rechecks a draft against work revision " + revision, async t => {
    const reads = {};
    const app = await start(t, [response(unresolved())], reads);
    app.element("reason").value = "Original draft";
    app.element("audit-context").value = "incident-draft";
    reads.work = workAt(revision);
    app.element("refresh").dispatch("click");
    app.element("reconcile").dispatch("submit");
    assert.equal(app.requests.length, 0);
    await app.idle();
    assert.equal(app.element("confirm").disabled, revision !== "9");
    if (revision !== "9") {
      app.element("reconcile").dispatch("submit");
      assert.equal(app.requests.length, 0);
      if (revision) app.choose();
    }
    assert.equal(app.element("reason").value, "Original draft");
    assert.equal(app.element("audit-context").value, "incident-draft");
    if (revision) {
      app.element("reconcile").dispatch("submit");
      await app.idle();
      assert.equal(app.requests.length, 1);
      assert.equal(JSON.parse(app.requests[0].body).expectedReviewRevision, revision);
    }
  });
}

test("Refreshing a changed record never replaces an unresolved command", async t => {
  const reads = {};
  const app = await start(t, [response(null), response(submitted())], reads);
  await app.submit();
  reads.work = workAt("10");
  app.element("refresh").dispatch("click"); await app.idle();
  assertUnknown(app);
  await app.retry();
  assert.deepEqual(app.requests[1], app.requests[0]);
  assert.equal(JSON.parse(app.requests[1].body).expectedReviewRevision, "9");
  assert.equal(app.element("confirm").disabled, true);
});

const malformedSuccess = [
  ["null", null],
  ["array", []],
  ["empty object", {}],
  ["missing resultSubmitted", { run: runView(), proofKind: "UNKNOWN" }],
  ["nonboolean resultSubmitted", { ...submitted(), resultSubmitted: "false" }],
  ["missing proofKind", { run: runView(), resultSubmitted: false }],
  ["unknown proofKind", { ...unresolved(), proofKind: "FUTURE_RESULT" }],
  ["missing run", { proofKind: "UNKNOWN", resultSubmitted: false }],
  ["wrong original run", { ...submitted(), run: runView(OTHER_RUN) }],
  ["missing run status", { ...submitted(), run: { runId: RUN } }],
  ["nonstring run status", { ...submitted(), run: runView(RUN, 7) }],
  ["non-native run status", { ...submitted(), run: runView(RUN, "COMPLETED") }],
  ["missing submitted outcome", { run: runView(), proofKind: "OPERATION_RESULT", resultSubmitted: true }],
  ["unknown submitted outcome", submitted("UNKNOWN")],
  ["native failure is not a Tool outcome", submitted("FAILED")],
  ["submitted without result proof", { ...submitted(), proofKind: "UNKNOWN" }],
  ["result proof marked unsubmitted", { ...unresolved(), proofKind: "OPERATION_RESULT" }],
  ["unsubmitted result carries an outcome", { ...unresolved(), toolOutcome: "SUCCEEDED" }]
];
for (const [name, body] of malformedSuccess) {
  test("HTTP 200 " + name + " preserves the original unknown request", async t => {
    const app = await start(t, [response(body), response(submitted())]);
    await app.submit(); assertUnknown(app);
    await assertOriginalRetrySurvivesAnotherSelection(app);
  });
}

const malformedErrors = [
  ["400 missing code and action", 400, { reconciliationOutcome: "NOT_ATTEMPTED" }],
  ["403 missing code and action", 403, { reconciliationOutcome: "NOT_ATTEMPTED" }],
  ["400 missing action", 400, { code: "INVALID_REQUEST", reconciliationOutcome: "NOT_ATTEMPTED" }],
  ["403 mismatched code", 403, notAttempted()],
  ["409 inconsistent outcome", 409, notAttempted("RECONCILIATION_NOT_CONFIRMED")],
  ["503 mismatched next action", 503, { ...notAttempted("OPERATIONS_UNAVAILABLE"),
    nextAction: "INSPECT_OR_RETRY_SAME_ORIGINAL_REQUEST" }]
];
for (const [name, status, body] of malformedErrors) {
  test("Malformed error " + name + " cannot establish non-admission", async t => {
    const app = await start(t, [response(body, status), response(submitted())]);
    await app.inspect();
    assert.match(app.element("inspection").textContent, new RegExp(CANARY));
    await app.submit(); assertUnknown(app);
    if (status === 403) {
      assert.equal(app.element("inspection").textContent, "");
      assert.equal(app.element("inspection").hidden, true);
      assert.equal(app.element("summary-section").hidden, true);
    }
    await assertOriginalRetrySurvivesAnotherSelection(app);
  });
}

test("Formal unresolved proof kinds remain usable on their first confirmed response", async t => {
  for (const kind of ["OPERATION_NOT_EXECUTED", "OPERATION_CONFLICT", "ATTEMPT_NOT_EXECUTED", "UNKNOWN", "UNVERIFIABLE"]) {
    const app = await start(t, [response(unresolved(kind))]);
    await app.submit();
    assert.equal(app.element("confirm").disabled, false, kind);
    assert.equal(app.element("reason").disabled, false, kind);
    assert.match(app.element("reconcile-result").textContent, /当前凭证不足以结清/);
    assert.equal(app.requests.length, 1);
  }
});
for (const [outcome, status] of [["SUCCEEDED", "SUCCEEDED"], ["KNOWN_FAILURE", "FAILED"], ["SUCCEEDED", "CANCELLED"]]) {
  test("Formal submitted " + outcome + " with Run " + status + " confirms the original request", async t => {
    const app = await start(t, [response(submitted(outcome, status))]);
    await app.submit();
    assert.equal(app.element("retry").hidden, true);
    assert.equal(app.element("confirm").disabled, false);
    assert.equal(app.element("reason").disabled, false);
    assert.match(app.element("reconcile-result").textContent, new RegExp("工具结果：" + outcome));
    assert.equal(app.requests.length, 1);
  });
}
for (const [status, code] of [[400, "INVALID_REQUEST"], [401, "AUTHENTICATION_REQUIRED"], [403, "ACCESS_DENIED"]]) {
  test("Formal first " + status + " NOT_ATTEMPTED permits a corrected request", async t => {
    const app = await start(t, [response(notAttempted(code), status)]);
    await app.submit();
    assert.equal(app.element("retry").hidden, true);
    assert.equal(app.element("reason").disabled, false);
    await app.load(OTHER_RUN); app.choose();
    assert.equal(app.element("confirm").disabled, false);
    assert.equal(app.requests.length, 1);
  });
}
for (const [name, later] of [
  ["unresolved proof", response(unresolved())],
  ["400 NOT_ATTEMPTED", response(notAttempted(), 400)],
  ["403 NOT_ATTEMPTED", response(notAttempted("ACCESS_DENIED"), 403)]
]) {
  test("A later " + name + " cannot erase earlier uncertainty", async t => {
    const app = await start(t, [response({}), later, response(submitted())]);
    await app.submit(); assertUnknown(app);
    const original = { ...app.requests[0] };
    await app.retry(); assertUnknown(app);
    assert.deepEqual(app.requests[1], original);
    await app.retry();
    assert.deepEqual(app.requests[2], original);
    assert.equal(app.element("retry").hidden, true);
  });
}

function disconnected() { throw new TypeError("Connection closed before a response"); }

function assertFrozenReplay(app) {
  const posts = app.observations.filter(item => new URL(item.url).pathname.endsWith("/reconcile"));
  assert.equal(posts.length, 2, "One user action may make at most one automatic replay");
  assert.equal(posts[0].url, posts[1].url);
  const url = new URL(posts[0].url);
  assert.equal(url.origin, "https://operations.example.test");
  assert.equal(url.pathname, "/agent-operations/v1/runs/" + RUN + "/tools/" + Buffer.from(EFFECT).toString("base64url") + "/reconcile");
  for (const { options } of posts) {
    assert.equal(options.method, "POST");
    assert.equal(options.credentials, "same-origin");
    assert.equal(options.redirect, "manual", "The browser must not forward this credentialed command to a redirect");
    assert.equal(options.mode, "same-origin");
    assert.equal(options.headers["X-CFA-Operations"], "1");
    assert.equal(options.headers["Content-Type"], "application/json");
  }
  assert.equal(posts[0].options.body, posts[1].options.body);
  assert.deepEqual(JSON.parse(posts[0].options.body), {
    expectedReviewRevision: "9", reason: "Verify the original receipt", auditContextId: "incident-original"
  });
  assert.equal(posts[0].options.signal, posts[1].options.signal, "Both sends must share one observation deadline");
  assert.equal(posts[0].deadlineTimers.length, 1);
  assert.equal(posts[1].deadlineTimers.length, 1);
  assert.equal(posts[0].deadlineTimers[0], posts[1].deadlineTimers[0], "A replay must not restart the 30-second timer");
}

test("A lost response replays only the original reconciliation despite repeated interactions", async t => {
  let rejectFirst, resolveSecond;
  const app = await start(t, [
    () => new Promise((_resolve, reject) => { rejectFirst = reject; }),
    () => new Promise(resolve => { resolveSecond = resolve; })
  ]);
  const submittedAction = app.submit();
  assert.equal(app.requests.length, 1);
  app.element("reconcile").dispatch("submit"); app.element("retry").dispatch("click");
  assert.equal(app.requests.length, 1);
  rejectFirst(new TypeError("Connection closed before a response"));
  await nextTurn();
  assertFrozenReplay(app);
  app.element("retry").dispatch("click"); app.element("reconcile").dispatch("submit");
  assert.equal(app.requests.length, 2);
  resolveSecond(response(submitted()));
  await submittedAction;
  assert.equal(app.element("retry").hidden, true);
  assert.match(app.element("reconcile-result").textContent, /工具结果：SUCCEEDED/);
});

test("Two disconnects preserve the original command for a subsequent deliberate replay", async t => {
  const app = await start(t, [disconnected, disconnected, response(submitted())]);
  await app.submit(); assertFrozenReplay(app); assertUnknown(app);
  const original = { ...app.requests[0] };
  await app.load(OTHER_RUN); app.choose(); await app.submit();
  assert.equal(app.requests.length, 2);
  await app.retry();
  assert.equal(app.requests.length, 3);
  assert.deepEqual(app.requests[2], original);
  assert.equal(app.element("retry").hidden, true);
});

test("A denial after a lost response hides private output and retains earlier uncertainty", async t => {
  const app = await start(t, [disconnected, response(notAttempted("ACCESS_DENIED"), 403)]);
  await app.inspect();
  assert.match(app.element("inspection").textContent, new RegExp(CANARY));
  await app.submit(); assertFrozenReplay(app); assertUnknown(app);
  assert.equal(app.element("inspection").hidden, true);
  assert.equal(app.element("inspection").textContent, "");
  assert.equal(app.element("summary-section").hidden, true);
});

test("An unresolved proof after a lost response cannot replace the prior uncertainty", async t => {
  const app = await start(t, [disconnected, response(unresolved())]);
  await app.submit(); assertFrozenReplay(app); assertUnknown(app);
});

test("A body read failure after response headers preserves manual retry without a second POST", async t => {
  const app = await start(t, [{ status: 200, bodyReadError: new TypeError("connection closed in body") }]);
  await app.submit(); assertUnknown(app);
  assert.equal(app.requests.length, 1);
});

test("An opaque redirect stays unknown without forwarding or retrying the command", async t => {
  const app = await start(t, [{ status: 0, bodyReadError: new SyntaxError("empty opaque body") }]);
  await app.submit(); assertUnknown(app);
  assert.equal(app.requests.length, 1);
  const post = app.observations.find(item => new URL(item.url).pathname.endsWith("/reconcile"));
  assert.equal(post.options.redirect, "manual");
});

test("An expired observation budget cannot open a new automatic POST", async t => {
  const app = await start(t, [({ signal }) => new Promise((_resolve, reject) => {
    signal.addEventListener("abort", () => reject(new TypeError("transport closed on abort")), { once: true });
  })]);
  const work = app.submit(); app.expireRequest(); await work;
  assertUnknown(app); assert.equal(app.requests.length, 1);
});

test("A network failure during inspection is not automatically replayed", async t => {
  const app = await start(t, [], { inspection: disconnected });
  await app.inspect();
  const reads = app.observations.filter(item => new URL(item.url).pathname.endsWith("/inspection"));
  assert.equal(reads.length, 1);
  assert.equal(reads[0].options.method, "GET");
  assert.equal(app.requests.length, 0);
});

test("The work-list POST has no automatic reconciliation replay budget", async t => {
  const app = page([], { work: disconnected });
  t.after(() => app.close());
  app.element("run-id").value = RUN;
  app.element("lookup").dispatch("submit");
  await app.idle();
  const work = app.observations.filter(item => new URL(item.url).pathname.endsWith("/work"));
  assert.equal(work.length, 1);
  assert.equal(work[0].options.method, "POST");
  assert.equal(app.requests.length, 0);
});
