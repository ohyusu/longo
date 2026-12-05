import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { unknownProviderUsageFixture } from "@/projection/fixtures/provider-usage-fixtures";
import { createWorkbenchFixture, occurredAt } from "./workbench-base-fixture";
export { createWorkbenchFixture } from "./workbench-base-fixture";

export function createPagedTaskDirectoryFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  return {
    ...base,
    sessionDirectory: {
      ...base.sessionDirectory,
      activeTotal: base.sessions.length + 1,
      activeNextCursor: "fixture-page-2",
    },
  };
}

export function createRunningWorkbenchFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  const activeStartedAt = new Date(Date.now() - 12_000).toISOString();
  return {
    ...base,
    revision: base.revision + 1,
    phase: "running",
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? {
          ...session,
          phase: "running" as const,
          // An already accepted pending input is Runtime work, not a request
          // for human attention. Keep the fixture aligned with run/started.
          workThreadState: "working" as const,
          taskOutcome: "unavailable" as const,
        }
      : session),
    verification: {
      status: "idle",
      summary: "",
      required: false,
      relation: "NONE",
      kind: "NONE",
      commandDigest: "",
      workspaceDigest: "",
      currentWorkspaceDigest: "",
      scopeComplete: false,
      evidenceComplete: false,
      artifacts: [],
      attempts: [],
    },
    committedRows: [
      ...base.committedRows.filter((row) => row.kind !== "approval"),
      {
        id: "work-active-exploration",
        kind: "work-group",
        sessionId: base.selectedSessionId,
        runId: "run-active",
        occurredAt: activeStartedAt,
        label: "",
        labelCopy: { key: "timeline.exploring" },
        status: "active",
        operations: [{
          id: "read-files-active",
          kind: "read",
          label: "read_files",
          labelCopy: { key: "timeline.tool.readFiles" },
          primaryPath: "",
          summary: "",
          summaryCopy: { key: "timeline.filesRead", variables: { count: 4 } },
          status: "active",
          // Keep visual/performance fixtures shaped like the authoritative
          // read_files presentation. Otherwise product reviews see a generic
          // spinner even though real Tool input projects bounded file detail.
          smallFacts: [
            "product/clients/web/src/product/shell/workbench.tsx",
            "product/clients/web/src/product/timeline/timeline-row-view.tsx",
            "product/clients/web/test/e2e/workbench.spec.ts",
            "product/clients/web/test/timeline-row-language.test.tsx",
          ],
          artifactRefs: [],
        }],
      },
    ],
    pendingInputs: [{
      id: "msg-follow-up-1",
      sessionId: base.selectedSessionId,
      runId: "run-active",
      occurredAt: activeStartedAt,
      placement: "follow-up",
      status: "pending",
      revision: 1,
      preview: "完成当前修复后，再检查同类重试逻辑是否存在相同问题。",
      truncated: false,
      unsafeCharactersReplaced: false,
    }],
    pendingApprovals: [],
  };
}

export function createProviderRejectedFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  const selected = base.sessions.find((session) => session.id === base.selectedSessionId);
  if (selected === undefined) return base;
  return {
    ...base,
    phase: "failed",
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? {
          ...session,
          phase: "failed",
          taskOutcome: "incomplete",
          workThreadState: "needs-you",
          continuation: "RECOVERY_REQUIRED",
        }
      : session),
    changes: [],
    verification: {
      ...base.verification, status: "idle", required: false, relation: "NONE",
      summary: "", authoritativeSummary: "", reasonCode: "", artifacts: [], attempts: [],
    },
    pendingApprovals: [],
    committedRows: [...base.committedRows.filter((row) => row.kind === "user-prompt"), {
      id: "provider-rejected", kind: "notice", sessionId: base.selectedSessionId!,
      runId: "provider-rejected-run", occurredAt, tone: "warning", title: "", detail: "",
      titleCopy: { key: "runtime.failure.credentials" },
      detailCopy: { key: "runtime.failure.credentials.detail" },
      action: "configure-provider",
      actionProvider: "deepseek",
    }, {
      id: `recovery-required:${selected.id}`,
      kind: "recovery",
      sessionId: selected.id,
      runId: "",
      occurredAt: selected.updatedAt,
      title: "",
      titleCopy: { key: "timeline.recovery.requiredTitle" },
      summary: "",
      summaryCopy: { key: "timeline.recovery.requiredSummary" },
      status: "available",
      prepareAvailable: true,
    }],
  };
}

