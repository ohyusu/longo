import {
  MODEL,
  CURRENT_MODEL,
  API_KEY,
  SESSION_ID,
  BRANCH_SESSION_ID,
  PROFILE_BRANCH_SESSION_ID,
  HISTORICAL_BRANCH_SESSION_ID,
  MISSING_LINEAGE_SESSION_ID,
  INTERRUPTED_SESSION_ID,
  RECOVERY_SESSION_ID,
  DELIVERY_RECOVERY_SESSION_ID,
  LEASE_PROBE_SESSION_ID,
  FIRST_PROMPT,
  GENERATED_TITLE,
  FORKED_SNAPSHOT_TITLE,
  FIRST_FINAL,
  SECOND_PROMPT,
  SECOND_FINAL,
  THIRD_PROMPT,
  THIRD_FINAL,
  FOURTH_PROMPT,
  FOURTH_FINAL,
  SOURCE_PROMPT,
  SOURCE_FINAL,
  PROFILE_PROMPT,
  PROFILE_FINAL,
  HISTORICAL_PROMPT,
  HISTORICAL_FINAL,
  INTERRUPTED_PROMPT,
  RECOVERY_PROMPT,
  RECOVERY_FINAL,
  PARTIAL_DELIVERY_PROMPT,
  PARTIAL_DELIVERY_FINAL,
  DELIVERY_RECOVERY_PROMPT,
  DELIVERY_RECOVERY_FINAL,
  PRIVATE_TOOL_REASONING,
  PRIVATE_FINAL_REASONING,
  REPOSITORY_INSTRUCTION_MARKER,
  INITIAL_CALCULATOR,
  CALCULATOR_AFTER_FIRST_PATCH,
  BROKEN_MULTIPLY_METHOD,
  FIXED_MULTIPLY_METHOD,
  CALCULATOR_AFTER_SECOND_PATCH,
  SUBTRACT_METHOD,
  FINAL_CALCULATOR,
  INITIAL_CALCULATOR_TEST,
  CALCULATOR_TEST,
  CALCULATOR_TEST_AFTER_SECOND_PATCH,
  FINAL_CALCULATOR_TEST,
  TEST_AFTER_INTERRUPTED_RECOVERY,
  TEST_AFTER_DELIVERY_RECOVERY,
  MOVED_SOURCE,
  CREATED_SOURCE,
  OBSOLETE_SOURCE,
  INITIAL_DELIVERY_RECOVERY_SOURCE,
  FINAL_DELIVERY_RECOVERY_SOURCE,
  INITIAL_INTERRUPTED_RECOVERY_SOURCE,
  FINAL_INTERRUPTED_RECOVERY_SOURCE,
  SMOKE_POM,
} from "./distribution-smoke-scenario.js";
import {
  assertToolRoundTrip,
  assertToolResult,
  assertMessageSubsequence,
  record,
  boundedTail,
  lastProviderToolResults,
  type RecordedProviderRequest,
} from "./distribution-smoke-provider-evidence.js";
import {
  initializeGitWorkspace,
  readFilesRecursively,
  directoryDigest,
  currentSessionPackageDirectory,
  sha256,
} from "./distribution-smoke-workspace.js";
import {
  chmod,
  mkdir,
  mkdtemp,
  readFile,
  rm,
  stat,
  writeFile,
} from "node:fs/promises";

import { tmpdir } from "node:os";
import { isAbsolute, join } from "node:path";

import {
  AppRemoteError,
  LongoAppClient,
  plainPromptSubmission,
  spawnAppServer,
  type RuntimeCapabilities,
} from "@ohyusu/longo-app-client";

if (Bun.version !== "1.3.14") {
  throw new Error(
    `Product distribution evidence requires Bun 1.3.14; received ${Bun.version}`,
  );
}

const runtime = process.env.LONGO_BUNDLED_RUNTIME;
if (runtime === undefined || runtime.length === 0) {
  throw new Error("LONGO_BUNDLED_RUNTIME is required");
}

const hostJavaHome = process.env.JAVA_HOME;
if (hostJavaHome === undefined || hostJavaHome.length === 0) {
  throw new Error("Product distribution write evidence requires the build JDK JAVA_HOME");
}
const HOST_MAVEN = Bun.which("mvn");
const hostHome = process.env.HOME;
if (HOST_MAVEN === null || hostHome === undefined || hostHome.length === 0) {
  throw new Error("Product distribution write evidence requires Maven and HOME");
}
const HOST_MAVEN_REPOSITORY = process.env.LONGO_SMOKE_MAVEN_REPOSITORY ?? join(hostHome, ".m2", "repository");
if (!isAbsolute(HOST_MAVEN_REPOSITORY)) {
  throw new Error("The smoke Maven repository must be an absolute path");
}
if (!/^[A-Za-z0-9_./+@-]+$/.test(hostJavaHome)
    || !/^[A-Za-z0-9_./+@-]+$/.test(HOST_MAVEN)) {
  throw new Error("Product distribution build paths are not shell-wrapper safe");
}
const SMOKE_MAVEN_WRAPPER = `#!/bin/sh
JAVA_HOME=${hostJavaHome}
export JAVA_HOME
settings="$(dirname "$0")/../maven-settings.xml"
exec ${HOST_MAVEN} -s "$settings" -gs "$settings" "$@"
`;
const FIRST_PATCH_ARGUMENTS = JSON.stringify({
  files: [{
    path: "src/Calculator.java",
    expectedSha256: sha256(INITIAL_CALCULATOR),
    replacements: [{
      oldText: "return left - right;",
      newText: "return left + right;",
    }],
  }, {
    path: "test/CalculatorTest.java",
    expectedSha256: sha256(INITIAL_CALCULATOR_TEST),
    replacements: [{
      oldText: INITIAL_CALCULATOR_TEST,
      newText: CALCULATOR_TEST,
    }],
  }],
});
const SECOND_PATCH_ARGUMENTS = JSON.stringify({
  files: [{
    path: "src/Calculator.java",
    expectedSha256: sha256(CALCULATOR_AFTER_FIRST_PATCH),
    replacements: [{
      oldText: BROKEN_MULTIPLY_METHOD,
      newText: FIXED_MULTIPLY_METHOD,
    }],
  }, {
    path: "test/CalculatorTest.java",
    expectedSha256: sha256(CALCULATOR_TEST),
    replacements: [{
      oldText: `        System.out.println("calculator-add-ok");
    }
}`,
      newText: `        System.out.println("calculator-add-ok");
    }

    @Test
    void multiply() {
        assertEquals(6, Calculator.multiply(2, 3), "multiply");
        System.out.println("calculator-ok");
    }
}`,
    }],
  }],
});
const THIRD_PATCH_ARGUMENTS = JSON.stringify({
  files: [{
    path: "src/Calculator.java",
    expectedSha256: sha256(CALCULATOR_AFTER_SECOND_PATCH),
    replacements: [{
      oldText: "    public static int multiply",
      newText: `    ${SUBTRACT_METHOD}\n\n    public static int multiply`,
    }],
  }, {
    path: "test/CalculatorTest.java",
    expectedSha256: sha256(CALCULATOR_TEST_AFTER_SECOND_PATCH),
    replacements: [{
      oldText: "        System.out.println(\"calculator-ok\");",
      newText: `        assertEquals(5, Calculator.subtract(7, 2), "subtract");
        System.out.println("calculator-ok");`,
    }],
  }, {
    operation: "create",
    path: "src/generated/Created.java",
    expectedSha256: "absent",
    content: CREATED_SOURCE,
  }, {
    operation: "delete",
    path: "obsolete.txt",
    expectedSha256: sha256(OBSOLETE_SOURCE),
  }, {
    operation: "move",
    path: "MoveMe.java",
    destination: "src/generated/Moved.java",
    expectedSha256: sha256(MOVED_SOURCE),
  }],
});
const COMPILE_ARGUMENTS = JSON.stringify({
  argv: [
    "./mvnw",
    "-q",
    "-o",
    `-Dmaven.repo.local=${HOST_MAVEN_REPOSITORY}`,
    "test-compile",
  ],
});
const TEST_ARGUMENTS = JSON.stringify({
  argv: [
    "./mvnw",
    "-q",
    "-o",
    `-Dmaven.repo.local=${HOST_MAVEN_REPOSITORY}`,
    "test",
  ],
});
const DELIVERY_RECOVERY_PATCH_ARGUMENTS = JSON.stringify({
  files: [{
    path: "src/DeliveryRecovery.java",
    expectedSha256: sha256(INITIAL_DELIVERY_RECOVERY_SOURCE),
    replacements: [{
      oldText: "return 1",
      newText: "return 2",
    }],
  }, {
    path: "test/CalculatorTest.java",
    expectedSha256: sha256(TEST_AFTER_INTERRUPTED_RECOVERY),
    replacements: [{
      oldText: TEST_AFTER_INTERRUPTED_RECOVERY,
      newText: TEST_AFTER_DELIVERY_RECOVERY,
    }],
  }],
});
const INTERRUPTED_RECOVERY_PATCH_ARGUMENTS = JSON.stringify({
  files: [{
    path: "src/InterruptedRecovery.java",
    expectedSha256: sha256(INITIAL_INTERRUPTED_RECOVERY_SOURCE),
    replacements: [{
      oldText: "return 1",
      newText: "return 2",
    }],
  }, {
    path: "test/CalculatorTest.java",
    expectedSha256: sha256(FINAL_CALCULATOR_TEST),
    replacements: [{
      oldText: FINAL_CALCULATOR_TEST,
      newText: TEST_AFTER_INTERRUPTED_RECOVERY,
    }],
  }],
});
const APPROVAL_ARGUMENTS = new Map([
  ["call_product_patch_one", FIRST_PATCH_ARGUMENTS],
  ["call_product_compile_one", COMPILE_ARGUMENTS],
  ["call_product_test_one", TEST_ARGUMENTS],
  ["call_product_patch_two", SECOND_PATCH_ARGUMENTS],
  ["call_product_compile_two", COMPILE_ARGUMENTS],
  ["call_product_test_two", TEST_ARGUMENTS],
  ["call_product_patch_three", THIRD_PATCH_ARGUMENTS],
  ["call_product_compile_three", COMPILE_ARGUMENTS],
  ["call_product_test_three", TEST_ARGUMENTS],
  ["call_interrupted_recovery_patch", INTERRUPTED_RECOVERY_PATCH_ARGUMENTS],
  ["call_interrupted_recovery_verify", TEST_ARGUMENTS],
  ["call_delivery_recovery_patch", DELIVERY_RECOVERY_PATCH_ARGUMENTS],
  ["call_delivery_recovery_verify", TEST_ARGUMENTS],
]);
const recordedRequests: RecordedProviderRequest[] = [];
const recordedTitleRequests: RecordedProviderRequest[] = [];
const EXPECTED_TITLE_CALLS = 6;
const TITLE_INPUT_TOKENS = 17;
const TITLE_OUTPUT_TOKENS = 5;
let releaseFirstFinalProvider!: (response: Response) => void;
const firstFinalProviderResponse = new Promise<Response>((resolve) => {
  releaseFirstFinalProvider = resolve;
});
let observeInterruptedRequest!: () => void;
const interruptedRequestObserved = new Promise<void>((resolve) => {
  observeInterruptedRequest = resolve;
});
let releaseInterruptedProvider!: (response: Response) => void;
const interruptedProviderResponse = new Promise<Response>((resolve) => {
  releaseInterruptedProvider = resolve;
});
const provider = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  async fetch(request) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
      return new Response("unexpected endpoint", { status: 404 });
    }
    let body: unknown;
    try {
      body = await request.json();
    } catch {
      return new Response("request body was not JSON", { status: 400 });
    }
    const recorded = {
      authorization: request.headers.get("authorization") ?? "",
      contentType: request.headers.get("content-type") ?? "",
      method: request.method,
      path: url.pathname,
      body,
    };
    if (isTitleProviderRequest(body)) {
      recordedTitleRequests.push(recorded);
      const requestedModel = typeof (body as Record<string, unknown>).model === "string"
        ? String((body as Record<string, unknown>).model)
        : MODEL;
      return providerTitleResponse(recordedTitleRequests.length, requestedModel);
    }
    if (recordedRequests.length >= 25) {
      return new Response("unexpected extra task Provider request", { status: 409 });
    }
    const requestIndex = recordedRequests.push(recorded);
    if (requestIndex === 2) return firstFinalProviderResponse;
    if (requestIndex === 19) {
      observeInterruptedRequest();
      return interruptedProviderResponse;
    }
    return providerResponse(requestIndex);
  },
});

