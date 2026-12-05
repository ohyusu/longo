/** Installed Web acceptance. No mocked HTTP, WebSocket, App Protocol or browser state. */
import { appendFileSync, mkdirSync, readFileSync, writeFileSync, existsSync, readdirSync, linkSync, unlinkSync } from "node:fs";
import { join, isAbsolute } from "node:path";
import { pathToFileURL } from "node:url";
import { spawn, execFileSync, type ChildProcess } from "node:child_process";
import { createHash } from "node:crypto";
import assert from "node:assert/strict";

const [deploymentFile, playwrightEntry] = process.argv.slice(2);
const launcher = process.env.LONGO_WORKSPACE_APP_SERVER_LAUNCHER;
assert.ok(deploymentFile && playwrightEntry && isAbsolute(playwrightEntry) && launcher,
  "consume-browser.ts requires deployment, explicit Playwright entry and installed bin/longo");
process.umask(0o077);
const deployment = JSON.parse(readFileSync(deploymentFile, "utf8"));
const root = deployment.directory;
const out = join(root, "private", "browser");
mkdirSync(out, { mode: 0o700 });
const fixture = JSON.parse(readFileSync(join(root, "fixture-contract.json"), "utf8"));
const request = JSON.parse(readFileSync(join(root, "submit-request.json"), "utf8"));
const instruction = request.input.content.map((item: any) => item.text ?? "").join("\n");
const sha = (bytes: string | Buffer) => createHash("sha256").update(bytes).digest("hex");
const save = (name: string, value: unknown) => writeFileSync(join(out, name + ".json"), JSON.stringify(value, null, 2) + "\n", { flag: "wx", mode: 0o600 });
const git = (...args: string[]) => execFileSync("git", ["-C", join(root, "source"), ...args], { encoding: "utf8" }).trim();
const stable = (value: any): string => Array.isArray(value) ? "[" + value.map(stable).join(",") + "]"
  : value !== null && typeof value === "object" ? "{" + Object.keys(value).sort().map(key => JSON.stringify(key) + ":" + stable(value[key])).join(",") + "}" : JSON.stringify(value);