export function createRateLimitedFixture(): ProjectionSnapshot {
  const base = createRunningWorkbenchFixture();
  return { ...base, pendingInputs: [], committedRows: base.committedRows.filter((row) => row.kind === "user-prompt"),
    modelActivity: { runId: "run-active", phase: "retrying", startedAt: new Date().toISOString(),
      lastProgressAt: new Date().toISOString(), retryPhase: "backoff", retryAttempt: 2, retryMaxAttempts: 3,
      retryReason: "rate-limit", retryDelayMillis: 120_000 } };
}

export function createQuestionWorkbenchFixture(): ProjectionSnapshot {
  const base = createRunningWorkbenchFixture();
  const { modelActivity: _modelActivity, ...settledBase } = base;
  const question = {
    id: "question:question-call-1",
    kind: "question" as const,
    sessionId: base.selectedSessionId,
    runId: "run-1",
    occurredAt: "2026-08-15T08:13:00Z",
    interactionId: "question:question-call-1",
    question: "这次修复应该保持现有重试次数，还是同时调整为最多 5 次？",
    options: ["保持现有重试次数", "调整为最多 5 次"],
    allowFreeText: true,
    expiresAt: "2026-08-15T09:08:00Z",
    status: "pending" as const,
  };
  return {
    ...settledBase,
    revision: base.revision + 1,
    phase: "waiting-for-question",
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? { ...session, phase: "waiting-for-question" as const, workThreadState: "needs-you" as const }
      : session),
    committedRows: [
      ...base.committedRows.filter((row) => row.kind !== "work-group" || row.status !== "active"),
      question,
    ],
    pendingQuestions: [question],
  };
}

export function createLongApprovalFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  const command = `printf '${Array.from({ length: 260 }, (_, index) =>
    `segment-${index.toString(36).padStart(3, "0")}`).join(" ")}' > target/generated/approval-geometry.txt`;
  const expandApproval = (row: ProjectionSnapshot["committedRows"][number]) => row.kind === "approval"
    ? { ...row, command, summary: `$ ${command}` }
    : row;
  return {
    ...base,
    revision: base.revision + 1,
    committedRows: base.committedRows.map(expandApproval),
    pendingApprovals: base.pendingApprovals.map((row) => ({
      ...row,
      command,
      summary: `$ ${command}`,
    })),
  };
}

export function createMultiApprovalFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  const first = base.pendingApprovals[0];
  if (first === undefined) return base;
  const second = {
    ...first,
    id: "approval-2",
    approvalId: "approval-2",
    toolCallId: "call-approval-2",
    toolName: "apply_patch",
    title: "Agent 想修改两个文件",
    command: '{"files":["src/main/java/OrderService.java","src/test/java/OrderServiceTest.java"]}',
    argumentsSha256: "6".repeat(64),
    summary: "将修改 2 个文件",
    targets: [
      "src/main/java/OrderService.java",
      "src/test/java/OrderServiceTest.java",
    ],
    presentation: {
      kind: "apply-patch" as const,
      argumentsBytes: 256,
      affectedFiles: 2,
      testFiles: 1,
      hiddenFiles: 0,
    },
    sessionGrant: {
      ...first.sessionGrant!,
      scopeId: `grant_${"5".repeat(32)}`,
    },
    projectGrant: {
      ...first.projectGrant!,
      scopeId: `grant_${"4".repeat(32)}`,
    },
  };
  return {
    ...base,
    revision: base.revision + 1,
    pendingApprovals: [first, second],
  };
}