const smokeRoot = await mkdtemp(
  join(tmpdir(), "longo-product-distribution-smoke-"),
);
const jvmHomeQuote = smokeRoot.includes('"') ? "'" : '"';
if (smokeRoot.includes(jvmHomeQuote) || /[\u0000-\u001f\u007f]/u.test(smokeRoot)) {
  throw new Error("The temporary JVM home contains unsupported quotation marks or control characters");
}
const workspace = join(smokeRoot, "workspace");
const sessionDirectory = join(smokeRoot, "sessions");
const taskBriefCases = [
  {
    sessionId: "brief\nline\tidentity",
    objective: "Preserve internal identity characters.",
  },
  {
    sessionId: "\u00a0brief-boundary\u00a0",
    objective: "Preserve the exact NBSP boundary identity.",
  },
] as const;
await mkdir(workspace);
await writeFile(join(smokeRoot, "maven-settings.xml"), '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"/>\n', { mode: 0o600 });
await writeFile(join(workspace, "README.md"), "# Product distribution smoke\n");
await writeFile(join(workspace, ".gitignore"), "ignored-noise/\n");
await writeFile(
  join(workspace, "AGENTS.md"),
  `Use ${REPOSITORY_INSTRUCTION_MARKER} as project guidance.\n`,
);
await mkdir(join(workspace, "src"));
await mkdir(join(workspace, "test"));
await mkdir(join(workspace, "ignored-noise"));
await writeFile(
  join(workspace, "ignored-noise", "README.md"),
  "this ignored duplicate must not enter the model corpus\n",
);
await mkdir(join(workspace, "target", "classes"), { recursive: true });
await writeFile(join(workspace, "src", "Calculator.java"), INITIAL_CALCULATOR);
await writeFile(
  join(workspace, "src", "DeliveryRecovery.java"),
  INITIAL_DELIVERY_RECOVERY_SOURCE,
);
await writeFile(
  join(workspace, "src", "InterruptedRecovery.java"),
  INITIAL_INTERRUPTED_RECOVERY_SOURCE,
);
await writeFile(
  join(workspace, "test", "CalculatorTest.java"),
  INITIAL_CALCULATOR_TEST,
);
await writeFile(join(workspace, "MoveMe.java"), MOVED_SOURCE);
await writeFile(join(workspace, "obsolete.txt"), OBSOLETE_SOURCE);
await writeFile(join(workspace, "pom.xml"), SMOKE_POM);
await writeFile(join(workspace, "mvnw"), SMOKE_MAVEN_WRAPPER);
await chmod(join(workspace, "mvnw"), 0o755);
initializeGitWorkspace(workspace);