const delay = (ms = 100) => new Promise(resolve => setTimeout(resolve, ms));
async function until<T>(work: () => T | Promise<T>, label: string, timeout = 120_000): Promise<NonNullable<T>> {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { const value = await work(); if (value) return value as NonNullable<T>; await delay(); }
  throw new Error("Timed out: " + label);
}
const mutations = new Set(["session/create", "session/submit", "turn/cancel", "interaction/respond", "session/deliveryCommit", "session/deliveryReconcile"]);
const sent: any[] = [];
const replies = new Map<string, any>();
const errors: string[] = [];
const children: ChildProcess[] = [];
const webPids: number[] = [];
const webPorts: number[] = [];
const journal = join(out, "app-frames.jsonl");
let browser: any;
let context: any;
let page: any;
let primary: unknown;
let complete = false;
function track(target: any) {
  target.on("pageerror", (failure: Error) => errors.push(failure.message));
  target.on("websocket", (socket: any) => {
    for (const direction of ["framesent", "framereceived"]) socket.on(direction, ({ payload }: { payload: string | Buffer }) => {
      let payloads: unknown[];
      try {
        const envelope = JSON.parse(payload.toString());
        payloads = envelope.type === "app_frame" ? [envelope.payload]
          : envelope.type === "app_frames" && Array.isArray(envelope.payloads) ? envelope.payloads : [];
      } catch { return; } // The real client validates non-App transport envelopes.
      for (const value of payloads) {
        let frame: any;
        try { assert.equal(typeof value, "string"); frame = JSON.parse(value as string); assert.ok(frame && typeof frame === "object"); }
        catch { errors.push("APP_FRAME_OBSERVATION_INVALID"); continue; }
        try { appendFileSync(journal, JSON.stringify({ direction, at: new Date().toISOString(), frame }) + "\n"); }
        catch { errors.push("APP_FRAME_JOURNAL_WRITE_FAILED"); }
        if (direction === "framesent" && typeof frame.method === "string") sent.push(frame);
        if (direction === "framereceived" && typeof frame.id === "string") replies.set(frame.id, frame);
      }
    });
  });
}
async function exchange(method: string, action: () => Promise<unknown>) {
  const start = sent.length;
  await action();
  const frame = await until(() => sent.slice(start).find(item => item.method === method), "request " + method);
  const reply = await until(() => replies.get(frame.id), "reply " + method);
  assert.equal(reply.error, undefined, method + " returned an App Protocol error");
  return { frame, result: reply.result };
}
function accepted(value: any) {
  assert.equal(value.disposition, "ACCEPTED"); assert.equal(value.projectionFailure, "");
  return value.declaration.receipt;
}
function mutationCount() { return sent.filter(item => mutations.has(item.method)).length; }
function modelRequests() { return readdirSync(join(root, "model-transcript")).filter(name => /^request-[0-9]+\.json$/.test(name)).length; }
function sourceUnchanged() {
  assert.equal(git("status", "--porcelain"), "");
  const files = Object.fromEntries(Object.keys(fixture.originalFiles).map(name => [name, sha(readFileSync(join(root, "source", name)))]));
  assert.deepEqual(files, fixture.originalFiles);
  return { head: git("rev-parse", "HEAD"), files };
}
async function stopWeb(child: ChildProcess) {
  if (child.exitCode === null && child.signalCode === null) child.kill("SIGTERM");
  try { await until(() => child.exitCode !== null || child.signalCode !== null, "owned Web exit", 35_000); }
  catch (failure) { child.kill("SIGKILL"); await until(() => child.exitCode !== null || child.signalCode !== null, "owned Web kill", 10_000); throw failure; }
  assert.ok(child.exitCode === 0 || child.exitCode === 143 || child.signalCode === "SIGTERM", "Owned Web failed orderly shutdown");
}
async function openWeb() {
  const number = webPids.length;
  const child = spawn(launcher!, ["web", deployment.productConfiguration], { cwd: root,
    env: { ...process.env, JAVA_EXECUTABLE: deployment.java, LONGO_WORKER_HOME: deployment.workerHome }, stdio: ["ignore", "pipe", "pipe"] });
  children.push(child); assert.ok(child.pid); webPids.push(child.pid);
  let pending = ""; let startup: any;
  child.stdout!.on("data", (bytes: Buffer) => {
    appendFileSync(join(out, "web-" + number + ".stdout"), bytes);
    pending += bytes.toString();
    for (;;) { const end = pending.indexOf("\n"); if (end < 0) break; const line = pending.slice(0, end); pending = pending.slice(end + 1);
      try { const value = JSON.parse(line); if (value.protocolVersion === 1 && value.capability && value.pid === child.pid) startup = value; } catch { }
    }
  });
  child.stderr!.on("data", (bytes: Buffer) => appendFileSync(join(out, "web-" + number + ".stderr"), bytes));
  await until(() => { assert.equal(child.exitCode, null, "Installed Web exited before startup"); return startup; }, "installed Web startup", 90_000);
  webPorts.push(startup.port);
  context = await browser.newContext({ locale: "en-US", viewport: { width: 1440, height: 1100 } });
  page = await context.newPage(); track(page);
  await page.goto("http://127.0.0.1:" + startup.port + "/#token=" + startup.capability);
  await page.getByText("Managed session", { exact: true }).waitFor({ state: "visible", timeout: 60_000 });
  assert.equal(await page.locator("html").getAttribute("lang"), "en-US", "Managed bootstrap must mount the resolved locale");
  assert.equal(new URL(page.url()).hash, "", "Raw bootstrap capability must leave the rendered URL");
  return child;
}
const button = (name: string) => page.getByRole("button", { name, exact: true });
async function taskReference() {
  const details = page.locator("details").filter({ has: page.locator("summary", { hasText: "Save this task reference" }) }).first();
  if (await details.getAttribute("open") === null) await details.locator("summary").click();
  return JSON.parse(await details.locator("pre").innerText());
}
async function pendingReview(kind: string) {
  const item = await exchange("interaction/preparedView", () => button("Review original operation").click({ timeout: 120_000 }));
  const prepared = item.result.declaration;
  assert.equal(prepared.kind, kind);
  assert.equal(await page.getByRole("checkbox").isChecked(), false);
  assert.equal(await button("Approve this original operation").isEnabled(), false);
  return { ...item, prepared };
}
async function approve() {
  await page.getByRole("checkbox").check();
  const item = await exchange("interaction/respond", () => button("Approve this original operation").click());
  accepted(item.result); return item;
}
async function newTask() {
  const create = await exchange("session/create", () => button("New task").click()); accepted(create.result);
  await page.getByLabel("Next instruction", { exact: true }).fill(instruction);
  const submit = await exchange("session/submit", () => button("Submit instruction").click({ timeout: 150_000 })); accepted(submit.result);
  await page.getByRole("region", { name: "Current task", exact: true }).getByText("Turn: WAITING", { exact: true }).waitFor({ state: "visible", timeout: 120_000 });
  return { create, submit, reference: await taskReference() };
}
async function terminal(reason: string) {
  await page.getByRole("region", { name: "Current task", exact: true }).getByText("Turn: TERMINAL · " + reason, { exact: true }).waitFor({ state: "visible", timeout: 120_000 });
}
async function checkpoint(name: string, value: unknown) {
  save(name, value);
  const marker = join(root, "private", "browser-" + name + ".json"), temporary = marker + ".pending";
  writeFileSync(temporary, JSON.stringify({ stage: name, ready: true }) + "\n", { flag: "wx", mode: 0o600 });
  linkSync(temporary, marker); unlinkSync(temporary);
  const ack = join(root, "private", "browser-" + name + "-restarted.json");
  await until(() => existsSync(ack), "service restart after " + name, 150_000);
  const receipt = JSON.parse(readFileSync(ack, "utf8"));
  assert.equal(receipt.stage, name); assert.notEqual(receipt.previousPid, receipt.currentPid);
  return receipt;
}
function exactDelivery(value: any, intent: any, review: any) {
  assert.ok(["COMMITTED", "ALREADY_COMMITTED"].includes(value.outcome)); assert.equal(value.deliveryComplete, true);
  assert.equal(value.scope, intent.scope); assert.equal(value.sessionId, intent.sessionId); assert.equal(value.reviewRef, intent.reviewRef);
  assert.equal(value.targetHandoff.status, "CONFIRMED"); assert.equal(value.targetVerification.status, "PASSED");
  assert.equal(value.targetVerification.originalCommandDigest, review.verification.commandDigest);
  assert.equal(value.targetVerification.expectedWorkspaceDigest, value.targetVerification.observedWorkspaceDigest);
  assert.equal(value.receipt.length, 1); const receipt = value.receipt[0];
  assert.equal(receipt.operationId, intent.operationId); assert.equal(receipt.parentOid, intent.expectedHeadOid); assert.equal(receipt.treeOid, intent.expectedTreeOid);
  assert.equal(value.targetHandoff.observedHeadOid, receipt.commitOid); assert.equal(value.targetVerification.targetTreeOid, receipt.treeOid);
  assert.equal(git("rev-parse", "HEAD"), receipt.commitOid); assert.equal(git("rev-parse", "HEAD^{tree}"), receipt.treeOid);
  assert.equal(git("status", "--porcelain"), ""); assert.equal(readFileSync(join(root, "source/hello.txt"), "utf8"), fixture.expectedContent);
  assert.deepEqual(git("ls-files").split("\n").sort(), Object.keys(fixture.originalFiles).sort());
  for (const name of ["verify.sh", "README.md"]) assert.equal(sha(readFileSync(join(root, "source", name))), fixture.originalFiles[name]);
  assert.deepEqual(git("diff", "--name-only", receipt.parentOid, receipt.commitOid, "--").split("\n"), [fixture.onlyExpectedChangedFile]);
  return receipt;
}
try {
  const { chromium } = await import(pathToFileURL(playwrightEntry).href);
  browser = await chromium.launch({ headless: true });
  save("browser-environment", { version: browser.version(), executable: chromium.executablePath(), launcherSha256: sha(readFileSync(launcher!)) });
  let web = await openWeb();
  const cancelled = await newTask();
  const cancelPrepared = await pendingReview("WORKSPACE_MUTATION");
  await page.screenshot({ path: join(out, "01-cancel-pending.png"), fullPage: true });
  const beforeReload = mutationCount(); await page.reload();
  await button("Review original operation").waitFor({ state: "visible" });
  assert.equal(mutationCount(), beforeReload, "Reload must only observe original work");
  const cancellation = await exchange("turn/cancel", () => button("Request cancellation").click());
  const cancelReceipt = accepted(cancellation.result); await terminal("CANCELLED");
  const card = page.getByRole("region", { name: "Original commands", exact: true }).locator("article").filter({ hasText: "turn/cancel" });
  const repeatedCancel = await exchange("turn/cancel", () => card.getByRole("button", { name: "Retry exact original command", exact: true }).click());
  assert.equal(repeatedCancel.frame.params.commandKey, cancellation.frame.params.commandKey);
  const { retryOriginal: originalRetry, ...cancelOriginal } = cancellation.frame.params;
  const { retryOriginal: repeatedRetry, ...cancelRepeated } = repeatedCancel.frame.params;
  assert.equal(originalRetry, false); assert.equal(repeatedRetry, true); assert.deepEqual(cancelRepeated, cancelOriginal);
  assert.equal(repeatedCancel.frame.params.retryOriginal, true); assert.equal(stable(accepted(repeatedCancel.result)), stable(cancelReceipt));
  await terminal("CANCELLED");
  const cancelLookup = await until(async () => {
    const item = await exchange("session/command", () => card.getByRole("button", { name: "Look up original command", exact: true }).click());
    assert.equal(item.result.declaration.status, "FOUND");
    return item.result.declaration.commandView.control.application.state === "APPLIED" ? item : undefined;
  }, "original cancellation application APPLIED", 30_000);
  assert.equal(cancelLookup.result.declaration.commandView.control.application.state, "APPLIED");
  const cancelReview = await exchange("session/workspaceReview", () => button("Review workspace").click());
  assert.deepEqual(cancelReview.result.files, []); sourceUnchanged();
  save("cancel", { cancelled, prepared: cancelPrepared.prepared, cancellation, repeatedCancel, cancelLookup, workspace: cancelReview.result });
  await page.screenshot({ path: join(out, "02-cancelled.png"), fullPage: true });

  const original = await newTask(); const beforeCrash = await pendingReview("WORKSPACE_MUTATION");
  const waitingMutationCount = mutationCount(), waitingModelRequests = modelRequests();
  const waitingReceipt = await checkpoint("waiting", { original, prepared: beforeCrash.prepared, source: sourceUnchanged(), mutationCount: waitingMutationCount, modelRequests: waitingModelRequests });
  assert.equal(waitingReceipt.signal, "SIGKILL");
  await page.reload();
  const restored = await pendingReview("WORKSPACE_MUTATION");
  assert.equal(stable(restored.prepared), stable(beforeCrash.prepared), "Crash recovery must retain the original disclosed operation");
  assert.equal(stable(await taskReference()), stable(original.reference));
  assert.equal(mutationCount(), waitingMutationCount, "Waiting recovery must not resubmit or approve work");
  assert.equal(modelRequests(), waitingModelRequests, "Waiting recovery must not redispatch the original model step");
  sourceUnchanged(); await page.screenshot({ path: join(out, "03-original-wait-restored.png"), fullPage: true });
  const mutationApproval = await approve();
  const command = await pendingReview("WORKSPACE_COMMAND");
  assert.deepEqual(command.prepared.command.argv, ["/bin/sh", "verify.sh"]);
  const commandApproval = await approve(); await terminal("COMPLETED");
  await page.getByText("DEFAULT_ENTRY_COMPLETE", { exact: true }).waitFor({ state: "visible" });
  const reviewReply = await exchange("session/workspaceReview", () => button("Review workspace").click());
  const review = reviewReply.result; assert.equal(review.verification.status, "VERIFIED");
  assert.equal(review.verification.kind, fixture.verificationKind); assert.equal(review.verification.turnId, original.reference.ref.turnId);
  assert.deepEqual(review.files.map((item: any) => item.path), [fixture.onlyExpectedChangedFile]);
  assert.equal(review.files[0].baselineDigest, fixture.originalFiles[fixture.onlyExpectedChangedFile]);
  assert.equal(review.files[0].currentDigest, sha(fixture.expectedContent));
  const source = sourceUnchanged(); assert.equal(source.head, review.baseCommit);
  const preview = await exchange("session/deliveryPreview", () => button("Preview delivery").click()); assert.equal(preview.result.outcome, "READY");
  await page.getByLabel("Commit message", { exact: true }).fill("Complete original installed browser fixture");
  const delivered = await exchange("session/deliveryCommit", () => button("Commit reviewed changes").click());
  const deliveryReceipt = exactDelivery(delivered.result, delivered.frame.params, review);
  const deliveredReference = await taskReference(); assert.equal(deliveredReference.deliveryIntents.length, 1);
  assert.equal(stable(deliveredReference.deliveryIntents[0]), stable(delivered.frame.params));
  await page.getByText("Delivery complete", { exact: true }).waitFor({ state: "visible" });
  await page.screenshot({ path: join(out, "04-delivered.png"), fullPage: true });
  const afterDeliveryCount = mutationCount(), afterDeliveryModelRequests = modelRequests();
  const deliveryRestart = await checkpoint("delivered", { original, mutationApproval, commandApproval, review,
    delivered, deliveredReference, deliveryReceipt, mutationCount: afterDeliveryCount });
  assert.equal(deliveryRestart.signal, "SIGTERM");
  await page.reload(); await terminal("COMPLETED");
  assert.equal(mutationCount(), afterDeliveryCount, "Completed reload must not offer another command");
  // A second actual Web JVM gives a new origin. Only the exported task/delivery reference is imported.
  await context.close(); const oldWeb = web; web = await openWeb(); await stopWeb(oldWeb);
  assert.notEqual(webPorts[0], webPorts[1], "Acceptance requires a new service address");
  const beforeImport = mutationCount();
  await page.locator("summary").filter({ hasText: "Open an existing task reference" }).click();
  await page.getByLabel("Paste saved task reference (JSON)", { exact: true }).fill(JSON.stringify(deliveredReference));
  await button("Import and open original task").click(); await terminal("COMPLETED");
  assert.equal(mutationCount(), beforeImport, "Portable reference import must only read");
  const reconciled = await exchange("session/deliveryReconcile", () => button("Observe original delivery").click());
  assert.equal(reconciled.result.outcome, "ALREADY_COMMITTED");
  assert.equal(stable(exactDelivery(reconciled.result, delivered.frame.params, review)), stable(deliveryReceipt));
  assert.equal(stable(reconciled.result.targetHandoff), stable(delivered.result.targetHandoff));
  assert.equal(stable(reconciled.result.targetVerification), stable(delivered.result.targetVerification));
  assert.equal(git("rev-list", "--count", deliveryReceipt.parentOid + "..HEAD"), "1");
  assert.equal(modelRequests(), afterDeliveryModelRequests, "Completed recovery must not issue another model call");
  await page.screenshot({ path: join(out, "05-portable-reference.png"), fullPage: true });
  save("reconciled", { reconciled, webPids, webPorts });
  assert.deepEqual(errors, [], "Actual browser JavaScript errors");
  const distinct = (method: string) => new Set(sent.filter(item => item.method === method).map(item => item.params.commandKey)).size;
  assert.equal(distinct("session/create"), 2); assert.equal(distinct("session/submit"), 2);
  assert.equal(distinct("turn/cancel"), 1); assert.equal(distinct("interaction/respond"), 2);
  assert.equal(sent.filter(item => item.method === "turn/cancel").length, 2);
  assert.equal(sent.filter(item => item.method === "session/deliveryCommit").length, 1);
  save("result", { passed: true, browser: browser.version(), managedEntryLocale: "en-US", webPids, webPorts, cancelOriginalKeyReplayed: true,
    waitingSigkillOriginalViewRestored: true, readOnlyReconnect: true, approvals: ["WORKSPACE_MUTATION", "WORKSPACE_COMMAND"],
    outputVisible: "DEFAULT_ENTRY_COMPLETE", deliveryConfirmed: true, portableReferenceReadOnly: true, targetCommitCount: 1,
    distinctCommands: { create: 2, submit: 2, cancel: 1, respond: 2 }, javascriptErrors: errors,
    scope: "INTEGRATION_TEST_ONLY", productionQualificationClaim: false, modelQualityClaim: false });
  complete = true;
} catch (failure) {
  primary = failure;
  save("failure", { name: failure instanceof Error ? failure.name : "unknown", message: failure instanceof Error ? failure.message : String(failure), errors });
  if (page) {
    try { save("failure-page", { lang: await page.locator("html").getAttribute("lang"), body: await page.locator("body").innerText() }); } catch { }
    await page.screenshot({ path: join(out, "failure.png"), fullPage: true }).catch(() => {});
  }
  throw failure;
} finally {
  const cleanup: string[] = [];
  try { if (browser) await browser.close(); } catch (failure) { cleanup.push(String(failure)); }
  for (const child of children) if (child.exitCode === null && child.signalCode === null) {
    try { await stopWeb(child); } catch (failure) { cleanup.push(String(failure)); }
  }
  save("cleanup", { complete, web: children.map(child => ({ pid: child.pid, exitCode: child.exitCode, signal: child.signalCode })), failures: cleanup });
  if (!primary && cleanup.length) throw new Error("Owned browser/Web cleanup failed");
}