export function createSettledApprovalFixture(): ProjectionSnapshot {
  const base = createMultiApprovalFixture();
  const source = base.pendingApprovals.find((approval) => approval.toolName === "apply_patch");
  if (source === undefined) return base;
  const settled = {
    ...source,
    command: JSON.stringify({
      files: [{
        path: "src/main/java/OrderService.java",
        operation: "update",
        content: "SECRET_FULL_FILE_CONTENT_MUST_NOT_ENTER_TIMELINE_DOM",
      }],
    }),
    effect: "WORKSPACE_WRITE",
    summary: "apply_patch · 2 files",
    status: "approved" as const,
    executionStatus: "succeeded" as const,
    resolution: {
      sessionId: source.sessionId,
      runId: source.runId,
      turnId: "turn-settled-approval",
      toolCallId: source.toolCallId,
      approvalId: source.approvalId,
      toolName: source.toolName,
      argumentsSha256: source.argumentsSha256,
      effectKind: "WRITE" as const,
      policy: "compileflow.product.workspace-write/v1",
      requestExpiresAt: source.expiresAt,
      outcome: "APPROVED" as const,
      actor: "local-user",
      reason: "approval.reason.once",
      decidedAt: occurredAt,
      scope: "ONCE" as const,
      automatic: false,
      grantScopeId: "",
      grantKind: "" as const,
    },
  };
  return {
    ...base,
    revision: base.revision + 1,
    phase: "running",
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? { ...session, phase: "running", workThreadState: "working" }
      : session),
    committedRows: [
      ...base.committedRows.filter((row) => row.kind !== "approval"),
      settled,
    ],
    pendingApprovals: [],
  };
}

export function createUnknownDiagnosticFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  return {
    ...base,
    revision: base.revision + 1,
    selectedSessionId: "session-unknown",
    phase: "unknown",
    committedRows: [
      {
        id: "user-unknown",
        kind: "user-prompt",
        sessionId: "session-unknown",
        runId: "run-unknown",
        occurredAt,
        text: "继续核对模型工具调用后的执行结果。",
      },
      {
        id: "unknown:run-unknown",
        kind: "unknown",
        sessionId: "session-unknown",
        runId: "run-unknown",
        occurredAt,
        title: "",
        explanation: "",
        reasonCode: "code.operation-outcome-unknown",
        authoritativeExplanation: "At least one external operation or recovery outcome is unresolved",
        diagnosticCode: "DEEPSEEK_INVALID_STREAM_RESPONSE",
        diagnostic: "DeepSeek stream ended before a valid terminal response",
        evidence: [],
        reconcileAvailable: false,
      },
      {
        id: "recovery-required:session-unknown",
        kind: "recovery",
        sessionId: "session-unknown",
        runId: "",
        occurredAt,
        title: "",
        titleCopy: { key: "timeline.recovery.requiredTitle" },
        summary: "",
        summaryCopy: { key: "timeline.recovery.requiredSummary" },
        status: "available",
        prepareAvailable: true,
      },
    ],
    pendingApprovals: [],
    pendingInputs: [],
    changes: [],
    usage: unknownProviderUsageFixture(base.usage),
    verification: {
      ...base.verification,
      status: "partial",
      summary: "这项操作的最终结果暂时无法确认",
      reasonCode: "code.operation-outcome-unknown",
      authoritativeSummary: "At least one external operation or recovery outcome is unresolved",
      required: false,
      relation: "NONE",
      kind: "NONE",
      commandDigest: "",
      workspaceDigest: "",
      currentWorkspaceDigest: "",
      scopeComplete: true,
      evidenceComplete: true,
      artifacts: [],
      attempts: [],
    },
  };
}

export function createCodeMarkdownFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  return {
    ...base,
    revision: base.revision + 1,
    committedRows: base.committedRows.map((row) => row.kind === "assistant"
      ? {
          ...row,
          markdown: [
            "验证代码路径：",
            "",
            "```java",
            "record Receipt(String id) {}",
            "```",
            "",
            "[外部文档](https://example.com/review)",
            "[危险链接](javascript:alert(1))",
            "[本地文件](file:///Users/example/.ssh/id_ed25519)",
            "![跟踪像素](https://tracker.example/pixel.png)",
          ].join("\n"),
        }
      : row),
  };
}

export function createUnverifiedFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  return {
    ...base,
    revision: base.revision + 1,
    verification: {
      ...base.verification,
      status: "unverified",
      summary: "The workspace changed but no admitted verification covers it",
      reasonCode: "code.verification-required",
      authoritativeSummary: "The workspace changed but no admitted verification covers it",
      relation: "NONE",
      kind: "NONE",
      commandDigest: "",
      workspaceDigest: "",
      scopeComplete: true,
      evidenceComplete: true,
      attempts: [],
    },
  };
}

