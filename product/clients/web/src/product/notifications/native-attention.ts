import type {
  ProjectionSnapshot,
  WorkbenchPhase,
} from "@ohyusu/longo-app-client/projection";

export type NativeAttentionKind = "approval" | "question" | "unknown" | "failed" | "partial" | "completed";

export interface NativeAttentionEvent {
  readonly kind: NativeAttentionKind;
  readonly count: number;
  /** Present only when every newly entered fact belongs to one exact Session. */
  readonly sessionId?: string;
}

export interface NativeAttentionState {
  readonly approvalSessions: Readonly<Record<string, string>>;
  readonly questionSessions: Readonly<Record<string, string>>;
  readonly sessionPhases: Readonly<Record<string, WorkbenchPhase>>;
}

export function captureNativeAttention(
  projection: ProjectionSnapshot,
): NativeAttentionState {
  return {
    approvalSessions: Object.freeze(Object.fromEntries(
      projection.pendingApprovals.map((approval) => [approval.approvalId, approval.sessionId]),
    )),
    questionSessions: Object.freeze(Object.fromEntries(
      projection.pendingQuestions.map((question) => [question.interactionId, question.sessionId]),
    )),
    sessionPhases: Object.freeze(Object.fromEntries(
      projection.sessions.map((session) => [session.id, session.phase]),
    )),
  };
}

export function nativeAttentionEvent(
  previous: NativeAttentionState,
  current: NativeAttentionState,
): NativeAttentionEvent | undefined {
  const approvalSessions = newlyEnteredSessions(previous.approvalSessions, current.approvalSessions);
  if (approvalSessions.length > 0) return attentionEvent("approval", approvalSessions);

  const questionSessions = newlyEnteredSessions(previous.questionSessions, current.questionSessions);
  if (questionSessions.length > 0) return attentionEvent("question", questionSessions);

  const entered = new Map<NativeAttentionKind, string[]>();
  for (const [sessionId, phase] of Object.entries(current.sessionPhases)) {
    const before = previous.sessionPhases[sessionId];
    if (before === undefined || before === phase) continue;
    const kind = attentionKindForPhase(phase);
    if (kind !== undefined) entered.set(kind, [...(entered.get(kind) ?? []), sessionId]);
  }
  for (const kind of ["approval", "question", "unknown", "failed", "partial", "completed"] as const) {
    const sessions = entered.get(kind) ?? [];
    if (sessions.length > 0) return attentionEvent(kind, sessions);
  }
  return undefined;
}

function newlyEnteredSessions(
  previous: Readonly<Record<string, string>>,
  current: Readonly<Record<string, string>>,
): string[] {
  return Object.entries(current)
    .filter(([id]) => previous[id] === undefined)
    .map(([, sessionId]) => sessionId);
}

function attentionEvent(kind: NativeAttentionKind, sessions: readonly string[]): NativeAttentionEvent {
  const unique = new Set(sessions);
  return {
    kind,
    count: sessions.length,
    ...(unique.size === 1 ? { sessionId: sessions[0] } : {}),
  };
}

export function nativeAttentionBadgeCount(
  projection: ProjectionSnapshot,
): number {
  const approvalSessions = new Set(
    projection.pendingApprovals.map((approval) => approval.sessionId),
  );
  const questionSessions = new Set(
    projection.pendingQuestions.map((question) => question.sessionId),
  );
  const sessionAttention = projection.sessions.filter((session) =>
    !approvalSessions.has(session.id)
      && !questionSessions.has(session.id)
      && (session.phase === "waiting-for-approval"
        || session.phase === "waiting-for-question"
        || session.phase === "unknown"
        || session.continuation !== "NORMAL"));
  return Math.min(99, projection.pendingApprovals.length + projection.pendingQuestions.length + sessionAttention.length);
}

function attentionKindForPhase(phase: WorkbenchPhase): NativeAttentionKind | undefined {
  switch (phase) {
    case "waiting-for-approval": return "approval";
    case "waiting-for-question": return "question";
    case "unknown": return "unknown";
    case "failed": return "failed";
    case "partial": return "partial";
    case "answered":
    case "completed": return "completed";
    default: return undefined;
  }
}
