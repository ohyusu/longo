import { afterEach, describe, expect, test } from "bun:test";
import { SyntaxStyle } from "@opentui/core";
import { MockTreeSitterClient } from "@opentui/core/testing";
import { testRender } from "@opentui/react/test-utils";
import { act } from "react";
import { MAX_COMPOSER_CHARACTERS } from "../src/composer.js";
import { inspectApprovalArguments } from "../src/approval-inspection.js";
import { unconfirmedStart } from "../src/diagnostics.js";
import {
  parseArtifactCommand,
  parseForkCommand,
  TerminalApp,
  type TerminalAppController,
} from "../src/app.js";
import type { TerminalSnapshot } from "../src/projection.js";

let destroy: (() => void) | undefined;
let style: SyntaxStyle | undefined;
let treeSitter: MockTreeSitterClient | undefined;

afterEach(async () => {
  const ownedDestroy = destroy;
  const ownedTreeSitter = treeSitter;
  const ownedStyle = style;
  destroy = undefined;
  treeSitter = undefined;
  style = undefined;
  const failures: unknown[] = [];
  for (const cleanup of [
    () => act(async () => { ownedDestroy?.(); }),
    () => ownedTreeSitter?.destroy(),
    () => ownedStyle?.destroy(),
  ]) {
    try {
      await cleanup();
    } catch (failure) {
      failures.push(failure);
    }
  }
  if (failures.length > 0) {
    throw new AggregateError(failures, "Terminal render fixture cleanup failed");
  }
});