let runtimeDiagnostics = "";
let approvalObservationFailure: unknown;
const clients: LongoAppClient[] = [];
try {
  const first = createClient("first");
  const firstInitialized = await first.initialize();
  assertSessionCapability(firstInitialized.result.capabilities);
  for (const fixture of taskBriefCases) {
    const empty = await first.readTaskBrief({ sessionId: fixture.sessionId });
    assertTaskBriefIdentity(empty, fixture.sessionId, 0, "");
    const created = await first.updateTaskBrief({
      sessionId: fixture.sessionId,
      expectedRevision: 0,
      objective: fixture.objective,
      successCriteria: [],
      constraints: [],
    });
    if (!created.applied) {
      throw new Error("Fresh Product task brief was not applied");
    }
    assertTaskBriefIdentity(created.brief, fixture.sessionId, 1, fixture.objective);
  }
  const initiallyListed = await first.listSessions({ limit: 100, archived: false, cursor: "" });
  if (initiallyListed.sessions.length !== 0) {
    throw new Error("Fresh Product Host session directory was not empty");
  }
  const permissions = (await stat(sessionDirectory)).mode & 0o777;
  if (permissions !== 0o700) {
    throw new Error(
      `Product session directory permissions were ${permissions.toString(8)}; expected 700`,
    );
  }
  const firstStarted = await first.startRun({
    prompt: plainPromptSubmission(FIRST_PROMPT),
    inputId: "msg_product_first",
    sessionId: SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-provider-roundtrip" },
  });
  // Terminal usage is a snapshot. Hold this fixture's final task response
  // until its independent title is persisted, then verify settled usage.
  await awaitGeneratedTitle(first, SESSION_ID, 1);
  releaseFirstFinalProvider(providerResponse(2));
  const firstTerminal = await first.waitForTerminal(firstStarted.runId);
  assertTerminal(firstTerminal, FIRST_FINAL, "36", "9", {
    inputTokens: String(TITLE_INPUT_TOKENS),
    outputTokens: String(TITLE_OUTPUT_TOKENS),
  });
  const firstDiff = await first.readWorkspaceDiff({
    runId: firstStarted.runId,
    cursor: 0,
    maxEntries: firstInitialized.result.capabilities.maxDiffEntries,
  });
  if (firstDiff.totalEntries !== 0
    || firstDiff.entries.length !== 0
    || firstDiff.nextCursor !== -1
    || firstDiff.truncated) {
    throw new Error(
      `Read-only packaged turn returned inconsistent changed-path evidence: ${JSON.stringify(firstDiff)}`,
    );
  }
  await shutdown(first);

  const second = createClient("second", {
    model: CURRENT_MODEL,
    reasoningEffort: "high",
    maxOutputTokens: "512",
  });
  const secondInitialized = await second.initialize();
  assertSessionCapability(secondInitialized.result.capabilities);
  for (const fixture of taskBriefCases) {
    const restored = await second.readTaskBrief({ sessionId: fixture.sessionId });
    assertTaskBriefIdentity(restored, fixture.sessionId, 1, fixture.objective);
  }
  const updatedTaskBrief = taskBriefCases[0];
  const unchangedTaskBrief = taskBriefCases[1];
  const updatedObjective = `${updatedTaskBrief.objective} After cold restore.`;
  const updated = await second.updateTaskBrief({
    sessionId: updatedTaskBrief.sessionId,
    expectedRevision: 1,
    objective: updatedObjective,
    successCriteria: [],
    constraints: [],
  });
  if (!updated.applied) {
    throw new Error("Cold-restored Product task brief was not updated");
  }
  assertTaskBriefIdentity(updated.brief, updatedTaskBrief.sessionId, 2, updatedObjective);
  const unchanged = await second.readTaskBrief({ sessionId: unchangedTaskBrief.sessionId });
  assertTaskBriefIdentity(unchanged, unchangedTaskBrief.sessionId, 1, unchangedTaskBrief.objective);
  const writeApprovals = observeSessionApprovals(second);
  const afterFirst = await second.listSessions({ limit: 100, archived: false, cursor: "" });
  assertRootSession(afterFirst.sessions, 4);
  const sourcePackage = await currentSessionPackageDirectory(
    sessionDirectory,
    SESSION_ID,
  );
  const sourceDigestBeforeFork = await directoryDigest(sourcePackage);
  const fork = await second.forkSession({
    sourceSessionId: SESSION_ID,
    targetSessionId: BRANCH_SESSION_ID,
    sourceVersion: -1,
    modelProfile: "INHERIT",
  });
  if (fork.sourceVersion !== 4) {
    throw new Error(`Packaged fork copied an unexpected version: ${JSON.stringify(fork)}`);
  }
  const sourceDigestAfterFork = await directoryDigest(sourcePackage);
  if (sourceDigestAfterFork !== sourceDigestBeforeFork) {
    throw new Error("Packaged fork changed the source session package");
  }
  const afterFork = await second.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(afterFork.sessions, 2, "after fork");
  assertRootSession(afterFork.sessions, 4);
  assertForkedSession(afterFork.sessions, 4, FORKED_SNAPSHOT_TITLE);
  const secondStarted = await second.startRun({
    prompt: plainPromptSubmission(SECOND_PROMPT),
    inputId: "msg_product_second",
    sessionId: BRANCH_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-provider-resume" },
  });
  const secondTerminal = await second.waitForTerminal(secondStarted.runId);
  await writeApprovals.settle();
  assertCompletedTerminal(secondTerminal, SECOND_FINAL, "90", "25", 2);
  await awaitGeneratedTitle(second, BRANCH_SESSION_ID, 2);
  const secondDiff = await second.readWorkspaceDiff({
    runId: secondStarted.runId,
    cursor: 0,
    maxEntries: secondInitialized.result.capabilities.maxDiffEntries,
  });
  assertExactChangedPaths(secondDiff, [{
    path: "src/Calculator.java",
    digest: sha256(CALCULATOR_AFTER_FIRST_PATCH),
  }, {
    path: "test/CalculatorTest.java",
    digest: sha256(CALCULATOR_TEST),
  }]);
  if (JSON.stringify(writeApprovals.manualTools) !== JSON.stringify([
    "apply_patch",
    "run_command",
    "run_command",
  ]) || writeApprovals.automaticTools.length !== 0) {
    throw new Error(
      `First packaged write task produced incorrect approval evidence: ${JSON.stringify(writeApprovals)}`,
    );
  }
  const thirdStarted = await second.startRun({
    prompt: plainPromptSubmission(THIRD_PROMPT),
    inputId: "msg_product_third",
    sessionId: BRANCH_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-same-process-repeated" },
  });
  const thirdTerminal = await second.waitForTerminal(thirdStarted.runId);
  await writeApprovals.settle();
  assertCompletedTerminal(thirdTerminal, THIRD_FINAL, "90", "24", 2);
  const thirdDiff = await second.readWorkspaceDiff({
    runId: thirdStarted.runId,
    cursor: 0,
    maxEntries: secondInitialized.result.capabilities.maxDiffEntries,
  });
  assertExactChangedPaths(thirdDiff, [{
    path: "src/Calculator.java",
    digest: sha256(CALCULATOR_AFTER_SECOND_PATCH),
  }, {
    path: "test/CalculatorTest.java",
    digest: sha256(CALCULATOR_TEST_AFTER_SECOND_PATCH),
  }]);
  if (JSON.stringify(writeApprovals.manualTools) !== JSON.stringify([
    "apply_patch",
    "run_command",
    "run_command",
  ]) || JSON.stringify(writeApprovals.automaticTools) !== JSON.stringify([
    "apply_patch",
    "run_command",
    "run_command",
  ])) {
    throw new Error(
      `Fresh packaged write task did not reuse exact project grants: ${JSON.stringify(writeApprovals)}`,
    );
  }
  if (writeApprovals.scopeFor("call_product_patch_one")
        !== writeApprovals.scopeFor("call_product_patch_two")
      || writeApprovals.scopeFor("call_product_compile_one")
        !== writeApprovals.scopeFor("call_product_compile_two")
      || writeApprovals.scopeFor("call_product_patch_one")
        === writeApprovals.scopeFor("call_product_compile_one")) {
    throw new Error("Packaged write grants did not retain exact Tool/exact-call scope identity");
  }
  const activeGrants = await second.listApprovalGrants({
    sessionId: BRANCH_SESSION_ID,
  });
  if (activeGrants.grants.length !== 3
      || activeGrants.grants.filter((grant) => grant.kind === "TOOL").length !== 1
      || activeGrants.grants.filter((grant) => grant.kind === "EXACT_CALL").length !== 2
      || activeGrants.grants.filter((grant) => grant.lifetime === "PROJECT").length !== 2
      || activeGrants.grants.filter(
        (grant) => grant.lifetime === "RUNTIME_SESSION",
      ).length !== 1
      || activeGrants.grants.some(
        (grant) => grant.actor !== "gate:product-distribution-write",
      )) {
    throw new Error(
      `Packaged mixed project/Session grant inventory was incorrect: ${JSON.stringify(activeGrants)}`,
    );
  }
  const projectPatchScope = writeApprovals.scopeFor("call_product_patch_one");
  const projectCompileScope = writeApprovals.scopeFor("call_product_compile_one");
  writeApprovals.dispose();
  if (await readFile(join(workspace, "src", "Calculator.java"), "utf8")
      !== CALCULATOR_AFTER_SECOND_PATCH) {
    throw new Error("Packaged write tasks did not produce the exact reviewed source");
  }
  await shutdown(second);

  const third = createClient("third");
  const thirdInitialized = await third.initialize();
  assertSessionCapability(thirdInitialized.result.capabilities);
  const crossProcessApprovals = observeSessionApprovals(third);
  const restoredProjectGrants = await third.listApprovalGrants({
    sessionId: BRANCH_SESSION_ID,
  });
  if (restoredProjectGrants.grants.length !== 2
      || restoredProjectGrants.grants.some(
        (grant) => grant.lifetime !== "PROJECT",
      )
      || !restoredProjectGrants.grants.some(
        (grant) => grant.scopeId === projectPatchScope && grant.kind === "TOOL",
      )
      || !restoredProjectGrants.grants.some((grant) =>
        grant.scopeId === projectCompileScope && grant.kind === "EXACT_CALL")) {
    throw new Error(
      `Fresh Runtime did not restore only canonical-workspace project grants: ${JSON.stringify(restoredProjectGrants)}`,
    );
  }
  const fourthStarted = await third.startRun({
    prompt: plainPromptSubmission(FOURTH_PROMPT),
    inputId: "msg_product_fourth",
    sessionId: BRANCH_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-cross-process-project-grants" },
  });
  const fourthTerminal = await third.waitForTerminal(fourthStarted.runId);
  await crossProcessApprovals.settle();
  assertCompletedTerminal(fourthTerminal, FOURTH_FINAL, "86", "24", 6);
  const fourthDiff = await third.readWorkspaceDiff({
    runId: fourthStarted.runId,
    cursor: 0,
    maxEntries: thirdInitialized.result.capabilities.maxDiffEntries,
  });
  assertExactChangedPaths(fourthDiff, [{
    path: "MoveMe.java",
    digest: "absent",
  }, {
    path: "obsolete.txt",
    digest: "absent",
  }, {
    path: "src/Calculator.java",
    digest: sha256(FINAL_CALCULATOR),
  }, {
    path: "src/generated/Created.java",
    digest: sha256(CREATED_SOURCE),
  }, {
    path: "src/generated/Moved.java",
    digest: sha256(MOVED_SOURCE),
  }, {
    path: "test/CalculatorTest.java",
    digest: sha256(FINAL_CALCULATOR_TEST),
  }]);
  if (JSON.stringify(crossProcessApprovals.manualTools)
        !== JSON.stringify(["run_command"])
      || JSON.stringify(crossProcessApprovals.automaticTools)
        !== JSON.stringify(["apply_patch", "run_command"])
      || crossProcessApprovals.scopeFor("call_product_patch_three")
        !== projectPatchScope
      || crossProcessApprovals.scopeFor("call_product_compile_three")
        !== projectCompileScope) {
    throw new Error(
      `Fresh Runtime did not separate durable project and process-local Session grants: ${JSON.stringify(crossProcessApprovals)}`,
    );
  }
  const activeAfterRestart = await third.listApprovalGrants({
    sessionId: BRANCH_SESSION_ID,
  });
  if (activeAfterRestart.grants.length !== 3
      || activeAfterRestart.grants.filter(
        (grant) => grant.lifetime === "PROJECT",
      ).length !== 2
      || activeAfterRestart.grants.filter(
        (grant) => grant.lifetime === "RUNTIME_SESSION",
      ).length !== 1) {
    throw new Error(
      `Fresh Runtime grant inventory was incorrect after write execution: ${JSON.stringify(activeAfterRestart)}`,
    );
  }
  for (const grant of activeAfterRestart.grants) {
    const revoked = await third.revokeApprovalGrant({
      sessionId: BRANCH_SESSION_ID,
      scopeId: grant.scopeId,
    });
    if (!revoked.revoked || revoked.scopeId !== grant.scopeId) {
      throw new Error(`Packaged workspace permission was not revoked: ${JSON.stringify(revoked)}`);
    }
  }
  const afterRevocation = await third.listApprovalGrants({
    sessionId: BRANCH_SESSION_ID,
  });
  if (afterRevocation.grants.length !== 0) {
    throw new Error(
      `Packaged workspace permissions remained after exact revocation: ${JSON.stringify(afterRevocation)}`,
    );
  }
  crossProcessApprovals.dispose();
  if (await readFile(join(workspace, "src", "Calculator.java"), "utf8")
        !== FINAL_CALCULATOR
      || await readFile(join(workspace, "test", "CalculatorTest.java"), "utf8")
        !== FINAL_CALCULATOR_TEST
      || await readFile(join(workspace, "src", "generated", "Created.java"), "utf8")
        !== CREATED_SOURCE
      || await readFile(join(workspace, "src", "generated", "Moved.java"), "utf8")
        !== MOVED_SOURCE) {
    throw new Error("Cross-process project grants did not produce exact reviewed sources");
  }
  try {
    await stat(join(workspace, "MoveMe.java"));
    throw new Error("Structured move retained its source path");
  } catch (cause) {
    if (!(cause instanceof Error) || !("code" in cause) || cause.code !== "ENOENT") {
      throw cause;
    }
  }
  try {
    await stat(join(workspace, "obsolete.txt"));
    throw new Error("Structured delete retained its source path");
  } catch (cause) {
    if (!(cause instanceof Error) || !("code" in cause) || cause.code !== "ENOENT") {
      throw cause;
    }
  }
  const beforeSourceContinuation = await third.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(beforeSourceContinuation.sessions, 2, "before source continuation");
  assertRootSession(beforeSourceContinuation.sessions, 4);
  assertForkedSession(beforeSourceContinuation.sessions, 28, GENERATED_TITLE);
  const sourceStarted = await third.startRun({
    prompt: plainPromptSubmission(SOURCE_PROMPT),
    inputId: "msg_product_source",
    sessionId: SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-source-divergence" },
  });
  const sourceTerminal = await third.waitForTerminal(sourceStarted.runId);
  assertTerminal(sourceTerminal, SOURCE_FINAL, "18", "4");
  await shutdown(third);

  const fourth = createClient("fourth", {
    model: CURRENT_MODEL,
    reasoningEffort: "high",
    maxOutputTokens: "512",
  });
  const fourthInitialized = await fourth.initialize();
  assertSessionCapability(fourthInitialized.result.capabilities);
  const beforeProfileFork = await fourth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(
    beforeProfileFork.sessions,
    2,
    "before profile fork",
  );
  assertRootSession(beforeProfileFork.sessions, 6);
  assertForkedSession(beforeProfileFork.sessions, 28, GENERATED_TITLE);
  const sourceDigestBeforeProfileFork = await directoryDigest(sourcePackage);
  const profileFork = await fourth.forkSession({
    sourceSessionId: SESSION_ID,
    targetSessionId: PROFILE_BRANCH_SESSION_ID,
    sourceVersion: -1,
    modelProfile: "CURRENT",
  });
  if (profileFork.sourceVersion !== 6
      || profileFork.provider !== "deepseek"
      || profileFork.model !== CURRENT_MODEL
      || profileFork.reasoningEffort !== "high"
      || profileFork.maxOutputTokens !== 512) {
    throw new Error(
      `Packaged current-model-profile fork returned the wrong immutable profile: ${JSON.stringify(profileFork)}`,
    );
  }
  if (await directoryDigest(sourcePackage) !== sourceDigestBeforeProfileFork) {
    throw new Error("Current-profile fork changed the source session package");
  }
  const afterProfileFork = await fourth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(afterProfileFork.sessions, 3, "after profile fork");
  assertProfiledSession(afterProfileFork.sessions, 6, FORKED_SNAPSHOT_TITLE);
  const profileStarted = await fourth.startRun({
    prompt: plainPromptSubmission(PROFILE_PROMPT),
    inputId: "msg_product_profile",
    sessionId: PROFILE_BRANCH_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-current-model-profile-fork" },
  });
  const profileTerminal = await fourth.waitForTerminal(profileStarted.runId);
  assertTerminal(profileTerminal, PROFILE_FINAL, "15", "4");
  await awaitGeneratedTitle(fourth, PROFILE_BRANCH_SESSION_ID, 3);
  const sourceDigestBeforeHistoricalFork = await directoryDigest(sourcePackage);
  const historicalFork = await fourth.forkSession({
    sourceSessionId: SESSION_ID,
    targetSessionId: HISTORICAL_BRANCH_SESSION_ID,
    sourceVersion: 4,
    modelProfile: "INHERIT",
  });
  if (historicalFork.sourceVersion !== 4
      || historicalFork.provider !== "deepseek"
      || historicalFork.model !== MODEL
      || historicalFork.reasoningEffort !== "max"
      || historicalFork.maxOutputTokens !== 256) {
    throw new Error(
      `Packaged historical fork returned the wrong exact lineage: ${JSON.stringify(historicalFork)}`,
    );
  }
  if (await directoryDigest(sourcePackage) !== sourceDigestBeforeHistoricalFork) {
    throw new Error("Historical fork changed the source session package");
  }
  const afterHistoricalFork = await fourth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(afterHistoricalFork.sessions, 4, "after historical fork");
  assertHistoricalSession(afterHistoricalFork.sessions, 4, FORKED_SNAPSHOT_TITLE);
  const historicalStarted = await fourth.startRun({
    prompt: plainPromptSubmission(HISTORICAL_PROMPT),
    inputId: "msg_product_historical",
    sessionId: HISTORICAL_BRANCH_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-historical-fork" },
  });
  const historicalTerminal = await fourth.waitForTerminal(historicalStarted.runId);
  assertTerminal(historicalTerminal, HISTORICAL_FINAL, "14", "4");
  await awaitGeneratedTitle(fourth, HISTORICAL_BRANCH_SESSION_ID, 4);
  const fourSessionList = await fourth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(fourSessionList.sessions, 4, "four-session list");
  assertRootSession(fourSessionList.sessions, 6);
  assertForkedSession(fourSessionList.sessions, 28, GENERATED_TITLE);
  assertProfiledSession(fourSessionList.sessions, 8, GENERATED_TITLE);
  assertHistoricalSession(fourSessionList.sessions, 6, GENERATED_TITLE);
  const lineage = await fourth.sessionLineage({
    sessionId: HISTORICAL_BRANCH_SESSION_ID,
    limit: 512,
  });
  assertProductLineage(lineage);
  const missingLineage = await fourth.sessionLineage({
    sessionId: MISSING_LINEAGE_SESSION_ID,
    limit: 512,
  });
  if (missingLineage.found
      || missingLineage.selectedSessionId !== MISSING_LINEAGE_SESSION_ID
      || missingLineage.rootSessionId !== ""
      || missingLineage.totalSessions !== 0
      || missingLineage.truncated
      || missingLineage.sessions.length !== 0) {
    throw new Error(
      `Missing packaged lineage returned state: ${JSON.stringify(missingLineage)}`,
    );
  }
  const sourceTranscript = await fourth.readSessionTranscript({
    sessionId: SESSION_ID,
    snapshotVersion: -1,
    beforeSequence: 0,
    maxItems: 512,
  });
  assertVisibleTranscript(sourceTranscript, [
    FIRST_PROMPT,
    FIRST_FINAL,
    SOURCE_PROMPT,
    SOURCE_FINAL,
  ]);
  const branchTranscript = await fourth.readSessionTranscript({
    sessionId: BRANCH_SESSION_ID,
    snapshotVersion: -1,
    beforeSequence: 0,
    maxItems: 512,
  });
  assertVisibleTranscript(branchTranscript, [
    FIRST_PROMPT,
    FIRST_FINAL,
    SECOND_PROMPT,
    SECOND_FINAL,
    THIRD_PROMPT,
    THIRD_FINAL,
    FOURTH_PROMPT,
    FOURTH_FINAL,
  ]);
  const profileTranscript = await fourth.readSessionTranscript({
    sessionId: PROFILE_BRANCH_SESSION_ID,
    snapshotVersion: -1,
    beforeSequence: 0,
    maxItems: 512,
  });
  assertVisibleTranscript(profileTranscript, [
    FIRST_PROMPT,
    FIRST_FINAL,
    SOURCE_PROMPT,
    SOURCE_FINAL,
    PROFILE_PROMPT,
    PROFILE_FINAL,
  ]);
  const historicalTranscript = await fourth.readSessionTranscript({
    sessionId: HISTORICAL_BRANCH_SESSION_ID,
    snapshotVersion: -1,
    beforeSequence: 0,
    maxItems: 512,
  });
  assertVisibleTranscript(historicalTranscript, [
    FIRST_PROMPT,
    FIRST_FINAL,
    HISTORICAL_PROMPT,
    HISTORICAL_FINAL,
  ]);
  await shutdown(fourth);

  const fifth = createClient("interrupted");
  await fifth.initialize();
  const interruptedApprovals = observeSessionApprovals(fifth);
  const interruptedStarted = await fifth.startRun({
    prompt: plainPromptSubmission(INTERRUPTED_PROMPT),
    inputId: "msg_product_interrupted",
    sessionId: INTERRUPTED_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-interrupted-run" },
  });
  if (interruptedStarted.runId.length === 0) {
    throw new Error("Interrupted Product Host did not admit a run identity");
  }
  await interruptedRequestObserved;
  await interruptedApprovals.settle();
  if (await readFile(
    join(workspace, "src", "InterruptedRecovery.java"),
    "utf8",
  ) !== FINAL_INTERRUPTED_RECOVERY_SOURCE) {
    throw new Error(
      "Interrupted packaged task reached its next Provider turn before the reviewed patch was committed",
    );
  }
  const eagerRecoveryEvidence = await readFilesRecursively(join(
    sessionDirectory,
    "delivery-recovery-v1",
  ));
  if (!eagerRecoveryEvidence.some((content) =>
    content.includes(`\"sessionId\":\"${INTERRUPTED_SESSION_ID}\"`)
      && content.includes("src/InterruptedRecovery.java")
      && content.includes(sha256(FINAL_INTERRUPTED_RECOVERY_SOURCE)))) {
    throw new Error(
      "Committed interrupted write was not durably checkpointed before the next Provider turn",
    );
  }
  if (JSON.stringify(interruptedApprovals.manualTools)
      !== JSON.stringify(["apply_patch"])
      || interruptedApprovals.automaticTools.length !== 0) {
    throw new Error(
      `Interrupted write produced incorrect approval evidence: ${JSON.stringify(interruptedApprovals)}`,
    );
  }
  interruptedApprovals.dispose();

  const sixth = createClient("recovery");
  await sixth.initialize();
  let leaseRejected = false;
  try {
    await sixth.startRun({
      prompt: plainPromptSubmission("This task must be rejected while the workspace lease is held."),
      inputId: "msg_product_lease_probe",
      sessionId: LEASE_PROBE_SESSION_ID,
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: { gate: "product-distribution-workspace-lease" },
    });
  } catch (cause) {
    if (cause instanceof AppRemoteError
        && cause.reasonCode === "protocol.invalid-state"
        && cause.message.includes("Another Longo task is active")) {
      leaseRejected = true;
    } else {
      throw cause;
    }
  }
  if (!leaseRejected || recordedRequests.length !== 19) {
    throw new Error(
      "Concurrent Product Host was not rejected before Provider construction",
    );
  }
  const afterLeaseRejection = await sixth.listSessions({
    limit: 100,
    archived: false,
    cursor: "",
  });
  if (afterLeaseRejection.sessions.some(
    (session) => session.sessionId === LEASE_PROBE_SESSION_ID,
  )) {
    throw new Error("Rejected workspace-lease probe appeared in the task list");
  }

  // This fixture deliberately interrupts the main Provider stream, not title
  // generation. Observe the derived title before retiring its original Host.
  await awaitGeneratedTitle(fifth, INTERRUPTED_SESSION_ID, 5);
  await fifth.close();
  releaseInterruptedProvider(new Response(
    "interrupted host closed before Provider settlement",
    { status: 503 },
  ));

  const afterInterruption = await sixth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(afterInterruption.sessions, 5, "after interruption");
  assertIncompleteSession(
    afterInterruption.sessions,
    INTERRUPTED_SESSION_ID,
    3,
    "",
    0,
  );
  let blindContinuationRejected = false;
  try {
    await sixth.startRun({
      prompt: plainPromptSubmission("This direct client must not continue an incomplete Session."),
      inputId: "msg_product_blind_continuation",
      sessionId: INTERRUPTED_SESSION_ID,
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: { gate: "product-distribution-blind-continuation" },
    });
  } catch (cause) {
    if (cause instanceof AppRemoteError
        && cause.reasonCode === "protocol.invalid-state"
        && cause.message.includes("cannot be continued directly")) {
      blindContinuationRejected = true;
    } else {
      throw cause;
    }
  }
  if (!blindContinuationRejected || recordedRequests.length !== 19) {
    throw new Error(
      "Direct blind continuation was not rejected before Provider construction",
    );
  }
  const recoveryFork = await sixth.recoverSession({
    sourceSessionId: INTERRUPTED_SESSION_ID,
    targetSessionId: RECOVERY_SESSION_ID,
    modelProfile: "INHERIT",
  });
  if (recoveryFork.sourceVersion !== 3
      || recoveryFork.provider !== "deepseek"
      || recoveryFork.model !== MODEL
      || recoveryFork.reasoningEffort !== "max") {
    throw new Error(
      `Interrupted recovery fork was incorrect: ${JSON.stringify(recoveryFork)}`,
    );
  }
  const afterRecoveryFork = await sixth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(afterRecoveryFork.sessions, 5, "after recovery fork");
  assertIncompleteSession(
    afterRecoveryFork.sessions,
    RECOVERY_SESSION_ID,
    3,
    INTERRUPTED_SESSION_ID,
    3,
  );
  // Recovery continues the same logical task. The retained title must already
  // be visible without creating another auxiliary Provider request.
  await awaitGeneratedTitle(sixth, RECOVERY_SESSION_ID, 5);
  const interruptedRecoveryApprovals = observeSessionApprovals(sixth);
  const recoveryStarted = await sixth.startRun({
    prompt: plainPromptSubmission(RECOVERY_PROMPT),
    inputId: "msg_product_recovery",
    sessionId: RECOVERY_SESSION_ID,
    intent: "RECOVERY",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-explicit-recovery" },
  });
  const recoveryTerminal = await sixth.waitForTerminal(recoveryStarted.runId);
  await interruptedRecoveryApprovals.settle();
  assertCompletedTerminal(recoveryTerminal, RECOVERY_FINAL, "25", "7", 2);
  const interruptedRecoveryDiff = await sixth.readWorkspaceDiff({
    runId: recoveryStarted.runId,
    cursor: 0,
    maxEntries: 256,
  });
  assertExactChangedPaths(interruptedRecoveryDiff, [{
    path: "src/InterruptedRecovery.java",
    digest: sha256(FINAL_INTERRUPTED_RECOVERY_SOURCE),
  }, {
    path: "test/CalculatorTest.java",
    digest: sha256(TEST_AFTER_INTERRUPTED_RECOVERY),
  }]);
  if (JSON.stringify(interruptedRecoveryApprovals.manualTools)
      !== JSON.stringify(["run_command"])
      || interruptedRecoveryApprovals.automaticTools.length !== 0) {
    throw new Error(
      `Interrupted recovery produced incorrect approval evidence: ${JSON.stringify(interruptedRecoveryApprovals)}`,
    );
  }
  interruptedRecoveryApprovals.dispose();
  let finalList = await sixth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(finalList.sessions, 5, "final recovery list");
  assertCompletedRecoverySession(finalList.sessions);
  const recoveryLineage = await sixth.sessionLineage({
    sessionId: RECOVERY_SESSION_ID,
    limit: 512,
  });
  assertRecoveryLineage(recoveryLineage);
  const recoveryTranscript = await sixth.readSessionTranscript({
    sessionId: RECOVERY_SESSION_ID,
    snapshotVersion: -1,
    beforeSequence: 0,
    maxItems: 512,
  });
  assertVisibleTranscript(recoveryTranscript, [
    INTERRUPTED_PROMPT,
    RECOVERY_PROMPT,
    RECOVERY_FINAL,
  ]);
  await awaitGeneratedTitle(sixth, RECOVERY_SESSION_ID, 5);
  await shutdown(sixth);

  const seventh = createClient("partial-delivery");
  const seventhInitialized = await seventh.initialize();
  const partialApprovals = observeSessionApprovals(seventh);
  const partialStarted = await seventh.startRun({
    prompt: plainPromptSubmission(PARTIAL_DELIVERY_PROMPT),
    inputId: "msg_product_partial_delivery",
    sessionId: DELIVERY_RECOVERY_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-partial-delivery" },
  });
  const partialTerminal = await seventh.waitForTerminal(partialStarted.runId);
  await partialApprovals.settle();
  assertVerificationRequiredTerminal(
    partialTerminal,
    PARTIAL_DELIVERY_FINAL,
    "24",
    "7",
  );
  const partialDiff = await seventh.readWorkspaceDiff({
    runId: partialStarted.runId,
    cursor: 0,
    maxEntries: seventhInitialized.result.capabilities.maxDiffEntries,
  });
  assertExactChangedPaths(partialDiff, [{
    path: "src/DeliveryRecovery.java",
    digest: sha256(FINAL_DELIVERY_RECOVERY_SOURCE),
  }, {
    path: "test/CalculatorTest.java",
    digest: sha256(TEST_AFTER_DELIVERY_RECOVERY),
  }]);
  if (JSON.stringify(partialApprovals.manualTools)
      !== JSON.stringify(["apply_patch"])) {
    throw new Error(
      `Partial delivery produced incorrect approval evidence: ${JSON.stringify(partialApprovals)}`,
    );
  }
  partialApprovals.dispose();
  await awaitGeneratedTitle(seventh, DELIVERY_RECOVERY_SESSION_ID, EXPECTED_TITLE_CALLS);
  await shutdown(seventh);

  const eighth = createClient("delivery-continuation");
  const eighthInitialized = await eighth.initialize();
  const deliveryApprovals = observeSessionApprovals(eighth);
  const deliveryStarted = await eighth.startRun({
    prompt: plainPromptSubmission(DELIVERY_RECOVERY_PROMPT),
    inputId: "msg_product_delivery_continuation",
    sessionId: DELIVERY_RECOVERY_SESSION_ID,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: { gate: "product-distribution-delivery-continuation" },
  });
  const deliveryTerminal = await eighth.waitForTerminal(deliveryStarted.runId);
  await deliveryApprovals.settle();
  assertCompletedTerminal(
    deliveryTerminal,
    DELIVERY_RECOVERY_FINAL,
    "24",
    "7",
    2,
  );
  const deliveryDiff = await eighth.readWorkspaceDiff({
    runId: deliveryStarted.runId,
    cursor: 0,
    maxEntries: eighthInitialized.result.capabilities.maxDiffEntries,
  });
  assertExactChangedPaths(deliveryDiff, [{
    path: "src/DeliveryRecovery.java",
    digest: sha256(FINAL_DELIVERY_RECOVERY_SOURCE),
  }, {
    path: "test/CalculatorTest.java",
    digest: sha256(TEST_AFTER_DELIVERY_RECOVERY),
  }]);
  if (JSON.stringify(deliveryApprovals.manualTools)
      !== JSON.stringify(["run_command"])
      || deliveryApprovals.automaticTools.length !== 0) {
    throw new Error(
      `Delivery continuation produced incorrect approval evidence: ${JSON.stringify(deliveryApprovals)}`,
    );
  }
  deliveryApprovals.dispose();
  finalList = await eighth.listSessions({ limit: 100, archived: false, cursor: "" });
  assertExactSessionCount(finalList.sessions, 6, "delivery-continuation final list");
  const deliverySession = sessionById(
    finalList.sessions,
    DELIVERY_RECOVERY_SESSION_ID,
  );
  if (deliverySession.messageCount !== 8
      || deliverySession.completion !== "COMPLETED") {
    throw new Error(
      `Delivery-continuation Session facts were incorrect: ${JSON.stringify(deliverySession)}`,
    );
  }
  const deliveryTranscript = await eighth.readSessionTranscript({
    sessionId: DELIVERY_RECOVERY_SESSION_ID,
    snapshotVersion: -1,
    beforeSequence: 0,
    maxItems: 512,
  });
  assertVisibleTranscript(deliveryTranscript, [
    PARTIAL_DELIVERY_PROMPT,
    PARTIAL_DELIVERY_FINAL,
    DELIVERY_RECOVERY_PROMPT,
    DELIVERY_RECOVERY_FINAL,
  ]);
  await awaitGeneratedTitle(eighth, DELIVERY_RECOVERY_SESSION_ID, EXPECTED_TITLE_CALLS);
  await shutdown(eighth);

  assertProviderRequests();
  const sessionFiles = await readFilesRecursively(sessionDirectory);
  if (sessionFiles.some((content) => content.includes(API_KEY))) {
    throw new Error("Provider credential leaked into product session storage");
  }
  if (runtimeDiagnostics.includes(API_KEY)) {
    throw new Error("Provider credential leaked into Runtime diagnostics");
  }
  if (!sessionFiles.some((content) => content.includes(PRIVATE_TOOL_REASONING))) {
    throw new Error("DeepSeek tool continuation was not persisted across processes");
  }
  if (sessionFiles.some((content) => content.includes(PRIVATE_FINAL_REASONING))) {
    throw new Error("Terminal-only DeepSeek reasoning was unnecessarily persisted");
  }
  if (runtimeDiagnostics.includes(PRIVATE_TOOL_REASONING)
      || runtimeDiagnostics.includes(PRIVATE_FINAL_REASONING)) {
    throw new Error("Private DeepSeek reasoning leaked into Runtime diagnostics");
  }
  if (sessionFiles.some((content) =>
    content.includes(REPOSITORY_INSTRUCTION_MARKER))) {
    throw new Error("Repository instruction context leaked into product session storage");
  }
  if (runtimeDiagnostics.includes(REPOSITORY_INSTRUCTION_MARKER)) {
    throw new Error("Repository instruction context leaked into Runtime diagnostics");
  }
  console.log(JSON.stringify({
    schemaVersion: 23,
    runtimeVersion: firstInitialized.result.runtimeVersion,
    protocolVersion: firstInitialized.result.protocolVersion,
    productHostProcesses: 8,
    codingTasks: 11,
    maxTasksInOneProcess: 2,
    provider: "deepseek-openai-compatible-loopback",
    providerRequests: recordedRequests.length + recordedTitleRequests.length,
    taskProviderRequests: recordedRequests.length,
    auxiliaryProviderRequests: recordedTitleRequests.length,
    providerInputTokens: 434,
    providerOutputTokens: 119,
    auxiliaryProviderInputTokens: EXPECTED_TITLE_CALLS * TITLE_INPUT_TOKENS,
    auxiliaryProviderOutputTokens: EXPECTED_TITLE_CALLS * TITLE_OUTPUT_TOKENS,
    thinkingMode: "session-profile-bound",
    sessionExecutionProfileRestored: true,
    privateToolContinuationPersisted: true,
    terminalReasoningDiscarded: true,
    terminalDeliveryEvidencePathPage: true,
    toolRoundTrip: true,
    fileDiscoveryRoundTrip: true,
    gitignoreSnapshotRoundTrip: true,
    structuredMutationRoundTrip: true,
    productionWriteRoundTrip: true,
    completedWriteTasks: 5,
    settledWriteCheckpointBeforeProviderContinuation: true,
    interruptedWriteCheckpointPersistedBeforeHostTermination: true,
    interruptedRecoveryCarriedPriorChangeWithoutNewMutation: true,
    partialDeliveryPersistedAcrossProcesses: true,
    ordinaryPartialContinuationAllowed: true,
    verifiedPartialContinuationWithoutFork: true,
    deliveryContinuationCarriedPriorChangeWithoutNewMutation: true,
    deliveryContinuationWorkspaceDigestBound: true,
    projectMavenVerification: true,
    javaTestExecution: true,
    projectGrantSameProcessReuse: true,
    projectGrantCrossProcessReuse: true,
    runtimeSessionGrantProcessLocal: true,
    exactGrantRevocation: true,
    exactHistoryObserved: true,
    projectCatalog: true,
    sessionList: true,
    exactTaskBriefSessionIdentity: true,
    taskBriefColdRestore: true,
    taskBriefCompareAndSetIsolation: true,
    parentClosedSessionLineage: true,
    incompleteSessionDetected: true,
    explicitRecoveryBranch: true,
    blindContinuationPreventedByHost: true,
    workspaceRunLeaseCrossProcess: true,
    workspaceLeaseRejectedBeforeProviderOpen: true,
    rejectedLeaseProbeAbsentFromTaskList: true,
    atomicSessionFork: true,
    explicitCurrentProfileFork: true,
    exactHistoricalFork: true,
    completedTurnBoundaryFork: true,
    currentProfileForkObservedByProvider: true,
    incompatiblePrivateContinuationWithheld: true,
    sourceUnchangedAtFork: true,
    branchIndependentAcrossProcesses: true,
    parallelRuns: firstInitialized.result.capabilities.parallelRuns,
    maxActiveRuns: firstInitialized.result.capabilities.maxActiveRuns,
    maxProcessRuns: firstInitialized.result.capabilities.maxProcessRuns,
    maxProjectListEntries: 32,
    maxProjectSessionEntries: 12,
    maxSessionListEntries: 100,
    maxSessionLineageEntries: 512,
    sanitizedSessionTranscript: true,
    maxSessionTranscriptItems: 512,
    restartSafeRunEvidence:
      firstInitialized.result.capabilities.sessionRunEvidence,
    maxSessionRunEvidenceItems:
      firstInitialized.result.capabilities.maxSessionRunEvidenceItems,
    privateToolReasoningAbsentFromTranscript: true,
    initialSessionCount: initiallyListed.sessions.length,
    finalSessionCount: finalList.sessions.length,
    finalSourceMessageCount: sessionById(finalList.sessions, SESSION_ID).messageCount,
    finalBranchMessageCount: sessionById(finalList.sessions, BRANCH_SESSION_ID).messageCount,
    finalProfileBranchMessageCount: sessionById(
      finalList.sessions,
      PROFILE_BRANCH_SESSION_ID,
    ).messageCount,
    finalHistoricalBranchMessageCount: sessionById(
      finalList.sessions,
      HISTORICAL_BRANCH_SESSION_ID,
    ).messageCount,
    interruptedRecoveryLineageRetained: true,
    recoveredBranchMessageCount: sessionById(
      finalList.sessions,
      RECOVERY_SESSION_ID,
    ).messageCount,
    deliveryRecoveryMessageCount: sessionById(
      finalList.sessions,
      DELIVERY_RECOVERY_SESSION_ID,
    ).messageCount,
    sessionDirectoryMode: permissions.toString(8),
    credentialAbsentFromBodySessionAndDiagnostics: true,
    repositoryInstructionsObservedByProvider: true,
    repositoryInstructionsAbsentFromSessionAndDiagnostics: true,
    orderlyExitCodes: [0, 0, 0, 0, 0, 0, 0],
    interruptedHostClosedBySupervisor: true,
  }));
} catch (cause) {
  throw new Error(
    `Bundled Product Host protocol/Provider smoke failed${
      runtimeDiagnostics.length === 0 ? "" : `:\n${runtimeDiagnostics}`
    }; taskProviderRequestsObserved=${recordedRequests.length}; titleProviderRequestsObserved=${
      recordedTitleRequests.length
    }; approvalObservationFailure=${String(approvalObservationFailure ?? "")}; lastToolResults=${
      lastProviderToolResults(recordedRequests)
    }`,
    { cause },
  );
} finally {
  releaseFirstFinalProvider(new Response(
    "distribution smoke cleanup",
    { status: 409 },
  ));
  for (let index = clients.length - 1; index >= 0; index--) {
    await clients[index]!.close().catch(() => undefined);
  }
  releaseInterruptedProvider(new Response(
    "distribution smoke cleanup",
    { status: 503 },
  ));
  await provider.stop(true);
  await rm(smokeRoot, { recursive: true, force: true });
}