export function createPreparedRecoveryFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  const selected = base.sessions.find((session) => session.id === "session-current");
  if (selected === undefined) return base;
  return {
    ...base,
    revision: base.revision + 1,
    sessions: base.sessions.map((session) => session.id === selected.id
      ? { ...session, phase: "idle", continuation: "RECOVERY" }
      : session),
    selectedSessionId: selected.id,
    phase: "idle",
    committedRows: [{
      id: `recovery-prepared:${selected.id}`,
      kind: "recovery",
      sessionId: selected.id,
      runId: "",
      occurredAt: selected.updatedAt,
      title: "",
      titleCopy: { key: "timeline.recovery.preparedTitle" },
      summary: "",
      summaryCopy: { key: "timeline.recovery.preparedSummary" },
      status: "available",
      prepareAvailable: false,
    }],
    pendingApprovals: [],
  };
}

export function createActiveRecoveryFixture(): ProjectionSnapshot {
  const base = createPreparedRecoveryFixture();
  return {
    ...base,
    revision: base.revision + 1,
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? { ...session, phase: "running" }
      : session),
    phase: "running",
    committedRows: base.committedRows.filter((row) => row.kind !== "recovery"),
    modelActivity: {
      runId: "run-active-recovery",
      phase: "reasoning",
      startedAt: new Date().toISOString(),
      lastProgressAt: new Date().toISOString(),
      progressCharacters: 8_192,
    },
  };
}

export function createEmptyWorkbenchFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  return {
    ...base,
    revision: base.revision + 1,
    selectedSessionId: "",
    phase: "idle",
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? {
          ...session,
          phase: "completed" as const,
          taskOutcome: "changes-ready" as const,
          workThreadState: "ready-for-review" as const,
        }
      : session),
    effectiveMode: "workspace",
    committedRows: [],
    pendingApprovals: [],
    pendingInputs: [],
    taskBrief: {
      sessionId: "",
      revision: 0,
      objective: "",
      successCriteria: [],
      constraints: [],
      updatedAt: "",
    },
    changes: [],
    verification: {
      status: "idle",
      summary: "",
      required: false,
      relation: "NONE",
      kind: "NONE",
      commandDigest: "",
      workspaceDigest: "",
      currentWorkspaceDigest: "",
      scopeComplete: true,
      evidenceComplete: true,
      artifacts: [],
      attempts: [],
    },
  };
}

export function createChangesReadyFixture(): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  return {
    ...base,
    revision: base.revision + 1,
    phase: "completed",
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? {
          ...session,
          phase: "completed" as const,
          // The retained Java summary classifies the latest failed check
          // attempt independently of whether Review is currently open.
          taskOutcome: "changes-verification-failed" as const,
          workThreadState: "needs-you" as const,
        }
      : session),
    // A terminal, review-ready task cannot still present an unsettled approval
    // or a queued steering draft from the earlier running state. Keep the
    // visual fixture semantically coherent so product reviews do not optimize
    // against an impossible mixture of lifecycle states.
    committedRows: [
      ...base.committedRows.filter((row) => row.kind !== "approval"),
      {
        id: "assistant-final-check-failed",
        kind: "assistant",
        phase: "final",
        sessionId: base.selectedSessionId,
        runId: "run-1",
        occurredAt: "2026-08-15T08:14:00Z",
        streaming: false,
        sessionVersion: 6,
        markdown: "改动已完成，但有 1 项定向测试未通过。可以继续处理这个失败项。",
      },
    ],
    pendingApprovals: [],
    pendingInputs: [],
  };
}

export function createFileLinkFixture(): ProjectionSnapshot {
  const base = createChangesReadyFixture();
  return {
    ...base,
    committedRows: base.committedRows.map((row) => row.kind === "assistant" && row.phase === "final"
      ? { ...row, markdown: "查看 [OrderService.java](src/main/java/OrderService.java#L2) 中的改动。" }
      : row),
  };
}

export function createFixtureFilePreview(path: string, startLine: number) {
  const lines = ["final class OrderService {", "  void submit() {}", "}"];
  return {
    referenceId: `workspace-ref:${"c".repeat(64)}`, path, sha256: "c".repeat(64),
    totalBytes: new TextEncoder().encode(lines.join("\n")).length,
    startLine: Math.min(startLine, 4), endLine: 3, totalLines: 3, truncated: startLine > 1,
    content: lines.slice(startLine - 1).join("\n"),
  };
}