describe("TerminalApp", () => {
  test("parses only positive bounded artifact identities", () => {
    expect(parseArtifactCommand("/artifact 1")).toBe(1);
    expect(parseArtifactCommand(" /artifact 42 ")).toBe(42);
    expect(parseArtifactCommand("/artifact 0")).toBeUndefined();
    expect(parseArtifactCommand("/artifact -1")).toBeUndefined();
    expect(parseArtifactCommand("/artifact 9007199254740992")).toBeUndefined();
    expect(parseArtifactCommand("/artifact 1 extra")).toBeUndefined();
  });

  test("parses historical and profile fork intent without ambiguity", () => {
    expect(parseForkCommand("/fork")).toEqual({
      profile: "INHERIT",
      sourceVersion: -1,
    });
    expect(parseForkCommand("/fork --current-model-profile --at 4")).toEqual({
      profile: "CURRENT",
      sourceVersion: 4,
    });
    expect(parseForkCommand("/fork --at 4 --current-model-profile")).toEqual({
      profile: "CURRENT",
      sourceVersion: 4,
    });
    expect(parseForkCommand("/fork --at 0")).toBeUndefined();
    expect(parseForkCommand("/fork --at 4 --at 6")).toBeUndefined();
    expect(parseForkCommand("/fork --current-model-profile --current-model-profile"))
      .toBeUndefined();
    expect(parseForkCommand("/fork --at 9007199254740992")).toBeUndefined();
    expect(parseForkCommand("/fork --unknown")).toBeUndefined();
  });

  test("shows the complete task refusal in an 80-column terminal", async () => {
    const diagnostic = "Task not started. Native Windows has no command sandbox. Use Plan mode to read the project, or run coding tasks on macOS or Linux with a supported sandbox.";
    const rendered = await renderDeliverySnapshot({ ...terminalSnapshot(), diagnostic }, { width: 80, height: 24 });
    const frame = await rendered.waitForFrame((candidate) => candidate.includes("READY"), { maxPasses: 30 });
    expect(frame.replace(/\s+/gu, " ")).toContain(diagnostic);
    expect(frame).toContain("/new");
  });

  test.each([
    ["default", "session_53c42943-2acf-412c-99c3-7a2c61b30202"],
    ["maximum", "s".repeat(160)],
  ])("shows both full IDs after a lost receipt in 80 columns (%s session ID)", async (_, sessionId) => {
    const inputId = "msg_77d33ce8-15ea-4615-8855-4afe9ba35943";
    const reason = "App-server output closed unexpectedly";
    const diagnostic = reason + "\n" + unconfirmedStart({ sessionId, inputId });
    const rendered = await renderDeliverySnapshot(
      { ...terminalSnapshot(), phase: "failed", sessionId, diagnostic }, { width: 80, height: 24 },
    );
    const frame = await rendered.waitForFrame((candidate) => candidate.includes("FAILED"), { maxPasses: 30 });
    expect(frame).toContain(reason);
    const footer = frame.slice(frame.indexOf(reason));
    expect(footer.replace(/\s+/gu, "")).toContain("longo--session-id" + sessionId);
    expect(frame).toContain("Input ID: " + inputId);
    expect(frame).toContain("Check history before retrying.");
    expect(frame).toContain("Ctrl+C close");
  });

  test("renders the protocol-owned identities and authoritative-final distinction", async () => {
    const rendered = await renderDeliverySnapshot(completedDeliverySnapshot());
    const frame = await rendered.waitForFrame(
      (candidate) => candidate.includes("Digest-verified answer"),
      { maxPasses: 60 },
    );
    expect(frame).toContain("Longo");
    expect(frame).toContain("READY");
    expect(frame).toContain("runtime-1");
    expect(frame).toContain("FINAL RESPONSE");
    expect(frame).toContain("Digest-verified answer");
    expect(frame).toContain("RUNTIME DELIVERY EVIDENCE · COMPLETED · code.completed");
    expect(frame).toContain("VERIFICATION · ADMITTED · CURRENT · MAVEN");
    expect(frame).toContain("src/Unsafe\\u{202E}Name.java");
    expect(frame).toContain("EXECUTION · WORKSPACE_WRITE · 1 command occurrence · HOST_PROCESS");
    expect(frame).toContain("ARTIFACT [1] · STDERR · 4096 bytes · TRUNCATED");
    expect(frame).toContain("/artifact N");
    expect(frame).toContain("COMMITTED ASSISTANT · FORK AT v7");
    expect(frame).toContain("Unsafe control or format characters were replaced");
    expect(frame).toContain("RESUME THIS SESSION");
    expect(frame).toContain("longo --session-id session-opaque");
    expect(frame).toContain("in 12 · out 3 · cost 0.0042");
  });

  test.each([
    ["no dispatch", undefined, undefined, true, "No command was dispatched"],
    ["failed", "FAILED", 1, true, "CHECK · FAILED · exit 1"],
    ["passed", "PASSED", 0, true, "CHECK · PASSED · exit 0"],
    ["unaccepted exit zero", "NOT_ACCEPTED", 0, true, "CHECK · NOT_ACCEPTED · exit 0"],
    ["unresolved", "UNKNOWN", undefined, false, "CHECK · UNKNOWN · exit unknown"],
    ["incomplete capture", undefined, undefined, false, "Command history is incomplete"],
  ] as const)("renders a no-change request with %s evidence", async (_, outcome, exitCode, complete, expected) => {
    const base = completedDeliverySnapshot();
    const original = base.deliveryEvidence!;
    const attempts = outcome === undefined ? [] : [{
      toolCallId: "command-1", command: "./mvnw test\u202E", commandTruncated: false,
      outcome, ...(exitCode === undefined ? {} : { exitCode }), durationMillis: 18,
      kind: "MAVEN", commandDigest: "a".repeat(64), reasonCode: "fixture-check",
      explanation: "Recorded by fixture", artifactUris: [],
    }];
    const rendered = await renderDeliverySnapshot({
      ...base,
      deliveryEvidence: {
        ...original, status: "ANSWERED", reasonCode: "code.requested-change-not-observed",
        explanation: "No workspace change was observed for this request.",
        changeCount: 0, changeEntries: [], artifacts: [],
        verification: {
          ...original.verification, required: false, admitted: false, relation: "NONE", kind: "NONE",
          commandDigest: "", workspaceDigest: "", attempts,
        },
        execution: {
          ...original.execution, complete,
          commandOccurrences: outcome === undefined ? [] : original.execution.commandOccurrences,
        },
      },
    });
    const frame = await rendered.waitForFrame((view) => view.includes("RUNTIME DELIVERY EVIDENCE"));
    expect(frame).toContain("REQUESTED CHANGE · NO FILE CHANGES");
    expect(frame).toContain(expected);
    expect(frame).not.toContain("VERIFICATION · NOT REQUIRED");
    if (outcome !== undefined) expect(frame).toContain("./mvnw test�");
    if (!complete && outcome === undefined) expect(frame).not.toContain("no command dispatch");
  });

  test.each([
    [0, "SETTLED", "COMMAND · exit 0 · SETTLED"],
    [3, "SETTLED", "COMMAND · exit 3 · SETTLED"],
    [143, "UNKNOWN_AFTER_DISPATCH", "COMMAND · exit 143 · UNKNOWN_AFTER_DISPATCH"],
    [undefined, "SETTLED", "COMMAND · exit not recorded · SETTLED"],
  ] as const)("shows the process exit %s separately from %s", async (exitCode, stage, expected) => {
    const snapshot = completedDeliverySnapshot();
    const original = snapshot.deliveryEvidence!;
    const rendered = await renderDeliverySnapshot({
      ...snapshot,
      deliveryEvidence: {
        ...original, status: stage === "SETTLED" ? "ANSWERED" : "UNKNOWN", changeCount: 0,
        reasonCode: stage === "SETTLED" ? "code.answered" : "code.operation-outcome-unknown",
        changeEntries: [], artifacts: [],
        verification: {
          ...original.verification, required: false, admitted: false, kind: "NONE",
          relation: stage === "SETTLED" ? "NONE" : "UNKNOWN", commandDigest: "", workspaceDigest: "",
        },
        execution: { workspaceAuthority: "WORKSPACE_WRITE", complete: stage === "SETTLED",
          commandOccurrences: [{ mechanism: "HOST_PROCESS", toolCallId: "public-probe", settlementStage: stage,
            ...(exitCode === undefined ? {} : { exitCode }) }] },
      },
    });
    const frame = await rendered.waitForFrame((view) => view.includes("RUNTIME DELIVERY EVIDENCE"));
    expect(frame).toContain(expected);
    expect(frame).toContain("public-probe");
    expect(frame).not.toContain("CHECK · PASSED");
  });

  test("renders a safe paged artifact evidence viewer", async () => {
    const artifact = {
      uri: "artifact://0123456789abcdef0123456789abcdef",
      stream: "stdout" as const,
      toolCallId: "command-1",
      digest: "d".repeat(64),
      sizeBytes: 18,
      truncated: false,
    };
    const snapshot: TerminalSnapshot = {
      ...terminalSnapshot(),
      artifactViewer: {
        artifactIndex: 1,
        artifact,
        pages: [{
          fetchedOffset: 0,
          fetchedEndOffset: 18,
          displayStartOffset: 0,
          displayEndOffset: 18,
          pendingUtf8Bytes: 0,
          format: "UTF8",
          content: "line one\n\\u{1B}[31m",
          endOfArtifact: true,
        }],
        selectedPage: 0,
      },
    };
    const controller: TerminalAppController = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      start: async () => true,
      steer: async () => true,
      followUp: async () => true,
      respondApproval: async () => undefined,
      cancel: async () => undefined,
      openSessionPicker: async () => undefined,
      openSessionLineage: async () => undefined,
      searchSessions: () => undefined,
      searchSessionCatalog: async () => undefined,
      moveSessionSelection: () => undefined,
      moveSessionPage: async () => undefined,
      chooseSession: async () => false,
      closeSessionPicker: () => undefined,
      newSession: () => true,
      forkSession: async () => true,
      recoverSession: async () => undefined,
      prepareDeliveryRecovery: () => undefined,
      refreshSessionTranscript: async () => true,
      openArtifact: async () => true,
      nextArtifactPage: async () => true,
      previousArtifactPage: () => true,
      closeArtifact: () => undefined,
      openApprovalGrants: async () => undefined,
      moveApprovalGrantSelection: () => undefined,
      revokeSelectedApprovalGrant: async () => false,
      closeApprovalGrants: () => undefined,
    };
    style = SyntaxStyle.fromTheme([]);
    treeSitter = new MockTreeSitterClient();
    const rendered = await testRender(
      <TerminalApp
        controller={controller}
        syntaxStyle={style}
        treeSitterClient={treeSitter}
        onExit={() => undefined}
      />,
      { width: 110, height: 34 },
    );
    destroy = () => rendered.renderer.destroy();

    const frame = await rendered.waitForFrame(
      (candidate) => candidate.includes("ARTIFACT EVIDENCE 1"),
      { maxPasses: 30 },
    );
    expect(frame).toContain("STDOUT · page 1/1 · UTF8");
    expect(frame).toContain("fetched bytes 0-18 · displayed bytes 0-18");
    expect(frame).toContain("line one");
    expect(frame).toContain("\\u{1B}[31m");
    expect(frame).toContain("Esc close · ←/p previous · →/n next · end of artifact");
  });

  test("renders every digest-verified approval argument in a bounded scroller", async () => {
    const rawArguments = JSON.stringify({
      path: "src/Unsafe\u202EName.java",
      content: "x".repeat(12_000),
    });
    const advertisedSha256 = new Bun.CryptoHasher("sha256")
      .update(rawArguments)
      .digest("hex");
    const inspection = inspectApprovalArguments(rawArguments, advertisedSha256);
    const snapshot: TerminalSnapshot = {
      ...terminalSnapshot(),
      phase: "running",
      authoritativeFinal: "",
      approval: {
        approvalId: "approval-inspection",
        toolName: "apply_patch",
        description: "Apply a precondition-bound workspace patch",
        policy: "human-exact-call",
        expiresAt: "2026-08-11T12:00:00Z",
        argumentsJson: inspection.displayText,
        argumentsCharacters: inspection.rawCharacters,
        argumentsBytes: inspection.totalBytes,
        argumentsSha256: inspection.sha256,
        digestVerified: true,
        escapedCharacters: inspection.escapedCharacters,
        effect: "WRITE · MEDIUM · NONE · MANUAL",
        summary: "apply_patch · 12,056 bytes 参数",
        targets: [],
        cautions: [],
        presentation: {
          kind: "apply-patch",
          argumentsBytes: inspection.totalBytes,
          affectedFiles: 1,
          testFiles: 0,
          hiddenFiles: 0,
        },
        sessionGrant: {
          scopeId: `grant_${"a".repeat(32)}`,
          kind: "TOOL",
          label: "All apply_patch calls in this Runtime Session",
          lifetime: "RUNTIME_SESSION",
        },
        projectGrant: {
          scopeId: `grant_${"b".repeat(32)}`,
          kind: "TOOL",
          label: "All apply_patch calls in this canonical workspace",
          lifetime: "PROJECT",
        },
      },
    };
    let cancelled = 0;
    const decisions: Array<readonly [string, string]> = [];
    const controller: TerminalAppController = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      start: async () => true,
      steer: async () => true,
      followUp: async () => true,
      respondApproval: async (outcome, scope = "ONCE") => {
        decisions.push([outcome, scope]);
      },
      cancel: async () => { cancelled++; },
      openSessionPicker: async () => undefined,
      openSessionLineage: async () => undefined,
      searchSessions: () => undefined,
      searchSessionCatalog: async () => undefined,
      moveSessionSelection: () => undefined,
      moveSessionPage: async () => undefined,
      chooseSession: async () => false,
      closeSessionPicker: () => undefined,
      newSession: () => true,
      forkSession: async () => true,
      recoverSession: async () => undefined,
      prepareDeliveryRecovery: () => undefined,
      refreshSessionTranscript: async () => true,
      openArtifact: async () => true,
      nextArtifactPage: async () => true,
      previousArtifactPage: () => true,
      closeArtifact: () => undefined,
      openApprovalGrants: async () => undefined,
      moveApprovalGrantSelection: () => undefined,
      revokeSelectedApprovalGrant: async () => false,
      closeApprovalGrants: () => undefined,
    };
    style = SyntaxStyle.fromTheme([]);
    treeSitter = new MockTreeSitterClient();
    const rendered = await testRender(
      <TerminalApp
        controller={controller}
        syntaxStyle={style}
        treeSitterClient={treeSitter}
        onExit={() => undefined}
      />,
      { width: 110, height: 34 },
    );
    destroy = () => rendered.renderer.destroy();

    const frame = await rendered.waitForFrame(
      (candidate) => candidate.includes("EXACT ARGUMENTS VERIFIED"),
      { maxPasses: 30 },
    );
    expect(frame).toContain(`${inspection.totalBytes} UTF-8 bytes`);
    expect(frame).toContain("src/Unsafe\\u{202E}Name.java");
    expect(frame).not.toContain("\u202E");
    expect(frame).toContain("reversible terminal escapes=1 · ↑/↓ scroll");
    expect(frame).toContain("[a] once");
    expect(frame).toContain("[s] Runtime Session");
    expect(frame).toContain("[p] this workspace always");
    await act(async () => {
      rendered.mockInput.pressKey("a", { ctrl: true });
      rendered.mockInput.pressKey("c", { ctrl: true });
      rendered.mockInput.pressKey("p");
      await Promise.resolve();
    });
    expect(cancelled).toBe(1);
    expect(decisions).toEqual([["APPROVED", "PROJECT"]]);
  });

  test("renders and revokes exact Runtime and project permissions", async () => {
    const snapshot: TerminalSnapshot = {
      ...terminalSnapshot(),
      authoritativeFinal: "",
      approvalGrants: {
        sessionId: "session-opaque",
        selectedIndex: 1,
        grants: [{
          scopeId: `grant_${"1".repeat(32)}`,
          kind: "TOOL",
          label: "All apply_patch calls in this Runtime Session",
          actor: "terminal-test",
          grantedAt: new Date().toISOString(),
          lifetime: "RUNTIME_SESSION",
        }, {
          scopeId: `grant_${"2".repeat(32)}`,
          kind: "EXACT_CALL",
          label: "run_command with exact arguments",
          actor: "terminal-test",
          grantedAt: new Date().toISOString(),
          lifetime: "PROJECT",
        }],
      },
    };
    let revocations = 0;
    const controller: TerminalAppController = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      start: async () => true,
      steer: async () => true,
      followUp: async () => true,
      respondApproval: async () => undefined,
      cancel: async () => undefined,
      openSessionPicker: async () => undefined,
      openSessionLineage: async () => undefined,
      searchSessions: () => undefined,
      searchSessionCatalog: async () => undefined,
      moveSessionSelection: () => undefined,
      moveSessionPage: async () => undefined,
      chooseSession: async () => false,
      closeSessionPicker: () => undefined,
      newSession: () => true,
      forkSession: async () => true,
      recoverSession: async () => undefined,
      prepareDeliveryRecovery: () => undefined,
      refreshSessionTranscript: async () => true,
      openArtifact: async () => true,
      nextArtifactPage: async () => true,
      previousArtifactPage: () => true,
      closeArtifact: () => undefined,
      openApprovalGrants: async () => undefined,
      moveApprovalGrantSelection: () => undefined,
      revokeSelectedApprovalGrant: async () => { revocations++; return true; },
      closeApprovalGrants: () => undefined,
    };
    style = SyntaxStyle.fromTheme([]);
    treeSitter = new MockTreeSitterClient();
    const rendered = await testRender(
      <TerminalApp
        controller={controller}
        syntaxStyle={style}
        treeSitterClient={treeSitter}
        onExit={() => undefined}
      />,
      { width: 110, height: 34 },
    );
    destroy = () => rendered.renderer.destroy();

    const frame = await rendered.waitForFrame(
      (candidate) => candidate.includes("WORKSPACE PERMISSIONS"),
      { maxPasses: 30 },
    );
    expect(frame).toContain("2 active");
    expect(frame).toContain("Project grants persist only for this canonical workspace");
    expect(frame).toContain("PROJECT · EXACT_CALL · run_command with exact arguments");
    expect(frame).toContain(`scope=grant_${"2".repeat(32)}`);
    expect(frame).toContain("[r] revoke exactly this permission");
    await act(async () => {
      rendered.mockInput.pressKey("r");
      await Promise.resolve();
    });
    expect(revocations).toBe(1);
  });

  test.each([
    ["wide Chinese character", "商", 2],
    ["combining character", "e\u0301", 1],
  ] as const)("preserves unselected text when replacing a %s at the paste limit", async (_, selected, endColumn) => {
    const rendered = await renderDeliverySnapshot(terminalSnapshot());
    const editor = rendered.renderer.currentFocusedEditor!;
    await act(async () => {
      editor.setText(selected + "Z");
      editor.setSelection(0, endColumn);
      expect(editor.getSelectedText()).toBe(selected);
      await rendered.mockInput.pasteBracketedText("x".repeat(MAX_COMPOSER_CHARACTERS));
    });
    expect(editor.plainText.endsWith("Z")).toBeTrue();
    expect(editor.plainText.length).toBe(MAX_COMPOSER_CHARACTERS);
  });

  test.each(["steer", "followUp"] as const)("keeps the next draft when a %s receipt arrives after completion", async (kind) => {
    let snapshot: TerminalSnapshot = { ...terminalSnapshot(), phase: "running", authoritativeFinal: "" };
    let notify!: () => void;
    let acknowledge!: (accepted: boolean) => void;
    const starts: string[] = [];
    const rendered = await renderDeliverySnapshot(snapshot, { width: 100, height: 35 }, {
      subscribe: (listener) => { notify = listener; return () => undefined; },
      getSnapshot: () => snapshot,
      [kind]: () => new Promise<boolean>((resolve) => { acknowledge = resolve; }),
      start: async (prompt) => { starts.push(prompt); return true; },
    });
    const editor = rendered.renderer.currentFocusedEditor!;
    await act(async () => {
      await rendered.mockInput.typeText("Check this change");
      rendered.mockInput.pressEnter({ meta: kind === "followUp" });
      await rendered.flush();
    });
    expect(acknowledge).toBeFunction();

    await act(async () => {
      snapshot = { ...snapshot, revision: snapshot.revision + 1, phase: "ready" };
      notify();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockMouse.click(editor.x + 20, editor.y);
      await rendered.mockInput.typeText(" again");
      rendered.mockInput.pressEnter();
      await rendered.flush();
    });
    expect(editor.plainText).toBe("Check this change again");
    expect(starts).toEqual([]);

    await act(async () => { acknowledge(true); await rendered.flush(); });
    expect(rendered.renderer.currentFocusedEditor?.plainText).toBe("Check this change again");
    await act(async () => { rendered.mockInput.pressEnter(); await rendered.flush(); });
    expect(starts).toEqual(["Check this change again"]);
  });

  test("keeps instructions typed while the recovery branch is being prepared", async () => {
    let release!: (draft: string) => void;
    const starts: string[] = [];
    const rendered = await renderDeliverySnapshot(terminalSnapshot(), { width: 100, height: 35 }, {
      recoverSession: () => new Promise<string>(resolve => { release = resolve; }),
      start: async prompt => { starts.push(prompt); return true; },
    });
    await rendered.waitForFrame(frame => frame.includes("Describe the coding task"));
    await act(async () => {
      await rendered.mockInput.typeText("/recover");
      rendered.mockInput.pressEnter();
      await rendered.flush();
    });
    expect(release).toBeFunction();
    await rendered.renderOnce();
    const editor = rendered.renderer.root.findDescendantById("longo-composer-editor")!;
    await act(async () => {
      await rendered.mockMouse.click(editor.x + 2, editor.y);
      await rendered.mockInput.typeText("Inspect the last test first");
      await rendered.flush();
    });
    expect(rendered.renderer.currentFocusedEditor?.plainText).toBe("Inspect the last test first");
    await act(async () => { release("Suggested recovery draft"); await rendered.flush(); });
    expect(rendered.renderer.currentFocusedEditor?.plainText).toBe("Inspect the last test first");
    await act(async () => { rendered.mockInput.pressEnter(); await rendered.flush(); });
    expect(starts).toEqual(["Inspect the last test first"]);
  });

  test("preserves multiline steering and sanitized paste before exact submission", async () => {
    const snapshot = { ...terminalSnapshot(), phase: "running" as const, authoritativeFinal: "" };
    const steering: string[] = [];
    const followUps: string[] = [];
    const controller: TerminalAppController = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      start: async () => true,
      steer: async (text) => {
        steering.push(text);
        return true;
      },
      followUp: async (text) => {
        followUps.push(text);
        return true;
      },
      respondApproval: async () => undefined,
      cancel: async () => undefined,
      openSessionPicker: async () => undefined,
      openSessionLineage: async () => undefined,
      searchSessions: () => undefined,
      searchSessionCatalog: async () => undefined,
      moveSessionSelection: () => undefined,
      moveSessionPage: async () => undefined,
      chooseSession: async () => false,
      closeSessionPicker: () => undefined,
      newSession: () => true,
      forkSession: async () => true,
      recoverSession: async () => undefined,
      prepareDeliveryRecovery: () => undefined,
      refreshSessionTranscript: async () => true,
      openArtifact: async () => true,
      nextArtifactPage: async () => true,
      previousArtifactPage: () => true,
      closeArtifact: () => undefined,
      openApprovalGrants: async () => undefined,
      moveApprovalGrantSelection: () => undefined,
      revokeSelectedApprovalGrant: async () => false,
      closeApprovalGrants: () => undefined,
    };
    style = SyntaxStyle.fromTheme([]);
    treeSitter = new MockTreeSitterClient();
    const rendered = await testRender(
      <TerminalApp
        controller={controller}
        syntaxStyle={style}
        treeSitterClient={treeSitter}
        onExit={() => undefined}
      />,
      { width: 110, height: 34, otherModifiersMode: true },
    );
    destroy = () => rendered.renderer.destroy();

    await act(async () => {
      await rendered.mockInput.typeText("Keep the API stable");
      rendered.mockInput.pressEnter({ shift: true });
      await rendered.mockInput.typeText("across modules");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await rendered.waitForFrame(
      (frame) => frame.includes("Shift+Enter/Ctrl+J newline") && !frame.includes("Keep the API stable"),
      { maxPasses: 30 },
    );
    await act(async () => {
      await rendered.mockInput.pasteBracketedText(
        "Then run \u001b[31mintegration\u001b[0m\r\ntests",
      );
      rendered.mockInput.pressEnter({ meta: true });
      await Promise.resolve();
      await rendered.flush();
    });

    expect(steering).toEqual(["Keep the API stable\nacross modules"]);
    expect(followUps).toEqual(["Then run integration\ntests"]);
  });

  test.each(["lineage", "recent", "limited", "workspace-limited"] as const)("renders the %s Session picker with its navigation controls", async (scenario) => {
    const mode = scenario === "lineage" ? "lineage" : "recent";
    const moves: number[] = [];
    let catalogSearches = 0;
    const base = terminalSnapshot();
    const rootId = "session_00000000-0000-0000-0000-000000000001";
    const recentId = "session_00000000-0000-0000-0000-000000000002";
    const olderId = "session_00000000-0000-0000-0000-000000000003";
    const sessions = [{
      sessionId: rootId,
      title: "Root product task",
      updatedAt: new Date(Date.now() - 172_800_000).toISOString(),
      messageCount: 2,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      completion: "COMPLETED" as const,
      continuation: "NORMAL" as const,
      forkedFromSessionId: "",
      forkedFromVersion: 0,
      taskOutcome: "CHANGES_READY" as const,
      executionEnvironment: "LOCAL" as const,
    }, {
      sessionId: recentId,
      title: "Fix the strict protocol",
      updatedAt: new Date().toISOString(),
      messageCount: 4,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      completion: "COMPLETED" as const,
      continuation: "NORMAL" as const,
      forkedFromSessionId: rootId,
      forkedFromVersion: 2,
      taskOutcome: "ANSWERED" as const,
      executionEnvironment: "LOCAL" as const,
    }, {
      sessionId: olderId,
      title: "Fix the strict protocol",
      updatedAt: new Date(Date.now() - 86_400_000).toISOString(),
      messageCount: 2,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "high",
      maxOutputTokens: 65_536,
      completion: "COMPLETED" as const,
      continuation: "NORMAL" as const,
      forkedFromSessionId: recentId,
      forkedFromVersion: 4,
      taskOutcome: "ANSWERED" as const,
      executionEnvironment: "LOCAL" as const,
    }];
    const snapshot: TerminalSnapshot = {
      ...base,
      phase: "ready",
      authoritativeFinal: "",
      sessionPicker: {
        mode,
        ...(mode === "recent" ? { page: { cursors: ["", "host_2"], nextCursor: "host_3", loading: false }, catalogSearch: scenario === "limited" || scenario === "workspace-limited"
          ? { state: "complete" as const, scope: scenario === "limited" ? "catalog" as const : "workspace" as const, sessions: [], returned: 100, total: 104, truncated: true }
          : { state: "available" as const } } : {}),
        query: "",
        sessions,
        filtered: scenario === "limited" ? [] : sessions,
        selectedIndex: 2,
        selectedSessionId: olderId,
        rootSessionId: rootId,
        totalSessions: 4,
        truncated: true,
        depthBySessionId: {
          [rootId]: 0,
          [recentId]: 1,
          [olderId]: 2,
        },
      },
    };
    const controller: TerminalAppController = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      start: async () => true,
      steer: async () => true,
      followUp: async () => true,
      respondApproval: async () => undefined,
      cancel: async () => undefined,
      openSessionPicker: async () => undefined,
      openSessionLineage: async () => undefined,
      searchSessions: () => undefined,
      searchSessionCatalog: async () => { catalogSearches++; },
      moveSessionSelection: () => undefined,
      moveSessionPage: async (direction) => { moves.push(direction); },
      chooseSession: async () => true,
      closeSessionPicker: () => undefined,
      newSession: () => true,
      forkSession: async () => true,
      recoverSession: async () => undefined,
      prepareDeliveryRecovery: () => undefined,
      refreshSessionTranscript: async () => true,
      openArtifact: async () => true,
      nextArtifactPage: async () => true,
      previousArtifactPage: () => true,
      closeArtifact: () => undefined,
      openApprovalGrants: async () => undefined,
      moveApprovalGrantSelection: () => undefined,
      revokeSelectedApprovalGrant: async () => false,
      closeApprovalGrants: () => undefined,
    };
    style = SyntaxStyle.fromTheme([]);
    treeSitter = new MockTreeSitterClient();
    const rendered = await testRender(
      <TerminalApp
        controller={controller}
        syntaxStyle={style}
        treeSitterClient={treeSitter}
        onExit={() => undefined}
      />,
      { width: 110, height: 34 },
    );
    destroy = () => rendered.renderer.destroy();

    const frame = await rendered.waitForFrame(
      (candidate) => candidate.includes(mode === "lineage" ? "SESSION BRANCH FAMILY" : "RESUME PROJECT SESSION"),
      { maxPasses: 30 },
    );
    if (scenario === "workspace-limited") {
      expect(frame).toContain("first 100 of 104 matches in this project");
      return;
    }
    if (scenario === "limited") {
      expect(frame).toContain("first 100 of 104 catalog hits");
      expect(frame).toContain("No current-project sessions in the returned matches");
      expect(frame).not.toContain("Exact session:");
      return;
    }
    if (mode === "recent") {
      expect(frame).toContain("Page 2 · 3 of 4 sessions · PgUp newer · PgDn older");
      expect(frame).toContain("Search this page");
      expect(frame).toContain("Ctrl+F search all pages");
      await act(async () => {
        rendered.mockInput.pressKey("f", { ctrl: true });
        rendered.mockInput.pressKey("\x1b[6~");
        rendered.mockInput.pressKey("\x1b[5~");
        await rendered.flush();
      });
      expect(moves).toEqual([1, -1]);
      expect(catalogSearches).toBe(1);
      return;
    }
    expect(frame).toContain("3 of 4 related sessions");
    expect(frame).toContain("current ancestry is complete");
    expect(frame).toContain("◆ ID session_00…0000000001 · Root product task");
    expect(frame).toContain("Fix the strict protocol");
    expect(frame).toContain("└─ ID session_00…0000000002 · Fix the strict protocol");
    expect(frame).toContain("└─ ID session_00…0000000003 · Fix the strict protocol");
    expect(frame).toContain(`Exact session: ${olderId}`);
    expect(frame).toContain("CURRENT");
    expect(frame).toContain("Search words: title, exact ID, model, mode or status");
    expect(frame).toContain("deepseek/deepseek-v4-pro:high");
  });

  test("submits another task from ready and exits only through an explicit command", async () => {
    const snapshot = terminalSnapshot();
    const starts: string[] = [];
    const deliveries: Array<"workspace-change" | undefined> = [];
    let releaseStart!: (accepted: boolean) => void;
    let exits = 0;
    let newSessions = 0;
    const forks: Array<readonly [string, number]> = [];
    let historyRefreshes = 0;
    const branchQueries: string[] = [];
    const recoveries: string[] = [];
    let permissionOpens = 0;
    const controller: TerminalAppController = {
      subscribe: () => () => undefined,
      getSnapshot: () => snapshot,
      start: async (prompt, delivery) => { deliveries.push(delivery); starts.push(prompt); return new Promise<boolean>((resolve) => { releaseStart = resolve; }); },
      steer: async () => true,
      followUp: async () => true,
      respondApproval: async () => undefined,
      cancel: async () => undefined,
      openSessionPicker: async () => undefined,
      openSessionLineage: async (query = "") => { branchQueries.push(query); },
      searchSessions: () => undefined,
      searchSessionCatalog: async () => undefined,
      moveSessionSelection: () => undefined,
      moveSessionPage: async () => undefined,
      chooseSession: async () => false,
      closeSessionPicker: () => undefined,
      newSession: () => { newSessions++; return true; },
      forkSession: async (profile = "INHERIT", sourceVersion = -1) => {
        forks.push([profile, sourceVersion]);
        return true;
      },
      recoverSession: async (profile = "INHERIT") => {
        recoveries.push(profile);
        return undefined;
      },
      prepareDeliveryRecovery: () => undefined,
      refreshSessionTranscript: async () => { historyRefreshes++; return true; },
      openArtifact: async () => true,
      nextArtifactPage: async () => true,
      previousArtifactPage: () => true,
      closeArtifact: () => undefined,
      openApprovalGrants: async () => { permissionOpens++; },
      moveApprovalGrantSelection: () => undefined,
      revokeSelectedApprovalGrant: async () => false,
      closeApprovalGrants: () => undefined,
    };
    style = SyntaxStyle.fromTheme([]);
    treeSitter = new MockTreeSitterClient();
    const rendered = await testRender(
      <TerminalApp
        controller={controller}
        syntaxStyle={style}
        treeSitterClient={treeSitter}
        onExit={() => { exits++; }}
      />,
      { width: 110, height: 34, otherModifiersMode: true },
    );
    destroy = () => rendered.renderer.destroy();

    await act(async () => {
      await rendered.mockInput.typeText("Run the next verification task");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    const pendingFrame = await rendered.waitForFrame((frame) => frame.includes("Run the next verification task"));
    expect(pendingFrame).toContain("Run the next verification task");
    await act(async () => { rendered.mockInput.pressEnter(); await rendered.flush(); });
    expect(starts).toHaveLength(1);
    await act(async () => { releaseStart(true); await rendered.flush(); });
    await rendered.waitForFrame(
      (frame) => !frame.includes("Run the next verification task"),
      { maxPasses: 30 },
    );
    await act(async () => {
      await rendered.mockInput.typeText("/implement");
      rendered.mockInput.pressEnter();
      await rendered.flush();
    });
    await rendered.waitForFrame(frame => frame.includes("Use /implement <task>"));
    expect(starts).toHaveLength(1);
    await act(async () => {
      await rendered.mockInput.typeText(" Fix the invoice");
      rendered.mockInput.pressEnter();
      await rendered.flush();
    });
    expect(starts.at(-1)).toBe("Fix the invoice");
    expect(deliveries).toEqual([undefined, "workspace-change"]);
    await act(async () => { releaseStart(true); await rendered.flush(); });
    await act(async () => {
      await rendered.mockInput.typeText("/fork --at 0");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await rendered.waitForFrame(
      (frame) => frame.includes("Invalid /fork; use /fork [--at N] [--current-model-profile]"),
      { maxPasses: 30 },
    );
    expect(forks).toHaveLength(0);
    await act(async () => {
      rendered.mockInput.pressKey("a", { super: true });
      rendered.mockInput.pressBackspace();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/new");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/fork");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/fork --current-model-profile");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/fork --at 4 --current-model-profile");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/history");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/recover --current-model-profile");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/branches protocol");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/permissions");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    await act(async () => {
      await rendered.mockInput.typeText("/exit");
      rendered.mockInput.pressEnter();
      await Promise.resolve();
      await rendered.flush();
    });
    expect(starts).toEqual(["Run the next verification task", "Fix the invoice"]);
    expect(newSessions).toBe(1);
    expect(forks).toEqual([
      ["INHERIT", -1],
      ["CURRENT", -1],
      ["CURRENT", 4],
    ]);
    expect(historyRefreshes).toBe(1);
    expect(recoveries).toEqual(["CURRENT"]);
    expect(branchQueries).toEqual(["protocol"]);
    expect(permissionOpens).toBe(1);
    expect(exits).toBe(1);
  });
});