function assertTaskBriefIdentity(
  brief: Awaited<ReturnType<LongoAppClient["readTaskBrief"]>>,
  sessionId: string,
  revision: number,
  objective: string,
): void {
  if (brief.sessionId !== sessionId
    || brief.revision !== revision
    || brief.objective !== objective
    || brief.successCriteria.length !== 0
    || brief.constraints.length !== 0) {
    throw new Error("Product task brief changed its exact identity, revision, or objective");
  }
}

function createClient(
  label: string,
  selected: {
    readonly model: string;
    readonly reasoningEffort: "high" | "max";
    readonly maxOutputTokens: string;
  } = {
    model: MODEL,
    reasoningEffort: "max",
    maxOutputTokens: "256",
  },
): LongoAppClient {
  const transport = spawnAppServer({
    command: runtime!,
    cwd: workspace,
    env: {
      PATH: "/usr/bin:/bin",
      JAVA_HOME: "/longo/product-bundle-does-not-use-java-home",
      JDK_JAVA_OPTIONS: `${jvmHomeQuote}-Duser.home=${smokeRoot}${jvmHomeQuote}`,
      LONGO_PROVIDER: "deepseek",
      LONGO_MODEL: selected.model,
      DEEPSEEK_API_KEY: API_KEY,
      LONGO_BASE_URL: `http://127.0.0.1:${provider.port}/v1`,
      LONGO_WORKSPACE: workspace,
      LONGO_SESSION_DIRECTORY: sessionDirectory,
      LONGO_PRODUCT_STATE_FILE: join(smokeRoot, "state", "ui-v2.json"),
      LONGO_RUNTIME_VERSION: "product-distribution-smoke",
      LONGO_MODEL_TIMEOUT_SECONDS: "30",
      LONGO_COMMAND_TIMEOUT_SECONDS: "30",
      LONGO_DEEPSEEK_REASONING_EFFORT: selected.reasoningEffort,
      LONGO_MAX_OUTPUT_TOKENS: selected.maxOutputTokens,
    },
    gracefulExitMilliseconds: label === "interrupted" ? 1 : 5_000,
    onDiagnostic: (chunk) => {
      runtimeDiagnostics = boundedTail(runtimeDiagnostics + chunk, 16_384);
    },
  });
  const client = new LongoAppClient(transport, {
    clientVersion: `product-distribution-smoke-${label}`,
  });
  clients.push(client);
  return client;
}