export function createInterruptedChangesFixture(): ProjectionSnapshot {
  const base = createChangesReadyFixture();
  const selected = base.sessions.find((session) => session.id === base.selectedSessionId);
  if (selected === undefined) return base;
  return {
    ...base,
    revision: base.revision + 1,
    phase: "partial",
    sessions: base.sessions.map((session) => session.id === selected.id
      ? {
          ...session,
          phase: "partial" as const,
          taskOutcome: "incomplete" as const,
          workThreadState: "needs-you" as const,
          continuation: "RECOVERY_REQUIRED" as const,
        }
      : session),
    committedRows: [...base.committedRows, {
      id: `recovery-required:${selected.id}`,
      kind: "recovery",
      sessionId: selected.id,
      runId: "",
      occurredAt: selected.updatedAt,
      title: "",
      titleCopy: { key: "timeline.recovery.requiredTitle" },
      summary: "",
      summaryCopy: { key: "timeline.recovery.requiredSummary" },
      status: "available",
      prepareAvailable: true,
    }],
  };
}

export function createDeliveryReadyFixture(): ProjectionSnapshot {
  const base = createChangesReadyFixture();
  return {
    ...base,
    revision: base.revision + 1,
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? {
          ...session,
          taskOutcome: "changes-ready" as const,
          workThreadState: "ready-for-review" as const,
        }
      : session),
    // Preserve the earlier failed command as history, then show the later
    // authoritative check that made this exact workspace state deliverable.
    // A green Review badge without this causal row makes the two surfaces
    // contradict each other and hides how the task recovered.
    committedRows: [...base.committedRows, {
      id: "verification-current-1",
      kind: "verification",
      sessionId: base.selectedSessionId,
      runId: "run-1",
      occurredAt: "2026-08-15T08:14:00Z",
      label: "",
      status: "passed",
      summary: "最新代码已通过检查，可以审查和交付。",
      reasonCode: "code.completed",
      authoritativeSummary: "Current project changes are covered by the latest checks.",
      artifactRefs: base.verification.artifacts,
    }],
    usage: {
      runId: "run-1",
      inputTokens: "12480",
      cacheReadInputTokens: "8064",
      cacheWriteInputTokens: "0",
      outputTokens: "1876",
      reasoningOutputTokens: "924",
      cost: "0",
      estimatedCost: "0.003624384",
      estimatedCostCurrency: "USD",
      estimatedCostComplete: true,
      pricingCatalogRevision: "deepseek-official-usd-2026-09-10-v4.1-peak-offpeak",
      pricingSource: "https://api-docs.deepseek.com/quick_start/pricing/",
      pricingRateBand: "",
      pricingRatedAt: "",
      contextWindowTokens: "1000000",
      contextWindowMode: "SHARED",
      promptCacheMode: "AUTOMATIC_PREFIX",
      inputTokensReported: true,
      cacheReadInputTokensReported: true,
      cacheWriteInputTokensReported: false,
      outputTokensReported: true,
      reasoningOutputTokensReported: true,
      latestCallSettled: true,
      latestCallTerminationKind: "COMPLETED",
      latestCallFailureCode: "",
      latestCallEmittedEvent: true,
      latestCallProviderResponseObserved: true,
      latestCallCancellationRequested: false,
      latestInputTokens: "2800",
      latestCacheReadInputTokens: "2200",
      latestCacheWriteInputTokens: "0",
      latestOutputTokens: "364",
      latestReasoningOutputTokens: "180",
      latestInputTokensReported: true,
      latestCacheReadInputTokensReported: true,
      latestCacheWriteInputTokensReported: false,
      latestOutputTokensReported: true,
      latestReasoningOutputTokensReported: true,
      costReported: false,
      complete: false,
      providerCalls: 5,
      unsettledProviderCalls: 0,
      providerRetryAttempts: 0,
      providerRetryScheduledAttempts: 0,
      providerRetryBackoffMillis: "0",
      providerRetryFailureCodes: [],
      requestTransitions: 4,
      appendOnlyRequestTransitions: 4,
      requestShapeChanges: 0,
      requestShapeChangeReasons: [],
      providerCallEvidenceLimit: 128,
      providerCallEvidenceOmitted: 4,
      providerCallEvidenceComplete: false,
      providerCallEvidence: [{
        call: 5,
        modelId: "deepseek-flash",
        runId: "run-1",
        turnId: "turn-5",
        purpose: "task",
        outcome: "SETTLED",
        terminationKind: "COMPLETED",
        failureCode: "",
        emittedEvent: true,
        providerResponseObserved: true,
        cancellationRequested: false,
        normalized: true,
        inputTokens: "2800",
        cacheReadInputTokens: "2200",
        cacheWriteInputTokens: "0",
        outputTokens: "364",
        reasoningOutputTokens: "180",
        inputTokensReported: true,
        cacheReadInputTokensReported: true,
        cacheWriteInputTokensReported: false,
        outputTokensReported: true,
        reasoningOutputTokensReported: true,
        firstEventMillisReported: true,
        firstEventMillis: 620,
        completionMillis: 2970,
        requestShape: "APPEND_ONLY",
        requestShapeChangeReasons: [],
        commonPrefixMessages: 12,
        requestMessages: 15,
        contextManifestDigest: "e".repeat(64),
        contextManifestSources: ["system-authority", "user-input", "assistant-history", "tool-result"],
        contextManifestMessages: 15,
        contextManifestContextMessages: 0,
        contextManifestProjectionTaggedMessages: 0,
        contextManifestToolDefinitions: 7,
        contextProjectionCount: 1,
        contextProjections: [{
          revision: "capacity-v1",
          status: "UNCHANGED",
          reason: "BELOW_HIGH_WATERMARK",
          inputMessages: 15,
          outputMessages: 15,
          projectedToolResults: 0,
          inputTokenEstimate: "2800",
          outputTokenEstimate: "2800",
          savedTokenEstimate: "0",
          inputSha256: "f".repeat(64),
          outputSha256: "f".repeat(64),
          sourceRefCount: 0,
          sourceRefsTruncated: false,
        }],
      }],
      auxiliaryProviderUsage: [{
        purpose: "session-title",
        status: "SETTLED",
        includedInRunTotals: false,
        modelId: "deepseek-flash",
        providerCalls: 1,
        settledProviderCalls: 1,
        unsettledProviderCalls: 0,
        inputTokens: "182",
        cacheReadInputTokens: "0",
        cacheWriteInputTokens: "0",
        outputTokens: "8",
        reasoningOutputTokens: "0",
        inputTokensReported: true,
        cacheReadInputTokensReported: true,
        cacheWriteInputTokensReported: false,
        outputTokensReported: true,
        reasoningOutputTokensReported: false,
        terminationKind: "COMPLETED",
        failureCode: "",
        estimatedCost: "0.0000642",
        estimatedCostCurrency: "USD",
        estimatedCostComplete: true,
        estimatedPricingCatalogRevision: "deepseek-official-usd-2026-09-10-v4.1-peak-offpeak",
        estimatedPricingSource: "https://api-docs.deepseek.com/quick_start/pricing/",
      }],
      firstEventP95Millis: 842,
      completionP95Millis: 4180,
    },
    verification: {
      ...base.verification,
      status: "passed",
      summary: "当前变更的定向测试与编译均已通过",
      reasonCode: "code.completed",
      authoritativeSummary: "Targeted tests and compilation passed for the current changes",
      relation: "CURRENT",
      commandDigest: "f".repeat(64),
      workspaceDigest: "e".repeat(64),
      currentWorkspaceDigest: "e".repeat(64),
      scopeComplete: true,
      evidenceComplete: true,
      attempts: [{
        ...base.verification.attempts[0]!,
        toolCallId: "tool-check-2",
        outcome: "passed",
        exitCode: 0,
        durationMillis: 5_140,
        commandDigest: "f".repeat(64),
      }],
    },
  };
}