function completedDeliverySnapshot(): TerminalSnapshot {
  return {
    ...terminalSnapshot(),
    deliveryEvidence: {
      runId: "run-opaque",
      status: "COMPLETED",
      reasonCode: "code.completed",
      explanation: "Current changes have current verification",
      runtimeTermination: "COMPLETED",
      eventProjectionComplete: true,
      changeCount: 1,
      changeEvidenceTruncated: false,
      verification: {
        required: true,
        relation: "CURRENT",
        kind: "MAVEN",
        commandDigest: "b".repeat(64),
        workspaceDigest: "c".repeat(64),
        currentWorkspaceDigest: "c".repeat(64),
        scopeComplete: true,
        evidenceComplete: true,
        admitted: true,
        attempts: [],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [{
          mechanism: "HOST_PROCESS",
          boundary: "UNCONFINED",
        }],
        complete: true,
      },
      usage: {
        inputTokens: "1200",
        outputTokens: "340",
        cost: "0",
        inputTokensReported: true,
        outputTokensReported: true,
        costReported: false,
        complete: false,
      },
      artifacts: [{
        uri: "artifact://0123456789abcdef0123456789abcdef",
        stream: "stderr",
        toolCallId: "command-1",
        digest: "d".repeat(64),
        sizeBytes: 4096,
        truncated: true,
      }],
      approvalReceipts: [],
      changeEntries: [{
        path: "src/Unsafe\u202EName.java",
        baselineDigest: "b".repeat(64),
        digest: "a".repeat(64),
        additions: -1,
        deletions: -1,
        patchUri: "",
        patchDigest: "",
        patchBytes: 0,
        patchAvailable: false,
        unavailableReasonCode: "diff.patch-unavailable",
        unavailableReason: "fixture patch unavailable",
      }],
      diffState: "COMPLETE",
      diffDiagnostic: "",
    },
  };
}