function assertSessionCapability(
  capabilities: RuntimeCapabilities,
): void {
  if (!capabilities.sessionList) {
    throw new Error("Bundled Product Host did not negotiate sessionList");
  }
  if (!capabilities.sessionRename) {
    throw new Error("Bundled Product Host did not negotiate sessionRename");
  }
  if (!capabilities.sessionArchive) {
    throw new Error("Bundled Product Host did not negotiate sessionArchive");
  }
  if (!capabilities.sessionLineage
      || capabilities.maxSessionLineageEntries !== 512) {
    throw new Error(
      `Bundled Product Host lineage capability was incorrect: ${JSON.stringify(capabilities)}`,
    );
  }
  if (!capabilities.sessionFork) {
    throw new Error("Bundled Product Host did not advertise sessionFork");
  }
  if (!capabilities.sessionModelProfileFork) {
    throw new Error(
      "Bundled Product Host did not advertise sessionModelProfileFork",
    );
  }
  if (!capabilities.sessionHistoricalFork) {
    throw new Error(
      "Bundled Product Host did not advertise sessionHistoricalFork",
    );
  }
  if (!capabilities.sessionRecovery) {
    throw new Error(
      "Bundled Product Host did not advertise sessionRecovery",
    );
  }
  if (!capabilities.deliveryRecovery) {
    throw new Error(
      "Bundled Product Host did not advertise deliveryRecovery",
    );
  }
  if (!capabilities.sessionTranscript
      || capabilities.maxSessionTranscriptItems !== 512) {
    throw new Error(
      `Bundled Product Host transcript capability was incorrect: ${JSON.stringify(capabilities)}`,
    );
  }
  if (!capabilities.sessionRunEvidence
      || capabilities.maxSessionRunEvidenceItems !== 128) {
    throw new Error(
      `Bundled Product Host run-evidence capability was incorrect: ${JSON.stringify(capabilities)}`,
    );
  }
  if (capabilities.maxSessionListEntries !== 100) {
    throw new Error(
      `Bundled Product Host advertised maxSessionListEntries=${capabilities.maxSessionListEntries}; expected 100`,
    );
  }
  if (!capabilities.parallelRuns
      || capabilities.maxActiveRuns !== 8
      || capabilities.maxProcessRuns !== 256) {
    throw new Error(
      `Bundled Product Host local-workspace Run capability was incorrect: ${JSON.stringify(capabilities)}`,
    );
  }
}

function assertVisibleTranscript(
  transcript: {
    readonly found: boolean;
    readonly items: readonly { readonly content: string }[];
    readonly hasMore: boolean;
  },
  expectedContent: readonly string[],
): void {
  if (!transcript.found || transcript.hasMore) {
    throw new Error(
      `Packaged transcript was missing or unexpectedly paged: ${JSON.stringify(transcript)}`,
    );
  }
  const content = transcript.items
    .map((item) => item.content)
    .filter((item) => item.length > 0);
  if (JSON.stringify(content) !== JSON.stringify(expectedContent)) {
    throw new Error(
      `Packaged transcript visible content was incorrect: ${JSON.stringify(content)}`,
    );
  }
  const rendered = JSON.stringify(transcript);
  for (const privateMarker of [
    PRIVATE_TOOL_REASONING,
    PRIVATE_FINAL_REASONING,
    REPOSITORY_INSTRUCTION_MARKER,
    API_KEY,
  ]) {
    if (rendered.includes(privateMarker)) {
      throw new Error(
        `Private marker leaked into packaged transcript: ${privateMarker}`,
      );
    }
  }
}

function assertProductLineage(lineage: {
  readonly found: boolean;
  readonly selectedSessionId: string;
  readonly rootSessionId: string;
  readonly totalSessions: number;
  readonly truncated: boolean;
  readonly sessions: readonly {
    readonly sessionId: string;
    readonly forkedFromSessionId: string;
  }[];
}): void {
  if (!lineage.found
      || lineage.selectedSessionId !== HISTORICAL_BRANCH_SESSION_ID
      || lineage.rootSessionId !== SESSION_ID
      || lineage.totalSessions !== 4
      || lineage.truncated
      || lineage.sessions.length !== 4) {
    throw new Error(
      `Packaged Session family facts were incorrect: ${JSON.stringify(lineage)}`,
    );
  }
  const expected = new Set([
    SESSION_ID,
    BRANCH_SESSION_ID,
    PROFILE_BRANCH_SESSION_ID,
    HISTORICAL_BRANCH_SESSION_ID,
  ]);
  const admitted = new Set<string>();
  for (const [index, session] of lineage.sessions.entries()) {
    if (!expected.delete(session.sessionId)
        || admitted.has(session.sessionId)
        || (index === 0
          ? session.sessionId !== SESSION_ID
              || session.forkedFromSessionId !== ""
          : session.forkedFromSessionId === ""
              || !admitted.has(session.forkedFromSessionId))) {
      throw new Error(
        `Packaged Session family was not parent-closed: ${JSON.stringify(lineage)}`,
      );
    }
    admitted.add(session.sessionId);
  }
  if (expected.size !== 0) {
    throw new Error(
      `Packaged Session family omitted identities: ${JSON.stringify([...expected])}`,
    );
  }
}