/** Restart-like task state: Java still projects delivery facts while Renderer operation state is empty. */
export function createDeliveredFixture(): ProjectionSnapshot {
  const base = createDeliveryReadyFixture();
  return {
    ...base,
    revision: base.revision + 1,
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? { ...session, taskOutcome: "delivered" as const, workThreadState: "done" as const }
      : session),
    gitDelivery: {
      phase: "idle",
      operationId: "",
      preview: null,
      result: null,
      error: "",
      push: { phase: "idle", operationId: "", preview: null, result: null, error: "" },
      pullRequest: { phase: "idle", operationId: "", preview: null, result: null, error: "" },
    },
  };
}

export function createParallelTasksFixture(): ProjectionSnapshot {
  const base = createDeliveryReadyFixture();
  const selected = base.sessions.find((session) => session.id === base.selectedSessionId);
  if (selected === undefined) return base;
  const background = {
    ...selected,
    id: "session-parallel-background",
    title: "并行修复缓存失效",
    executionEnvironment: "worktree" as const,
    branch: "longo/task-parallel",
    updatedAt: "2026-08-15T08:15:00Z",
    phase: "running" as const,
    taskOutcome: "unavailable" as const,
    workThreadState: "working" as const,
  };
  const sessions = [selected, background, ...base.sessions.filter((session) => session.id !== selected.id)];
  return {
    ...base,
    sessions,
    projects: base.projects.map((project) => project.workspacePath === base.productHost.workspacePath
      ? { ...project, sessions }
      : project),
  };
}