async function renderDeliverySnapshot(
  snapshot: TerminalSnapshot,
  size = { width: 110, height: 48 },
  overrides: Partial<TerminalAppController> = {},
) {
  const controller: TerminalAppController = {
    subscribe: () => () => undefined,
    getSnapshot: () => snapshot,
    start: async () => true,
    steer: async () => true,
    followUp: async () => true,
    respondApproval: async () => undefined,
    cancel: async () => undefined,
    openSessionPicker: async () => undefined,
    openSessionLineage: async () => undefined,
    searchSessions: () => undefined,
    searchSessionCatalog: async () => undefined,
    moveSessionSelection: () => undefined,
    moveSessionPage: async () => undefined,
    chooseSession: async () => false,
    closeSessionPicker: () => undefined,
    newSession: () => true,
    forkSession: async () => true,
    recoverSession: async () => undefined,
    prepareDeliveryRecovery: () => undefined,
    refreshSessionTranscript: async () => true,
    openArtifact: async () => true,
    nextArtifactPage: async () => true,
    previousArtifactPage: () => true,
    closeArtifact: () => undefined,
    openApprovalGrants: async () => undefined,
    moveApprovalGrantSelection: () => undefined,
    revokeSelectedApprovalGrant: async () => false,
    closeApprovalGrants: () => undefined,
    ...overrides,
  };
  style = SyntaxStyle.fromTheme([]);
  treeSitter = new MockTreeSitterClient();
  const rendered = await testRender(
    <TerminalApp
      controller={controller}
      syntaxStyle={style}
      treeSitterClient={treeSitter}
      onExit={() => undefined}
    />,
    size,
  );
  destroy = () => rendered.renderer.destroy();
  await act(async () => {
    treeSitter?.resolveAllHighlightOnce();
    await Promise.resolve();
  });
  return rendered;
}

