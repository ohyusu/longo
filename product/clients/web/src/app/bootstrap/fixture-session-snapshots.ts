import type {
  ProjectionSnapshot,
  SessionView,
} from "@ohyusu/longo-app-client/projection";
import { createArtifactReviewFixture } from "@/projection/fixtures/artifact-review-fixture";
import {
  createChangesReadyFixture,
  createDeliveryReadyFixture,
  createUnknownDiagnosticFixture,
  createWorkbenchFixture,
} from "@/projection/fixtures/workbench-fixture";

export function fixtureSessionSnapshots(
  initial: ProjectionSnapshot,
): ReadonlyMap<string, ProjectionSnapshot> {
  return new Map(initial.sessions.map((session) => {
    const source = session.id === initial.selectedSessionId
      ? initial
      : fixtureSnapshotForSummary(session);
    return [session.id, retargetFixtureSession(source, session.id)] as const;
  }));
}

function fixtureSnapshotForSummary(session: SessionView): ProjectionSnapshot {
  if (session.id === "session-previous" && session.taskOutcome === "changes-ready") {
    return createArtifactReviewFixture();
  }
  switch (session.taskOutcome) {
    case "changes-ready":
    case "delivered":
      return createDeliveryReadyFixture();
    case "unknown":
      return createUnknownDiagnosticFixture();
    case "changes-verification-failed":
      return createChangesReadyFixture();
    default:
      return createWorkbenchFixture();
  }
}

export function retargetFixtureSession(
  source: ProjectionSnapshot,
  sessionId: string,
): ProjectionSnapshot {
  const sourceSessionId = source.selectedSessionId;
  const retarget = (candidate: string) =>
    candidate === sourceSessionId ? sessionId : candidate;
  const taskBrief = sessionId === "session-unknown"
    ? {
        ...source.taskBrief,
        sessionId,
        objective: "确认远端发布操作的最终结果，并从当前项目状态安全继续。",
        successCriteria: [
          emptyCriterion("remote-outcome", "不把未知结果冒充失败或成功"),
          emptyCriterion("remote-recovery", "只通过用户确认的安全分支继续"),
        ],
        constraints: [],
      }
    : { ...source.taskBrief, sessionId };
  return {
    ...source,
    selectedSessionId: sessionId,
    taskBrief,
    committedRows: source.committedRows.map((row) => ({
      ...row,
      sessionId: retarget(row.sessionId),
    })),
    ...(source.liveAssistant === undefined ? {} : {
      liveAssistant: {
        ...source.liveAssistant,
        sessionId: retarget(source.liveAssistant.sessionId),
      },
    }),
    pendingInputs: source.pendingInputs.map((input) => ({
      ...input,
      sessionId: retarget(input.sessionId),
    })),
    pendingApprovals: source.pendingApprovals.map((approval) => ({
      ...approval,
      sessionId: retarget(approval.sessionId),
    })),
    pendingQuestions: source.pendingQuestions.map((question) => ({
      ...question,
      sessionId: retarget(question.sessionId),
    })),
  };
}

function emptyCriterion(
  id: string,
  text: string,
): ProjectionSnapshot["taskBrief"]["successCriteria"][number] {
  return {
    id,
    text,
    evidenceBinding: "NONE",
    evidenceStatus: "UNKNOWN",
    evidenceReasonCode: "criterion.unbound",
    evidenceRunId: "",
    evidenceOccurredAt: "",
    evidenceCommandDigest: "",
    evidenceWorkspaceDigest: "",
  };
}