export function createContextPressureFixture(): ProjectionSnapshot {
  const base = createDeliveryReadyFixture();
  return {
    ...base,
    usage: contextPressureUsage(base.usage, {
      inputTokens: "990000",
      cacheReadInputTokens: "806400",
      latestInputTokens: "870000",
      latestCacheReadInputTokens: "710000",
      providerRetryAttempts: 1,
      providerRetryScheduledAttempts: 1,
      providerRetryBackoffMillis: "500",
      providerRetryFailureCodes: ["DEEPSEEK_HTTP_429"],
    }),
  };
}

export function createCriticalContextFixture(): ProjectionSnapshot {
  const base = createDeliveryReadyFixture();
  return {
    ...base,
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? {
          ...session,
          taskOutcome: "answered" as const,
          workThreadState: "done" as const,
        }
      : session),
    changes: [],
    verification: {
      ...base.verification,
      status: "passed",
      relation: "CURRENT",
      summary: "当前工作区已通过定向检查。",
    },
    usage: contextPressureUsage(base.usage, {
      inputTokens: "1090000",
      cacheReadInputTokens: "890000",
      latestInputTokens: "970000",
      latestCacheReadInputTokens: "810000",
    }),
  };
}

function contextPressureUsage(
  usage: ProjectionSnapshot["usage"],
  values: Readonly<{
    inputTokens: string;
    cacheReadInputTokens: string;
    latestInputTokens: string;
    latestCacheReadInputTokens: string;
    providerRetryAttempts?: number;
    providerRetryScheduledAttempts?: number;
    providerRetryBackoffMillis?: string;
    providerRetryFailureCodes?: readonly string[];
  }>,
): ProjectionSnapshot["usage"] {
  return {
    ...usage,
    inputTokens: values.inputTokens,
    cacheReadInputTokens: values.cacheReadInputTokens,
    latestInputTokens: values.latestInputTokens,
    latestCacheReadInputTokens: values.latestCacheReadInputTokens,
    estimatedCost: "0",
    estimatedCostCurrency: "",
    estimatedCostComplete: false,
    pricingCatalogRevision: "",
    pricingSource: "",
    pricingRateBand: "",
    pricingRatedAt: "",
    providerRetryAttempts: values.providerRetryAttempts ?? usage.providerRetryAttempts,
    providerRetryScheduledAttempts:
      values.providerRetryScheduledAttempts ?? usage.providerRetryScheduledAttempts,
    providerRetryBackoffMillis:
      values.providerRetryBackoffMillis ?? usage.providerRetryBackoffMillis,
    providerRetryFailureCodes:
      values.providerRetryFailureCodes ?? usage.providerRetryFailureCodes,
    providerCallEvidence: usage.providerCallEvidence.map((call) => call.call === usage.providerCalls
      ? {
          ...call,
          inputTokens: values.latestInputTokens,
          cacheReadInputTokens: values.latestCacheReadInputTokens,
          contextProjectionCount: 0,
          contextProjections: [],
        }
      : call),
  };
}

export function createLongTimelineFixture(count: number): ProjectionSnapshot {
  const base = createWorkbenchFixture();
  const seed = base.committedRows;
  return {
    ...base,
    revision: base.revision + 1,
    committedRows: Array.from({ length: count }, (_, index) => {
      const original = seed[index % seed.length]!;
      return {
        ...original,
        id: `long-${index}-${original.id}`,
        occurredAt: new Date(Date.parse(occurredAt) + index * 1_000).toISOString(),
      };
    }),
  };
}

export function createStreamingTimelineFixture(): ProjectionSnapshot {
  const base = createLongTimelineFixture(300);
  return {
    ...base,
    revision: base.revision + 1,
    phase: "running",
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? {
          ...session,
          phase: "running" as const,
          taskOutcome: "unavailable" as const,
          workThreadState: "working" as const,
        }
      : session),
    pendingApprovals: [],
    pendingQuestions: [],
  };
}