function assertRootSession(
  sessions: readonly {
    readonly sessionId: string;
    readonly title: string;
    readonly messageCount: number;
    readonly provider: string;
    readonly model: string;
    readonly reasoningEffort: string;
    readonly maxOutputTokens: number;
    readonly completion: "COMPLETED" | "INCOMPLETE";
    readonly forkedFromSessionId: string;
    readonly forkedFromVersion: number;
  }[],
  messageCount: number,
): void {
  const session = sessionById(sessions, SESSION_ID);
  if (session.sessionId !== SESSION_ID || session.title !== GENERATED_TITLE
      || session.messageCount !== messageCount
      || session.provider !== "deepseek"
      || session.model !== MODEL
      || session.reasoningEffort !== "max"
      || session.maxOutputTokens !== 256
      || session.completion !== "COMPLETED"
      || session.forkedFromSessionId !== ""
      || session.forkedFromVersion !== 0) {
    throw new Error(`Packaged session summary was incorrect: ${JSON.stringify(session)}`);
  }
}

function assertForkedSession(
  sessions: readonly {
    readonly sessionId: string;
    readonly title: string;
    readonly messageCount: number;
    readonly provider: string;
    readonly model: string;
    readonly reasoningEffort: string;
    readonly maxOutputTokens: number;
    readonly completion: "COMPLETED" | "INCOMPLETE";
    readonly forkedFromSessionId: string;
    readonly forkedFromVersion: number;
  }[],
  messageCount: number,
  expectedTitle: string,
): void {
  const session = sessionById(sessions, BRANCH_SESSION_ID);
  if (session.title !== expectedTitle
      || session.messageCount !== messageCount
      || session.provider !== "deepseek"
      || session.model !== MODEL
      || session.reasoningEffort !== "max"
      || session.maxOutputTokens !== 256
      || session.completion !== "COMPLETED"
      || session.forkedFromSessionId !== SESSION_ID
      || session.forkedFromVersion !== 4) {
    throw new Error(`Packaged branch summary was incorrect: ${JSON.stringify(session)}`);
  }
}

function assertProfiledSession(
  sessions: readonly {
    readonly sessionId: string;
    readonly title: string;
    readonly messageCount: number;
    readonly provider: string;
    readonly model: string;
    readonly reasoningEffort: string;
    readonly maxOutputTokens: number;
    readonly completion: "COMPLETED" | "INCOMPLETE";
    readonly forkedFromSessionId: string;
    readonly forkedFromVersion: number;
  }[],
  messageCount: number,
  expectedTitle: string,
): void {
  const session = sessionById(sessions, PROFILE_BRANCH_SESSION_ID);
  if (session.title !== expectedTitle
      || session.messageCount !== messageCount
      || session.provider !== "deepseek"
      || session.model !== CURRENT_MODEL
      || session.reasoningEffort !== "high"
      || session.maxOutputTokens !== 512
      || session.completion !== "COMPLETED"
      || session.forkedFromSessionId !== SESSION_ID
      || session.forkedFromVersion !== 6) {
    throw new Error(
      `Packaged current-model-profile branch summary was incorrect: ${JSON.stringify(session)}`,
    );
  }
}

function assertHistoricalSession(
  sessions: readonly {
    readonly sessionId: string;
    readonly title: string;
    readonly messageCount: number;
    readonly provider: string;
    readonly model: string;
    readonly reasoningEffort: string;
    readonly maxOutputTokens: number;
    readonly completion: "COMPLETED" | "INCOMPLETE";
    readonly forkedFromSessionId: string;
    readonly forkedFromVersion: number;
  }[],
  messageCount: number,
  expectedTitle: string,
): void {
  const session = sessionById(sessions, HISTORICAL_BRANCH_SESSION_ID);
  if (session.title !== expectedTitle
      || session.messageCount !== messageCount
      || session.provider !== "deepseek"
      || session.model !== MODEL
      || session.reasoningEffort !== "max"
      || session.maxOutputTokens !== 256
      || session.completion !== "COMPLETED"
      || session.forkedFromSessionId !== SESSION_ID
      || session.forkedFromVersion !== 4) {
    throw new Error(
      `Packaged historical branch summary was incorrect: ${JSON.stringify(session)}`,
    );
  }
}

function assertIncompleteSession(
  sessions: readonly {
    readonly sessionId: string;
    readonly messageCount: number;
    readonly completion: "COMPLETED" | "INCOMPLETE";
    readonly forkedFromSessionId: string;
    readonly forkedFromVersion: number;
  }[],
  sessionId: string,
  messageCount: number,
  parentSessionId: string,
  parentVersion: number,
): void {
  const session = sessionById(sessions, sessionId);
  if (session.messageCount !== messageCount
      || session.completion !== "INCOMPLETE"
      || session.forkedFromSessionId !== parentSessionId
      || session.forkedFromVersion !== parentVersion) {
    throw new Error(
      `Packaged incomplete Session facts were incorrect: ${JSON.stringify(session)}`,
    );
  }
}

function assertCompletedRecoverySession(
  sessions: readonly {
    readonly sessionId: string;
    readonly messageCount: number;
    readonly completion: "COMPLETED" | "INCOMPLETE";
    readonly forkedFromSessionId: string;
    readonly forkedFromVersion: number;
  }[],
): void {
  const session = sessionById(sessions, RECOVERY_SESSION_ID);
  if (session.messageCount !== 7
      || session.completion !== "COMPLETED"
      || session.forkedFromSessionId !== INTERRUPTED_SESSION_ID
      || session.forkedFromVersion !== 3) {
    throw new Error(
      `Packaged recovery Session facts were incorrect: ${JSON.stringify(session)}`,
    );
  }
}

function assertRecoveryLineage(lineage: {
  readonly found: boolean;
  readonly selectedSessionId: string;
  readonly rootSessionId: string;
  readonly totalSessions: number;
  readonly truncated: boolean;
  readonly sessions: readonly {
    readonly sessionId: string;
    readonly completion: "COMPLETED" | "INCOMPLETE";
    readonly forkedFromSessionId: string;
  }[];
}): void {
  if (!lineage.found
      || lineage.selectedSessionId !== RECOVERY_SESSION_ID
      || lineage.rootSessionId !== INTERRUPTED_SESSION_ID
      || lineage.totalSessions !== 2
      || lineage.truncated
      || lineage.sessions.length !== 2
      || lineage.sessions[0]?.sessionId !== INTERRUPTED_SESSION_ID
      || lineage.sessions[0]?.completion !== "INCOMPLETE"
      || lineage.sessions[0]?.forkedFromSessionId !== ""
      || lineage.sessions[1]?.sessionId !== RECOVERY_SESSION_ID
      || lineage.sessions[1]?.completion !== "COMPLETED"
      || lineage.sessions[1]?.forkedFromSessionId
        !== INTERRUPTED_SESSION_ID) {
    throw new Error(
      `Packaged recovery lineage was incorrect: ${JSON.stringify(lineage)}`,
    );
  }
}

function sessionById<Session extends { readonly sessionId: string }>(
  sessions: readonly Session[],
  sessionId: string,
): Session {
  const session = sessions.find((candidate) => candidate.sessionId === sessionId);
  if (session === undefined) {
    throw new Error(`Expected session ${sessionId}; received ${JSON.stringify(sessions)}`);
  }
  return session;
}

function assertExactSessionCount(
  sessions: readonly unknown[],
  expected: number,
  phase: string,
): void {
  if (sessions.length !== expected) {
    throw new Error(
      `Packaged ${phase} exposed ${sessions.length} sessions; expected ${expected}`,
    );
  }
}

function assertTerminal(
  terminal: Awaited<ReturnType<LongoAppClient["waitForTerminal"]>>,
  expectedFinal: string,
  inputTokens: string,
  outputTokens: string,
  expectedTitleUsage?: {
    readonly inputTokens: string;
    readonly outputTokens: string;
  },
): void {
  if (terminal.event.type !== "run/completed"
      || terminal.event.data.status !== "ANSWERED"
      || terminal.event.data.reasonCode !== "code.answered") {
    throw new Error(
      `Provider answer turn produced an unexpected task outcome: ${JSON.stringify(terminal.event)}`,
    );
  }
  if (terminal.finalText !== expectedFinal) {
    throw new Error(
      `Provider final text was not preserved: ${JSON.stringify(terminal.finalText)}`,
    );
  }
  if (terminal.usage?.inputTokens !== inputTokens
      || terminal.usage.outputTokens !== outputTokens
      || !terminal.usage.inputTokensReported
      || !terminal.usage.outputTokensReported) {
    throw new Error(
      `Provider usage was not preserved: ${JSON.stringify(terminal.usage)}`,
    );
  }
  if (expectedTitleUsage !== undefined) {
    const titleUsage = terminal.usage.auxiliaryProviderUsage?.find(
      (usage) => usage.purpose === "session-title",
    );
    if (titleUsage?.status !== "SETTLED"
        || titleUsage.includedInRunTotals
        || titleUsage.inputTokens !== expectedTitleUsage.inputTokens
        || titleUsage.outputTokens !== expectedTitleUsage.outputTokens
        || !titleUsage.inputTokensReported
        || !titleUsage.outputTokensReported) {
      throw new Error(
        `Session-title usage was not preserved independently: ${JSON.stringify(titleUsage)}`,
      );
    }
  }
}

function assertVerificationRequiredTerminal(
  terminal: Awaited<ReturnType<LongoAppClient["waitForTerminal"]>>,
  expectedFinal: string,
  inputTokens: string,
  outputTokens: string,
): void {
  const verification = record(
    terminal.event.data.verification,
    "partial-delivery verification evidence",
  );
  if (terminal.event.type !== "run/completed"
      || terminal.event.data.status !== "PARTIAL"
      || terminal.event.data.reasonCode !== "code.verification-required"
      || terminal.event.data.changeCount !== 2
      || verification.admitted !== false) {
    throw new Error(
      `Partial delivery produced an unexpected outcome: ${JSON.stringify(terminal.event)}`,
    );
  }
  if (terminal.finalText !== expectedFinal
      || terminal.usage?.inputTokens !== inputTokens
      || terminal.usage.outputTokens !== outputTokens) {
    throw new Error(
      `Partial delivery lost its final or usage evidence: ${JSON.stringify(terminal)}`,
    );
  }
}

function assertCompletedTerminal(
  terminal: Awaited<ReturnType<LongoAppClient["waitForTerminal"]>>,
  expectedFinal: string,
  inputTokens: string,
  outputTokens: string,
  changeCount = 1,
): void {
  const verification = record(
    terminal.event.data.verification,
    "completed write verification evidence",
  );
  const execution = record(
    terminal.event.data.execution,
    "completed write execution evidence",
  );
  if (terminal.event.type !== "run/completed"
      || terminal.event.data.status !== "COMPLETED"
      || terminal.event.data.reasonCode !== "code.completed"
      || terminal.event.data.runtimeTermination !== "COMPLETED"
      || terminal.event.data.eventProjectionComplete !== true
      || terminal.event.data.changeCount !== changeCount
      || terminal.event.data.changeEvidenceTruncated !== false
      || verification.required !== true
      || verification.relation !== "CURRENT"
      || verification.kind !== "MAVEN"
      || typeof verification.commandDigest !== "string"
      || verification.commandDigest.length !== 64
      || typeof verification.workspaceDigest !== "string"
      || verification.workspaceDigest.length !== 64
      || verification.workspaceDigest !== verification.currentWorkspaceDigest
      || verification.scopeComplete !== true
      || verification.evidenceComplete !== true
      || verification.admitted !== true
      || execution.workspaceAuthority !== "WORKSPACE_WRITE"
      || execution.complete !== true) {
    throw new Error(
      `Packaged write task lacked a complete current verification proof: ${JSON.stringify(terminal.event)}`,
    );
  }
  if (terminal.finalText !== expectedFinal
      || terminal.usage?.inputTokens !== inputTokens
      || terminal.usage.outputTokens !== outputTokens
      || !terminal.usage.inputTokensReported
      || !terminal.usage.outputTokensReported) {
    throw new Error(
      `Packaged write result lost Provider content or usage: ${JSON.stringify(terminal)}`,
    );
  }
}

function assertExactChangedPaths(
  diff: {
    readonly cursor: number;
    readonly entries: readonly { readonly path: string; readonly digest: string }[];
    readonly nextCursor: number;
    readonly totalEntries: number;
    readonly truncated: boolean;
  },
  expected: readonly { readonly path: string; readonly digest: string }[],
): void {
  const actual = diff.entries
    .map((entry) => ({ path: entry.path, digest: entry.digest }))
    .sort((left, right) => left.path.localeCompare(right.path));
  const ordered = [...expected]
    .sort((left, right) => left.path.localeCompare(right.path));
  if (diff.cursor !== 0
      || diff.totalEntries !== ordered.length
      || JSON.stringify(actual) !== JSON.stringify(ordered)
      || diff.nextCursor !== -1
      || diff.truncated) {
    throw new Error(
      `Packaged write task returned incorrect changed-path evidence: ${JSON.stringify(diff)}`,
    );
  }
}