function terminalSnapshot(): TerminalSnapshot {
  return {
    revision: 10,
    phase: "ready",
    runtimeVersion: "runtime-1",
    sessionId: "session-opaque",
    sessionCompletion: "COMPLETED",
    recoveryPrepared: false,
    deliveryRecoveryPrepared: false,
    runId: "run-opaque",
    sequence: 9,
    steerAvailable: true,
    followUpAvailable: true,
    conversation: [{
      id: "user-run-previous",
      role: "user",
      content: "Previous verified task",
      verified: false,
      restored: false,
      sanitized: false,
      truncated: false,
    }, {
      id: "assistant-committed",
      role: "assistant",
      content: "Previously committed answer",
      verified: false,
      restored: true,
      sanitized: true,
      truncated: false,
      sourceSequence: 7,
    }],
    conversationTruncated: false,
    activities: [{
      id: "event-1",
      type: "tool/finished",
      title: "tool/finished verify",
      detail: "exitCode=0",
      authoritative: true,
      occurredAt: "2026-08-09T10:00:00Z",
    }],
    streamingAssistant: "provisional",
    streamingTruncated: false,
    authoritativeFinal: "Digest-verified answer",
    authoritativeFinalTruncated: false,
    terminalType: "run/completed",
    terminalReason: "code.completed",
    usage: {
      inputTokens: "12",
      outputTokens: "3",
      cost: "0.0042",
      inputTokensReported: true,
      outputTokensReported: true,
      costReported: true,
      complete: true,
    },
    diagnostic: "",
  };
}