function observeSessionApprovals(client: LongoAppClient): {
  readonly manualTools: string[];
  readonly automaticTools: string[];
  readonly settle: () => Promise<void>;
  readonly scopeFor: (callId: string) => string;
  readonly dispose: () => void;
} {
  const manualTools: string[] = [];
  const automaticTools: string[] = [];
  const scopeByCall = new Map<string, string>();
  const pending: Promise<void>[] = [];
  let observedFailure: unknown;
  const dispose = client.onEvent((event) => {
    if (event.type !== "approval/requested"
        && event.type !== "approval/auto-approved") {
      return;
    }
    try {
      const call = record(event.data.call, "packaged approval call");
      const sessionGrant = record(
        event.data.sessionGrant,
        "packaged Runtime Session grant offer",
      );
      const projectGrant = record(
        event.data.projectGrant,
        "packaged project grant offer",
      );
      const callId = call.callId;
      const toolName = call.toolName;
      const expectedArguments = typeof callId === "string"
        ? APPROVAL_ARGUMENTS.get(callId)
        : undefined;
      if (typeof callId !== "string"
          || typeof toolName !== "string"
          || expectedArguments === undefined
          || call.argumentsJson !== expectedArguments
          || call.argumentsSha256 !== sha256(expectedArguments)
          || sessionGrant.lifetime !== "RUNTIME_SESSION"
          || projectGrant.lifetime !== "PROJECT"
          || typeof sessionGrant.scopeId !== "string"
          || typeof projectGrant.scopeId !== "string"
          || sessionGrant.scopeId.length === 0
          || projectGrant.scopeId.length === 0
          || sessionGrant.scopeId === projectGrant.scopeId
          || sessionGrant.kind !== (toolName === "apply_patch" ? "TOOL" : "EXACT_CALL")
          || projectGrant.kind !== sessionGrant.kind) {
        throw new Error(
          `Packaged approval did not preserve exact arguments and scope: ${JSON.stringify(event)}`,
        );
      }
      const sessionOnly = callId === "call_product_test_one"
        || callId === "call_product_test_two"
        || callId === "call_product_test_three"
        || callId === "call_interrupted_recovery_patch"
        || callId === "call_interrupted_recovery_verify";
      const selectedGrant = sessionOnly ? sessionGrant : projectGrant;
      scopeByCall.set(callId, String(selectedGrant.scopeId));
      if (event.type === "approval/auto-approved") {
        const expectedAuthority = sessionOnly ? "RUNTIME_SESSION" : "PROJECT";
        if (event.data.autoApproved !== true
            || event.data.autoApprovedBy !== expectedAuthority) {
          throw new Error(
            `Automatic packaged approval omitted its authoritative receipt: ${JSON.stringify(event)}`,
          );
        }
        automaticTools.push(toolName);
        return;
      }
      manualTools.push(toolName);
      const response = client.respondApproval({
        approvalId: String(event.data.approvalId),
        outcome: "APPROVED",
        scope: sessionOnly ? "SESSION" : "PROJECT",
        actor: "gate:product-distribution-write",
        reason: sessionOnly
          ? `Reviewed exact packaged ${toolName} arguments and granted Runtime Session scope`
          : `Reviewed exact packaged ${toolName} arguments and granted canonical-workspace project scope`,
      }).then((acknowledgement) => {
        if (!acknowledgement.accepted) {
          throw new Error(
            `Runtime rejected packaged approval: ${acknowledgement.reason}`,
          );
        }
      });
      pending.push(response);
      void response.catch((cause) => {
        observedFailure = cause;
        approvalObservationFailure = cause;
        void client.close().catch(() => undefined);
      });
    } catch (cause) {
      observedFailure = cause;
      approvalObservationFailure = cause;
      void client.close().catch(() => undefined);
    }
  });
  return {
    manualTools,
    automaticTools,
    async settle() {
      await Promise.all([...pending]);
      if (observedFailure !== undefined) throw observedFailure;
    },
    scopeFor(callId: string) {
      const scope = scopeByCall.get(callId);
      if (scope === undefined) {
        throw new Error(`No packaged reusable scope was observed for ${callId}`);
      }
      return scope;
    },
    dispose,
  };
}

async function awaitGeneratedTitle(
  client: LongoAppClient,
  sessionId: string,
  expectedCalls: number,
): Promise<void> {
  // A coding result and its auxiliary title have independent lifetimes. The
  // production task never waits for its title; this evidence fixture must.
  const deadline = performance.now() + 12_000;
  let observedTitle: string | undefined;
  do {
    const { sessions } = await client.listSessions({ limit: 100, archived: false, cursor: "" });
    observedTitle = sessions.find((session) => session.sessionId === sessionId)?.title;
    if (recordedTitleRequests.length > expectedCalls) {
      throw new Error(`Unexpected auxiliary title dispatch at ${sessionId}: expected ${expectedCalls}, received ${recordedTitleRequests.length}`);
    }
    if (observedTitle === GENERATED_TITLE && recordedTitleRequests.length === expectedCalls) return;
    await Bun.sleep(25);
  } while (performance.now() < deadline);
  throw new Error(`Missing generated logical task title at ${sessionId}: title=${JSON.stringify(observedTitle)}, expected calls=${expectedCalls}, actual=${recordedTitleRequests.length}`);
}

async function shutdown(client: LongoAppClient): Promise<void> {
  const closed = await client.shutdown();
  if (closed.exit.code !== 0 || closed.exit.signal !== null) {
    throw new Error(
      `Bundled Product Host exited unexpectedly: ${JSON.stringify(closed.exit)}`,
    );
  }
}

function isTitleProviderRequest(value: unknown): boolean {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const body = value as Record<string, unknown>;
  if (body.max_tokens !== 64 || !Array.isArray(body.messages)) return false;
  return body.messages.some((candidate) => {
    if (typeof candidate !== "object" || candidate === null || Array.isArray(candidate)) return false;
    const message = candidate as Record<string, unknown>;
    return message.role === "system"
      && typeof message.content === "string"
      && message.content.includes("Name this coding task");
  });
}

function providerTitleResponse(index: number, model: string): Response {
  const inputTokens = TITLE_INPUT_TOKENS;
  const outputTokens = TITLE_OUTPUT_TOKENS;
  const id = `chatcmpl_product_distribution_title_${index}`;
  return eventStream([{
    id,
    object: "chat.completion.chunk",
    created: 1786320000,
    model,
    choices: [{
      index: 0,
      delta: { role: "assistant", content: GENERATED_TITLE },
      finish_reason: null,
    }],
  }, {
    id,
    object: "chat.completion.chunk",
    created: 1786320000,
    model,
    choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
    usage: {
      prompt_tokens: inputTokens,
      completion_tokens: outputTokens,
      total_tokens: inputTokens + outputTokens,
    },
  }]);
}

function providerResponse(index: number): Response {
  const toolCall = index === 1
    ? {
      callId: "call_product_inventory",
      toolName: "list_files",
      argumentsJson: JSON.stringify({
        glob: "**/README.md",
        kind: "FILES",
        recursive: true,
      }),
      inputTokens: 17,
      outputTokens: 5,
    }
    : index === 3
      ? {
        callId: "call_product_patch_one",
        toolName: "apply_patch",
        argumentsJson: FIRST_PATCH_ARGUMENTS,
        inputTokens: 20,
        outputTokens: 7,
      }
      : index === 4
        ? {
          callId: "call_product_compile_one",
          toolName: "run_command",
          argumentsJson: COMPILE_ARGUMENTS,
          inputTokens: 22,
          outputTokens: 6,
        }
        : index === 5
          ? {
            callId: "call_product_test_one",
            toolName: "run_command",
            argumentsJson: TEST_ARGUMENTS,
            inputTokens: 24,
            outputTokens: 6,
          }
        : index === 7
          ? {
            callId: "call_product_patch_two",
            toolName: "apply_patch",
            argumentsJson: SECOND_PATCH_ARGUMENTS,
            inputTokens: 21,
            outputTokens: 7,
          }
          : index === 8
            ? {
              callId: "call_product_compile_two",
              toolName: "run_command",
              argumentsJson: COMPILE_ARGUMENTS,
              inputTokens: 23,
              outputTokens: 6,
            }
            : index === 9
              ? {
                callId: "call_product_test_two",
                toolName: "run_command",
                argumentsJson: TEST_ARGUMENTS,
                inputTokens: 25,
                outputTokens: 6,
              }
              : index === 11
                ? {
                  callId: "call_product_patch_three",
                  toolName: "apply_patch",
                  argumentsJson: THIRD_PATCH_ARGUMENTS,
                  inputTokens: 20,
                  outputTokens: 7,
                }
                : index === 12
                  ? {
                    callId: "call_product_compile_three",
                    toolName: "run_command",
                    argumentsJson: COMPILE_ARGUMENTS,
                    inputTokens: 22,
                    outputTokens: 6,
                  }
                    : index === 13
                      ? {
                      callId: "call_product_test_three",
                      toolName: "run_command",
                      argumentsJson: TEST_ARGUMENTS,
                      inputTokens: 24,
                        outputTokens: 6,
                      }
                      : index === 18
                        ? {
                          callId: "call_interrupted_recovery_patch",
                          toolName: "apply_patch",
                          argumentsJson: INTERRUPTED_RECOVERY_PATCH_ARGUMENTS,
                          inputTokens: 12,
                          outputTokens: 4,
                        }
                      : index === 20
                        ? {
                          callId: "call_interrupted_recovery_verify",
                          toolName: "run_command",
                          argumentsJson: TEST_ARGUMENTS,
                          inputTokens: 13,
                          outputTokens: 4,
                        }
                      : index === 22
                        ? {
                          callId: "call_delivery_recovery_patch",
                          toolName: "apply_patch",
                          argumentsJson: DELIVERY_RECOVERY_PATCH_ARGUMENTS,
                          inputTokens: 13,
                          outputTokens: 4,
                        }
                        : index === 24
                          ? {
                            callId: "call_delivery_recovery_verify",
                            toolName: "run_command",
                            argumentsJson: TEST_ARGUMENTS,
                            inputTokens: 13,
                            outputTokens: 4,
                          }
                    : undefined;
  if (toolCall !== undefined) {
    return providerToolCallResponse(index, toolCall);
  }
  const final = new Map<number, {
    readonly text: string;
    readonly inputTokens: number;
    readonly outputTokens: number;
    readonly model: string;
  }>([
    [2, { text: FIRST_FINAL, inputTokens: 19, outputTokens: 4, model: MODEL }],
    [6, { text: SECOND_FINAL, inputTokens: 24, outputTokens: 6, model: MODEL }],
    [10, { text: THIRD_FINAL, inputTokens: 21, outputTokens: 5, model: MODEL }],
    [14, { text: FOURTH_FINAL, inputTokens: 20, outputTokens: 5, model: MODEL }],
    [15, { text: SOURCE_FINAL, inputTokens: 18, outputTokens: 4, model: MODEL }],
    [16, { text: PROFILE_FINAL, inputTokens: 15, outputTokens: 4, model: CURRENT_MODEL }],
    [17, { text: HISTORICAL_FINAL, inputTokens: 14, outputTokens: 4, model: MODEL }],
    [21, { text: RECOVERY_FINAL, inputTokens: 12, outputTokens: 3, model: MODEL }],
    [23, {
      text: PARTIAL_DELIVERY_FINAL,
      inputTokens: 11,
      outputTokens: 3,
      model: MODEL,
    }],
    [25, {
      text: DELIVERY_RECOVERY_FINAL,
      inputTokens: 11,
      outputTokens: 3,
      model: MODEL,
    }],
  ]).get(index);
  if (final === undefined) {
    throw new Error(`No deterministic Provider response is defined for request ${index}`);
  }
  const finalText = final.text;
  const inputTokens = final.inputTokens;
  const outputTokens = final.outputTokens;
  const responseModel = final.model;
  const id = `chatcmpl_product_distribution_${index}`;
  const chunks = [
    {
      id,
      object: "chat.completion.chunk",
      created: 1786320000 + index,
      model: responseModel,
      choices: [{
        index: 0,
        delta: { role: "assistant", reasoning_content: PRIVATE_FINAL_REASONING },
        finish_reason: null,
      }],
    },
    {
      id,
      object: "chat.completion.chunk",
      created: 1786320000 + index,
      model: responseModel,
      choices: [{
        index: 0,
        delta: { role: "assistant", content: finalText },
        finish_reason: null,
      }],
    },
    {
      id,
      object: "chat.completion.chunk",
      created: 1786320000 + index,
      model: responseModel,
      choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
      usage: {
        prompt_tokens: inputTokens,
        completion_tokens: outputTokens,
        total_tokens: inputTokens + outputTokens,
      },
    },
  ];
  return eventStream(chunks);
}

function providerToolCallResponse(
  index: number,
  call: {
    readonly callId: string;
    readonly toolName: string;
    readonly argumentsJson: string;
    readonly inputTokens: number;
    readonly outputTokens: number;
  },
): Response {
  const id = `chatcmpl_product_distribution_tool_${index}`;
  const chunks = [
    {
      id,
      object: "chat.completion.chunk",
      created: 1786320000 + index,
      model: MODEL,
      choices: [{
        index: 0,
        delta: {
          role: "assistant",
          reasoning_content: PRIVATE_TOOL_REASONING,
          content: "",
          tool_calls: [{
            index: 0,
            id: call.callId,
            type: "function",
            function: {
              name: call.toolName,
              arguments: call.argumentsJson,
            },
          }],
        },
        finish_reason: null,
      }],
    },
    {
      id,
      object: "chat.completion.chunk",
      created: 1786320000 + index,
      model: MODEL,
      choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }],
      usage: {
        prompt_tokens: call.inputTokens,
        completion_tokens: call.outputTokens,
        total_tokens: call.inputTokens + call.outputTokens,
      },
    },
  ];
  return eventStream(chunks);
}

function eventStream(chunks: readonly unknown[]): Response {
  const body = `${chunks.map((chunk) => `data: ${JSON.stringify(chunk)}\n\n`).join("")}data: [DONE]\n\n`;
  return new Response(body, {
    status: 200,
    headers: {
      "Content-Type": "text/event-stream",
      "Cache-Control": "no-cache",
    },
  });
}

function assertProviderRequests(): void {
  if (recordedTitleRequests.length !== EXPECTED_TITLE_CALLS) {
    throw new Error(
      `Expected one auxiliary title Provider request for each of ${EXPECTED_TITLE_CALLS} logical tasks; received ${recordedTitleRequests.length}`,
    );
  }
  for (const titleRequest of recordedTitleRequests) {
    const titleBody = record(titleRequest.body, "title Provider request body");
    if (titleRequest.method !== "POST"
        || titleRequest.path !== "/v1/chat/completions"
        || titleRequest.authorization !== `Bearer ${API_KEY}`
        || !titleRequest.contentType.toLowerCase().startsWith("application/json")
        || (titleBody.model !== MODEL && titleBody.model !== CURRENT_MODEL)
        || titleBody.stream !== true
        || titleBody.max_tokens !== 64
        || (Array.isArray(titleBody.tools) && titleBody.tools.length > 0)
        || !JSON.stringify(titleBody).includes("Name this coding task")
        || JSON.stringify(titleBody).includes(REPOSITORY_INSTRUCTION_MARKER)
        || JSON.stringify(titleBody).includes(API_KEY)) {
      throw new Error(
        `Auxiliary title Provider request was incorrect: ${JSON.stringify(titleBody)}`,
      );
    }
  }
  if (recordedRequests.length !== 25) {
    throw new Error(
      `Expected twenty-five task Provider requests; received ${recordedRequests.length}`,
    );
  }
  for (const [index, request] of recordedRequests.entries()) {
    if (request.method !== "POST" || request.path !== "/v1/chat/completions"
        || request.authorization !== `Bearer ${API_KEY}`
        || !request.contentType.toLowerCase().startsWith("application/json")) {
      throw new Error(`Provider request envelope was incorrect: ${JSON.stringify(request)}`);
    }
    const body = record(request.body, "Provider request body");
    const thinking = record(body.thinking, "DeepSeek thinking option");
    const currentProfile = index === 15;
    const recoveryBoundary = index === 19;
    if (body.model !== (currentProfile ? CURRENT_MODEL : MODEL)
        || body.stream !== true
        || body.parallel_tool_calls !== undefined
        || thinking.type !== (recoveryBoundary ? "disabled" : "enabled")
        || body.reasoning_effort !== (recoveryBoundary
          ? undefined
          : currentProfile ? "high" : "max")
        || body.max_tokens !== (currentProfile ? 512 : 256)
        || JSON.stringify(body).includes(API_KEY)) {
      throw new Error(
        `Provider request ${index + 1} options were incorrect: ${JSON.stringify({
          model: body.model,
          stream: body.stream,
          parallelToolCalls: body.parallel_tool_calls,
          thinking: body.thinking,
          reasoningEffort: body.reasoning_effort,
          maxTokens: body.max_tokens,
          credentialInBody: JSON.stringify(body).includes(API_KEY),
        })}`,
      );
    }
    const expectedTools = [
      "apply_patch",
      "ask_user",
      "edit_file",
      "list_files",
      "read_file",
      "read_files",
      "run_command",
      "search_files",
      "write_file",
    ];
    const actualTools = Array.isArray(body.tools)
      ? body.tools.map((tool) => {
        const definition = record(tool, "Provider tool definition");
        return String(record(definition.function, "Provider tool function").name);
      }).sort()
      : [];
    if (JSON.stringify(actualTools) !== JSON.stringify(expectedTools)) {
      throw new Error(
        `Packaged Coding Agent sent the wrong tool definitions: ${JSON.stringify(actualTools)}`,
      );
    }
    if (!JSON.stringify(body).includes(REPOSITORY_INSTRUCTION_MARKER)) {
      throw new Error("Packaged Provider request omitted repository instructions");
    }
  }
  assertMessageSubsequence(recordedRequests[0]!.body, [
    ["user", FIRST_PROMPT],
  ]);
  assertToolRoundTrip(recordedRequests[1]!.body);
  assertMessageSubsequence(recordedRequests[2]!.body, [
    ["user", FIRST_PROMPT],
    ["assistant", FIRST_FINAL],
    ["user", SECOND_PROMPT],
  ]);
  assertToolResult(recordedRequests[3]!.body, "call_product_patch_one", [
    "src/Calculator.java",
    "test/CalculatorTest.java",
  ]);
  assertToolResult(recordedRequests[4]!.body, "call_product_compile_one", [
    '"exitCode":0',
  ]);
  assertToolResult(recordedRequests[5]!.body, "call_product_test_one", [
    '"exitCode":0',
    '"reasonCode":"VERIFICATION_ACCEPTED"',
  ]);
  assertMessageSubsequence(recordedRequests[6]!.body, [
    ["user", FIRST_PROMPT],
    ["assistant", FIRST_FINAL],
    ["user", SECOND_PROMPT],
    ["assistant", SECOND_FINAL],
    ["user", THIRD_PROMPT],
  ]);
  assertToolResult(recordedRequests[7]!.body, "call_product_patch_two", [
    "src/Calculator.java",
    "test/CalculatorTest.java",
  ]);
  assertToolResult(recordedRequests[8]!.body, "call_product_compile_two", [
    '"exitCode":0',
  ]);
  assertToolResult(recordedRequests[9]!.body, "call_product_test_two", [
    '"exitCode":0',
    '"reasonCode":"VERIFICATION_ACCEPTED"',
  ]);
  assertMessageSubsequence(recordedRequests[10]!.body, [
    ["user", FIRST_PROMPT],
    ["assistant", FIRST_FINAL],
    ["user", SECOND_PROMPT],
    ["assistant", SECOND_FINAL],
    ["user", THIRD_PROMPT],
    ["assistant", THIRD_FINAL],
    ["user", FOURTH_PROMPT],
  ]);
  assertToolResult(recordedRequests[11]!.body, "call_product_patch_three", [
    "src/Calculator.java",
    "test/CalculatorTest.java",
  ]);
  assertToolResult(recordedRequests[12]!.body, "call_product_compile_three", [
    '"exitCode":0',
  ]);
  assertToolResult(recordedRequests[13]!.body, "call_product_test_three", [
    '"exitCode":0',
    '"reasonCode":"VERIFICATION_ACCEPTED"',
  ]);
  assertMessageSubsequence(recordedRequests[14]!.body, [
    ["user", FIRST_PROMPT],
    ["assistant", FIRST_FINAL],
    ["user", SOURCE_PROMPT],
  ]);
  const sourceBody = JSON.stringify(recordedRequests[14]!.body);
  if (sourceBody.includes(SECOND_PROMPT) || sourceBody.includes(SECOND_FINAL)
      || sourceBody.includes(THIRD_PROMPT) || sourceBody.includes(THIRD_FINAL)
      || sourceBody.includes(FOURTH_PROMPT) || sourceBody.includes(FOURTH_FINAL)) {
    throw new Error("Source continuation observed target-branch-only history");
  }
  assertMessageSubsequence(recordedRequests[15]!.body, [
    ["user", FIRST_PROMPT],
    ["assistant", FIRST_FINAL],
    ["user", SOURCE_PROMPT],
    ["assistant", SOURCE_FINAL],
    ["user", PROFILE_PROMPT],
  ]);
  const profileBody = JSON.stringify(recordedRequests[15]!.body);
  if (profileBody.includes(SECOND_PROMPT) || profileBody.includes(SECOND_FINAL)
      || profileBody.includes(THIRD_PROMPT) || profileBody.includes(THIRD_FINAL)
      || profileBody.includes(FOURTH_PROMPT) || profileBody.includes(FOURTH_FINAL)) {
    throw new Error(
      "Current-profile branch observed inherited-branch-only history",
    );
  }
  const profileMessages = record(recordedRequests[15]!.body, "Profile request body").messages;
  const withheld = Array.isArray(profileMessages) && profileMessages.some((value) => {
    if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
    const message = value as Record<string, unknown>;
    return message.role === "assistant" && Array.isArray(message.tool_calls)
      && message.reasoning_content === "";
  });
  if (profileBody.includes(PRIVATE_TOOL_REASONING) || !withheld) {
    throw new Error(
      "Current-profile branch crossed an incompatible private continuation boundary",
    );
  }
  assertToolRoundTrip(recordedRequests[16]!.body);
  assertMessageSubsequence(recordedRequests[16]!.body, [
    ["user", FIRST_PROMPT],
    ["assistant", FIRST_FINAL],
    ["user", HISTORICAL_PROMPT],
  ]);
  const historicalBody = JSON.stringify(recordedRequests[16]!.body);
  for (const excluded of [
    SOURCE_PROMPT,
    SOURCE_FINAL,
    SECOND_PROMPT,
    SECOND_FINAL,
    THIRD_PROMPT,
    THIRD_FINAL,
    FOURTH_PROMPT,
    FOURTH_FINAL,
    PROFILE_PROMPT,
    PROFILE_FINAL,
  ]) {
    if (historicalBody.includes(excluded)) {
      throw new Error("Historical branch observed history after its exact fork boundary");
    }
  }
  assertMessageSubsequence(recordedRequests[17]!.body, [
    ["user", INTERRUPTED_PROMPT],
  ]);
  assertToolResult(
    recordedRequests[18]!.body,
    "call_interrupted_recovery_patch",
    ["src/InterruptedRecovery.java", "test/CalculatorTest.java"],
  );
  assertMessageSubsequence(recordedRequests[18]!.body, [
    ["user", INTERRUPTED_PROMPT],
  ]);
  assertMessageSubsequence(recordedRequests[19]!.body, [
    ["user", INTERRUPTED_PROMPT],
  ]);
  assertToolResult(
    recordedRequests[19]!.body,
    "call_interrupted_recovery_patch",
    ["src/InterruptedRecovery.java", "test/CalculatorTest.java"],
  );
  const recoveryBody = JSON.stringify(recordedRequests[19]!.body);
  if (!recoveryBody.includes("exact interrupted change")
      || !recoveryBody.includes("without blindly repeating the write")) {
    throw new Error(
      "Explicit recovery request omitted the exact carried-change safety boundary",
    );
  }
  assertToolResult(
    recordedRequests[20]!.body,
    "call_interrupted_recovery_verify",
    ['"exitCode":0'],
  );
  assertMessageSubsequence(recordedRequests[21]!.body, [
    ["user", PARTIAL_DELIVERY_PROMPT],
  ]);
  assertToolResult(recordedRequests[22]!.body, "call_delivery_recovery_patch", [
    "src/DeliveryRecovery.java",
    "test/CalculatorTest.java",
  ]);
  assertMessageSubsequence(recordedRequests[23]!.body, [
    ["user", PARTIAL_DELIVERY_PROMPT],
    ["assistant", PARTIAL_DELIVERY_FINAL],
    ["user", DELIVERY_RECOVERY_PROMPT],
  ]);
  const deliveryRecoveryBody = JSON.stringify(recordedRequests[23]!.body);
  if (!deliveryRecoveryBody.includes("without an unrelated edit")) {
    throw new Error(
      "Explicit delivery recovery omitted its no-invented-change boundary",
    );
  }
  assertToolResult(
    recordedRequests[24]!.body,
    "call_delivery_recovery_verify",
    ['"exitCode":0'],
  );
}
