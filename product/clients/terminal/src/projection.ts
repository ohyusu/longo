import type {
  AppEvent,
  ApprovalGrantListResult,
  ApprovalGrantSummary,
  ApprovalOutcome,
  JsonValue,
  RunInputReceipt,
  SessionCompletion,
  SessionForkModelProfile,
  SessionForkResult,
  SessionLineageResult,
  SessionListResult,
  SessionSummary,
  SessionTranscriptItem,
  SessionTranscriptResult,
} from "@ohyusu/longo-app-client";
import type {
  TerminalRunEventProjector,
  TerminalUsageProjection,
} from "@ohyusu/longo-app-client";
import type { TerminalDeliveryEvidence } from "@ohyusu/longo-app-client/delivery-evidence";
import type {
  TerminalArtifactPageView,
  TerminalArtifactViewer,
} from "./artifact-viewer.js";
import {
  parseApprovalEvidence,
  type ApprovalEvidence,
} from "@ohyusu/longo-app-client/approval-evidence";

const MAX_ACTIVITIES = 4_096;
const MAX_STREAMING_CHARACTERS = 2_000_000;
const MAX_FINAL_RENDER_CHARACTERS = 4_000_000;
const MAX_CONVERSATION_ITEMS = 512;
const MAX_CONVERSATION_CHARACTERS = 8_000_000;
const MAX_DETAIL_CHARACTERS = 8_192;

export type TerminalPhase =
  | "connecting"
  | "ready"
  | "starting"
  | "running"
  | "closing"
  | "closed"
  | "failed";

export interface TerminalConversationItem {
  readonly id: string;
  readonly role: "user" | "assistant";
  readonly content: string;
  readonly verified: boolean;
  readonly restored: boolean;
  readonly sanitized: boolean;
  readonly truncated: boolean;
  readonly sourceSequence?: number;
}

export interface TerminalActivity {
  readonly id: string;
  readonly type: string;
  readonly title: string;
  readonly detail: string;
  readonly authoritative: boolean;
  readonly occurredAt: string;
}

export interface TerminalApproval extends ApprovalEvidence {
  readonly submittedOutcome?: ApprovalOutcome;
}

export type TerminalSessionGrantOffer = NonNullable<ApprovalEvidence["sessionGrant"]>;
export type TerminalProjectGrantOffer = NonNullable<ApprovalEvidence["projectGrant"]>;

export type TerminalCatalogSearch =
  | { readonly state: "available" | "loading" }
  | { readonly state: "failed"; readonly message: string }
  | { readonly state: "complete"; readonly scope: "workspace" | "catalog"; readonly sessions: readonly SessionSummary[];
      readonly returned: number; readonly total: number; readonly truncated: boolean };

export interface TerminalSessionPicker {
  readonly mode: "recent" | "lineage";
  readonly query: string;
  readonly sessions: readonly SessionSummary[];
  readonly filtered: readonly SessionSummary[];
  readonly selectedIndex: number;
  readonly selectedSessionId: string;
  readonly rootSessionId: string;
  readonly totalSessions: number;
  readonly truncated: boolean;
  readonly catalogSearch?: TerminalCatalogSearch;
  readonly depthBySessionId: Readonly<Record<string, number>>;
  readonly page?: {
    readonly cursors: readonly string[];
    readonly nextCursor: string;
    readonly loading: boolean;
  };
}

export interface TerminalApprovalGrantPanel {
  readonly sessionId: string;
  readonly grants: readonly ApprovalGrantSummary[];
  readonly selectedIndex: number;
}

export interface TerminalSnapshot {
  readonly revision: number;
  readonly phase: TerminalPhase;
  readonly runtimeVersion: string;
  readonly sessionId: string;
  readonly sessionCompletion: SessionCompletion | "NEW" | "ACTIVE";
  readonly recoveryPrepared: boolean;
  readonly deliveryRecoveryPrepared: boolean;
  readonly runId: string;
  readonly sequence: number;
  readonly steerAvailable: boolean;
  readonly followUpAvailable: boolean;
  readonly conversation: readonly TerminalConversationItem[];
  readonly conversationTruncated: boolean;
  readonly activities: readonly TerminalActivity[];
  readonly streamingAssistant: string;
  readonly streamingTruncated: boolean;
  readonly authoritativeFinal: string;
  readonly authoritativeFinalTruncated: boolean;
  readonly terminalType: string;
  readonly terminalReason: string;
  readonly deliveryEvidence?: TerminalDeliveryEvidence;
  readonly artifactViewer?: TerminalArtifactViewer;
  readonly usage?: TerminalUsageProjection;
  readonly approval?: TerminalApproval;
  readonly diagnostic: string;
  readonly sessionPicker?: TerminalSessionPicker;
  readonly approvalGrants?: TerminalApprovalGrantPanel;
}

const INITIAL: TerminalSnapshot = Object.freeze({
  revision: 0,
  phase: "connecting",
  runtimeVersion: "",
  sessionId: "",
  sessionCompletion: "NEW",
  recoveryPrepared: false,
  deliveryRecoveryPrepared: false,
  runId: "",
  sequence: 0,
  steerAvailable: false,
  followUpAvailable: false,
  conversation: Object.freeze([]),
  conversationTruncated: false,
  activities: Object.freeze([]),
  streamingAssistant: "",
  streamingTruncated: false,
  authoritativeFinal: "",
  authoritativeFinalTruncated: false,
  terminalType: "",
  terminalReason: "",
  diagnostic: "",
});

/**
 * Bounded, disposable UI projection. It never decides run, Tool, approval or
 * verification outcomes; those remain App Protocol facts verified by the client.
 */
export class TerminalViewProjection {
  private sessionVersion: number | undefined;
  private snapshotValue: TerminalSnapshot = INITIAL;
  private readonly sequences = new Map<string, number>();

  get committedSessionVersion(): number | undefined {
    return this.sessionVersion;
  }

  snapshot(): TerminalSnapshot {
    return this.snapshotValue;
  }

  initialized(
    runtimeVersion: string,
    event: AppEvent,
    controls: { readonly steer: boolean; readonly followUp: boolean } = {
      steer: false,
      followUp: false,
    },
  ): TerminalSnapshot {
    this.requireNext(event);
    return this.replace({
      phase: "ready",
      runtimeVersion,
      sessionId: event.sessionId,
      sequence: event.sequence,
      steerAvailable: controls.steer,
      followUpAvailable: controls.followUp,
      diagnostic: "",
    });
  }

  running(runId: string, prompt: string): TerminalSnapshot {
    let conversation = this.snapshotValue.conversation;
    let conversationTruncated = this.snapshotValue.conversationTruncated;
    if (this.snapshotValue.authoritativeFinal.length > 0) {
      const archived = appendConversation(
        conversation,
        Object.freeze({
          id: `assistant-${this.snapshotValue.runId}`,
          role: "assistant",
          content: this.snapshotValue.authoritativeFinal,
          verified: true,
          restored: false,
          sanitized: false,
          truncated: this.snapshotValue.authoritativeFinalTruncated,
        }),
      );
      conversation = archived.items;
      conversationTruncated ||= archived.truncated;
    }
    const appended = appendConversation(
      conversation,
      Object.freeze({
        id: `user-${runId}`,
        role: "user",
        content: prompt,
        verified: false,
        restored: false,
        sanitized: false,
        truncated: false,
      }),
    );
    conversation = appended.items;
    conversationTruncated ||= appended.truncated;
    return this.replaceForRun({
      phase: "running",
      sessionCompletion: "ACTIVE",
      recoveryPrepared: false,
      deliveryRecoveryPrepared: false,
      runId,
      conversation,
      conversationTruncated,
      activities: Object.freeze([]),
      streamingAssistant: "",
      streamingTruncated: false,
      authoritativeFinal: "",
      authoritativeFinalTruncated: false,
      terminalType: "",
      terminalReason: "",
      diagnostic: "",
    });
  }

  selectedSession(
    sessionId: string,
    summary?: SessionSummary,
  ): TerminalSnapshot {
    const sameSession = sessionId === this.snapshotValue.sessionId;
    const deliveryRecoveryPrepared = sameSession && this.snapshotValue.deliveryRecoveryPrepared
      && summary?.completion === "COMPLETED" && this.sessionVersion === summary.messageCount;
    this.sessionVersion = summary?.messageCount;
    const selection = {
      sessionId,
      sessionCompletion: summary?.completion ?? "NEW" as const,
      recoveryPrepared: summary?.continuation === "RECOVERY",
      deliveryRecoveryPrepared,
      diagnostic: "",
    };
    return sameSession ? this.replaceWithoutSessionPicker(selection) : this.replaceForSession(selection);
  }

  restoredSession(
    sessionId: string,
    snapshotVersion: number,
    items: readonly SessionTranscriptItem[],
    hasMore: boolean,
    summary?: SessionSummary,
  ): TerminalSnapshot {
    let conversation: readonly TerminalConversationItem[] = Object.freeze([]);
    let conversationTruncated = hasMore;
    let activities: readonly TerminalActivity[] = Object.freeze([]);
    const pendingToolCalls = new Map<string, {
      readonly sequence: number;
      readonly runId: string;
      readonly toolName: string;
      readonly occurredAt: string;
    }>();
    for (const item of items) {
      if (item.role === "ASSISTANT" && item.toolCalls.length > 0) {
        for (const call of item.toolCalls) {
          pendingToolCalls.set(call.toolCallId, {
            sequence: item.sequence,
            runId: item.runId,
            toolName: call.toolName,
            occurredAt: item.createdAt,
          });
        }
        if (item.content.length === 0) continue;
      }
      if (item.role === "TOOL") {
        const intent = pendingToolCalls.get(item.inResponseTo);
        pendingToolCalls.delete(item.inResponseTo);
        activities = appendActivity(activities, restoredToolActivity(
          item.sequence,
          item.runId,
          item.inResponseTo,
          item.toolName || intent?.toolName || "tool",
          item.toolOutcome,
          item.toolErrorCode,
          item.createdAt,
        ));
        continue;
      }
      const appended = appendConversation(
        conversation,
        Object.freeze({
          id: `committed-${item.sequence}-${item.messageId}`,
          role: item.role === "USER" ? "user" : "assistant",
          content: item.content,
          verified: false,
          restored: true,
          sanitized: item.unsafeCharactersReplaced,
          truncated: item.contentTruncated,
          // Tool-bearing assistant messages are visible history, not fork boundaries.
          ...(item.role === "ASSISTANT" && (item.toolCalls.length > 0 || item.toolCallsTruncated)
            ? {} : { sourceSequence: item.sequence }),
        }),
      );
      conversation = appended.items;
      conversationTruncated ||= appended.truncated;
    }
    for (const [toolCallId, intent] of pendingToolCalls) {
      activities = appendActivity(activities, restoredToolActivity(
        intent.sequence,
        intent.runId,
        toolCallId,
        intent.toolName,
        "UNKNOWN",
        "tool.settlement-missing",
        intent.occurredAt,
      ));
    }
    const sameVersion = sessionId === this.snapshotValue.sessionId && this.sessionVersion === snapshotVersion;
    this.sessionVersion = snapshotVersion;
    const previous = this.snapshotValue.sessionCompletion;
    const completion = summary?.completion ?? (sameVersion && (previous === "INCOMPLETE" || previous === "COMPLETED")
      ? previous : sessionCompletion(snapshotVersion, items, hasMore));
    const recoveryPrepared = summary === undefined
      ? sameVersion && this.snapshotValue.recoveryPrepared && completion === "INCOMPLETE"
      : summary.continuation === "RECOVERY";
    const suffix = hasMore ? "; older visible items are available" : "";
    const recoveryHint = recoveryPrepared ? "; recovery branch ready"
      : completion === "INCOMPLETE" ? "; recovery is required before continuing" : "";
    return this.replaceForSession({
      sessionId,
      sessionCompletion: completion,
      recoveryPrepared,
      deliveryRecoveryPrepared: sameVersion && this.snapshotValue.deliveryRecoveryPrepared && completion === "COMPLETED",
      conversation,
      conversationTruncated,
      activities,
      diagnostic: bounded(
        `Restored ${conversation.length} committed messages and ${activities.length} Tool operations from snapshot ${snapshotVersion}${suffix}${recoveryHint}`,
      ),
    });
  }

  branchedSession(
    result: SessionForkResult,
    sourceVersion: number,
    profile: SessionForkModelProfile,
  ): TerminalSnapshot {
    const { targetSessionId, sourceSessionId, provider, model, reasoningEffort, maxOutputTokens } = result;
    const mode = profile === "CURRENT" ? "current" : "inherited";
    const boundary = sourceVersion === -1
      ? "latest committed tip"
      : `historical committed version ${sourceVersion}`;
    const effort = reasoningEffort ? `:${reasoningEffort}` : "";
    return this.replaceWithoutSessionPicker({
      sessionId: targetSessionId,
      sessionCompletion: "COMPLETED",
      recoveryPrepared: false,
      deliveryRecoveryPrepared: false,
      diagnostic: bounded(
        `Branched ${sourceSessionId} from ${boundary} with ${mode} profile ${provider}/${model}${effort}, max output ${maxOutputTokens}; source remains unchanged`,
      ),
    });
  }

  recoveryPrepared(
    sourceSessionId: string,
    targetSessionId: string,
    sourceVersion: number,
  ): TerminalSnapshot {
    this.sessionVersion = sourceVersion;
    return this.replaceWithoutSessionPicker({
      sessionId: targetSessionId,
      sessionCompletion: "INCOMPLETE",
      recoveryPrepared: true,
      deliveryRecoveryPrepared: false,
      diagnostic: bounded(
        `Prepared recovery branch ${targetSessionId} from incomplete Session ${sourceSessionId}; review the recovery draft before submitting`,
      ),
    });
  }

  inputAlreadyCommitted(): TerminalSnapshot {
    this.sessionVersion = undefined;
    return this.replace({ recoveryPrepared: false, deliveryRecoveryPrepared: false, diagnostic: "Input was already committed" });
  }

  deliveryRecoveryPrepared(): TerminalSnapshot {
    return this.replace({
      deliveryRecoveryPrepared: true,
      diagnostic:
        "Prepared exact partial-delivery recovery; review the verification draft before submitting",
    });
  }

  openSessionPicker(result: SessionListResult, cursors: readonly string[], query: string,
    catalogSearch?: TerminalCatalogSearch): TerminalSnapshot {
    const immutable = Object.freeze(result.sessions.map((session) => Object.freeze({
      ...session,
    })));
    this.replace({
      sessionPicker: Object.freeze({
        mode: "recent",
        query: "",
        sessions: immutable,
        filtered: immutable,
        selectedIndex: 0,
        selectedSessionId: this.snapshotValue.sessionId,
        rootSessionId: "",
        totalSessions: result.totalSessions,
        truncated: result.nextCursor.length > 0 || cursors.length > 1,
        depthBySessionId: Object.freeze({}),
        page: Object.freeze({ cursors: Object.freeze(cursors), nextCursor: result.nextCursor, loading: false }),
      }),
      diagnostic: "",
    });
    if (query) this.searchSessions(query);
    return catalogSearch ? this.sessionCatalogSearch(catalogSearch) : this.snapshotValue;
  }

  sessionCatalogSearch(catalogSearch: TerminalCatalogSearch): TerminalSnapshot {
    const picker = this.snapshotValue.sessionPicker;
    if (!picker) return this.snapshotValue;
    let filtered = picker.filtered;
    if (catalogSearch.state === "complete") {
      const visible = new Set(filtered.map(session => session.sessionId));
      filtered = Object.freeze([...filtered, ...catalogSearch.sessions.filter(session => !visible.has(session.sessionId))]);
    }
    return this.replace({ sessionPicker: Object.freeze({ ...picker, catalogSearch, filtered }) });
  }

  sessionPageLoading(loading: boolean, diagnostic = ""): TerminalSnapshot {
    const picker = this.snapshotValue.sessionPicker;
    if (!picker?.page) return this.snapshotValue;
    return this.replace({
      sessionPicker: Object.freeze({ ...picker, page: Object.freeze({ ...picker.page, loading }) }),
      diagnostic: bounded(diagnostic),
    });
  }

  openSessionLineage(lineage: SessionLineageResult): TerminalSnapshot {
    if (!lineage.found) return this.snapshotValue;
    const immutable = Object.freeze(lineage.sessions.map((session) =>
      Object.freeze({ ...session })));
    const depths: Record<string, number> = Object.create(null);
    for (const session of immutable) {
      depths[session.sessionId] = session.forkedFromSessionId.length === 0
        ? 0
        : (depths[session.forkedFromSessionId] ?? 0) + 1;
    }
    const selectedIndex = Math.max(0, immutable.findIndex(
      (session) => session.sessionId === lineage.selectedSessionId,
    ));
    return this.replace({
      sessionPicker: Object.freeze({
        mode: "lineage",
        query: "",
        sessions: immutable,
        filtered: immutable,
        selectedIndex,
        selectedSessionId: lineage.selectedSessionId,
        rootSessionId: lineage.rootSessionId,
        totalSessions: lineage.totalSessions,
        truncated: lineage.truncated,
        depthBySessionId: Object.freeze(depths),
      }),
      diagnostic: "",
    });
  }

  searchSessions(query: string): TerminalSnapshot {
    const picker = this.snapshotValue.sessionPicker;
    if (picker === undefined) return this.snapshotValue;
    if (picker.query === query) return this.snapshotValue;
    const tokens = normalizeSessionSearch(query).split(" ").filter(Boolean);
    const direct = tokens.length === 0
      ? picker.sessions
      : picker.sessions.filter((session) => sessionMatches(session, tokens));
    let filtered = direct;
    if (tokens.length > 0 && picker.mode === "lineage") {
      const byId = new Map(picker.sessions.map((session) => [
        session.sessionId,
        session,
      ]));
      const visible = new Set(direct.map((session) => session.sessionId));
      for (const session of direct) {
        let parent = session.forkedFromSessionId;
        while (parent.length > 0 && !visible.has(parent)) {
          visible.add(parent);
          parent = byId.get(parent)?.forkedFromSessionId ?? "";
        }
      }
      filtered = picker.sessions.filter((session) => visible.has(session.sessionId));
    }
    const directIds = new Set(direct.map((session) => session.sessionId));
    const selectedIndex = tokens.length === 0
      ? Math.max(0, filtered.findIndex(
        (session) => session.sessionId === picker.selectedSessionId,
      ))
      : Math.max(0, filtered.findIndex(
        (session) => directIds.has(session.sessionId),
      ));
    return this.replace({
      sessionPicker: Object.freeze({
        ...picker,
        query,
        ...(picker.catalogSearch ? { catalogSearch: { state: "available" as const } } : {}),
        filtered: Object.freeze(filtered),
        selectedIndex,
      }),
    });
  }

  moveSessionSelection(delta: number): TerminalSnapshot {
    const picker = this.snapshotValue.sessionPicker;
    if (picker === undefined || picker.filtered.length === 0) {
      return this.snapshotValue;
    }
    const selectedIndex = Math.max(
      0,
      Math.min(picker.filtered.length - 1, picker.selectedIndex + delta),
    );
    return this.replace({
      sessionPicker: Object.freeze({ ...picker, selectedIndex }),
    });
  }

  closeSessionPicker(): TerminalSnapshot {
    return this.replaceWithoutSessionPicker({ diagnostic: "" });
  }

  openApprovalGrants(result: ApprovalGrantListResult): TerminalSnapshot {
    const grants = Object.freeze(result.grants.map((grant) =>
      Object.freeze({ ...grant })));
    return this.replace({
      approvalGrants: Object.freeze({
        sessionId: result.sessionId,
        grants,
        selectedIndex: 0,
      }),
      diagnostic: "",
    });
  }

  moveApprovalGrantSelection(delta: number): TerminalSnapshot {
    const panel = this.snapshotValue.approvalGrants;
    if (panel === undefined || panel.grants.length === 0) {
      return this.snapshotValue;
    }
    const selectedIndex = Math.max(
      0,
      Math.min(panel.grants.length - 1, panel.selectedIndex + delta),
    );
    return this.replace({
      approvalGrants: Object.freeze({ ...panel, selectedIndex }),
    });
  }

  approvalGrantRevoked(scopeId: string): TerminalSnapshot {
    const panel = this.snapshotValue.approvalGrants;
    if (panel === undefined) return this.snapshotValue;
    const grants = Object.freeze(panel.grants.filter(
      (grant) => grant.scopeId !== scopeId,
    ));
    return this.replace({
      approvalGrants: Object.freeze({
        ...panel,
        grants,
        selectedIndex: Math.max(
          0,
          Math.min(panel.selectedIndex, grants.length - 1),
        ),
      }),
    });
  }

  closeApprovalGrants(): TerminalSnapshot {
    const next: Record<string, unknown> = { ...this.snapshotValue, diagnostic: "" };
    delete next.approvalGrants;
    next.revision = this.snapshotValue.revision + 1;
    this.snapshotValue = Object.freeze(next) as unknown as TerminalSnapshot;
    return this.snapshotValue;
  }

  accept(event: AppEvent): TerminalSnapshot {
    this.requireNext(event);
    let activities = this.snapshotValue.activities;
    let streamingAssistant = this.snapshotValue.streamingAssistant;
    let streamingTruncated = this.snapshotValue.streamingTruncated;
    let approval = this.snapshotValue.approval;
    let terminalType = this.snapshotValue.terminalType;
    let terminalReason = this.snapshotValue.terminalReason;

    if (event.type === "assistant/delta") {
      const text = stringField(event.data, "text");
      const remaining = MAX_STREAMING_CHARACTERS - streamingAssistant.length;
      if (remaining > 0) streamingAssistant += text.slice(0, remaining);
      if (text.length > remaining) streamingTruncated = true;
    } else if (event.type === "approval/requested") {
      approval = approvalFrom(event);
      activities = appendActivity(activities, activityFrom(event));
    } else if (event.type === "approval/resolved") {
      const resolvedId = stringField(event.data, "approvalId");
      if (approval?.approvalId === resolvedId) approval = undefined;
      activities = appendActivity(activities, activityFrom(event));
    } else if (event.type === "run/completed" || event.type === "run/failed") {
      terminalType = event.type;
      terminalReason = stringField(event.data, "reasonCode");
      activities = appendActivity(activities, activityFrom(event));
    } else if (event.type !== "assistant/final-chunk"
      && event.type !== "structured/final-chunk") {
      activities = appendActivity(activities, activityFrom(event));
    }

    const next: Omit<Partial<TerminalSnapshot>, "approval"> & { approval?: TerminalApproval } = {
      sessionId: event.sessionId,
      runId: event.runId,
      sequence: event.sequence,
      activities,
      streamingAssistant,
      streamingTruncated,
      terminalType,
      terminalReason,
    };
    if (approval !== undefined) next.approval = approval;
    return this.replaceApprovalAware(next, approval !== undefined);
  }

  approvalSubmitted(outcome: ApprovalOutcome): TerminalSnapshot {
    const current = this.snapshotValue.approval;
    if (current === undefined) throw new Error("No exact approval is pending");
    return this.replace({ approval: { ...current, submittedOutcome: outcome } });
  }

  controlSubmitted(
    placement: RunInputReceipt["placement"],
    text: string,
    acknowledgementReason: string,
  ): TerminalSnapshot {
    const steering = placement === "STEERING";
    const activity: TerminalActivity = Object.freeze({
      id: `ui-control-${this.snapshotValue.revision + 1}`,
      type: steering ? "ui/steer" : "ui/followUp",
      title: steering ? "STEERING ACCEPTED" : "FOLLOW-UP QUEUED",
      detail: bounded(
        `${text} · ${acknowledgementReason} · accepted does not prove Runtime consumption`,
      ),
      authoritative: false,
      occurredAt: new Date().toISOString(),
    });
    return this.replace({
      activities: appendActivity(this.snapshotValue.activities, activity),
      diagnostic: "",
    });
  }

  admitAuthoritativeTerminal(
    terminal: TerminalRunEventProjector,
    deliveryEvidence?: TerminalDeliveryEvidence,
    transcript?: SessionTranscriptResult,
    summary?: SessionSummary,
  ): TerminalSnapshot {
    this.sessionVersion = transcript?.snapshotVersion;
    const finalText = terminal.finalText ?? "";
    const next: Omit<Partial<TerminalSnapshot>, "approval"> = {
      phase: "ready",
      ...(transcript === undefined ? {} : {
        sessionCompletion: transcript.found
          ? summary?.completion ?? sessionCompletion(transcript.snapshotVersion, transcript.items, transcript.hasMore)
          : "NEW",
      }),
      recoveryPrepared: false,
      deliveryRecoveryPrepared: false,
      authoritativeFinal: finalText.slice(0, MAX_FINAL_RENDER_CHARACTERS),
      authoritativeFinalTruncated: finalText.length > MAX_FINAL_RENDER_CHARACTERS,
      terminalType: terminal.event.type,
      terminalReason: stringField(terminal.event.data, "reasonCode"),
      ...(terminal.usage === undefined
        ? {}
        : { usage: Object.freeze({ ...terminal.usage }) }),
      ...(deliveryEvidence === undefined ? {} : { deliveryEvidence }),
    };
    return this.replaceApprovalAware(next, false);
  }

  openArtifactViewer(
    artifactIndex: number,
    artifact: TerminalArtifactViewer["artifact"],
    page: TerminalArtifactPageView,
  ): TerminalSnapshot {
    return this.replace({
      artifactViewer: Object.freeze({
        artifactIndex,
        artifact,
        pages: Object.freeze([page]),
        selectedPage: 0,
      }),
      diagnostic: "",
    });
  }

  appendArtifactPage(page: TerminalArtifactPageView): TerminalSnapshot {
    const viewer = this.snapshotValue.artifactViewer;
    if (viewer === undefined || viewer.pages.at(-1)?.endOfArtifact === true) {
      throw new Error("No artifact page can be appended");
    }
    const pages = Object.freeze([...viewer.pages, page]);
    return this.replace({
      artifactViewer: Object.freeze({
        ...viewer,
        pages,
        selectedPage: pages.length - 1,
      }),
      diagnostic: "",
    });
  }

  moveArtifactPage(delta: number): TerminalSnapshot {
    const viewer = this.snapshotValue.artifactViewer;
    if (viewer === undefined || !Number.isSafeInteger(delta)) {
      return this.snapshotValue;
    }
    const selectedPage = Math.max(
      0,
      Math.min(viewer.pages.length - 1, viewer.selectedPage + delta),
    );
    return this.replace({
      artifactViewer: Object.freeze({ ...viewer, selectedPage }),
      diagnostic: "",
    });
  }

  closeArtifactViewer(): TerminalSnapshot {
    if (this.snapshotValue.artifactViewer === undefined) {
      return this.snapshotValue;
    }
    const next: Record<string, unknown> = { ...this.snapshotValue };
    delete next.artifactViewer;
    next.diagnostic = "";
    next.revision = this.snapshotValue.revision + 1;
    this.snapshotValue = Object.freeze(next) as unknown as TerminalSnapshot;
    return this.snapshotValue;
  }

  phase(phase: TerminalPhase): TerminalSnapshot {
    return this.replace({ phase });
  }

  failed(cause: unknown): TerminalSnapshot {
    return this.replace({
      phase: "failed",
      diagnostic: bounded(cause instanceof Error ? cause.message : String(cause)),
    });
  }

  diagnostic(message: string): TerminalSnapshot {
    return this.replace({ diagnostic: bounded(message) });
  }

  private requireNext(event: AppEvent): void {
    const scope = event.runId.length === 0 ? "$runtime" : event.runId;
    const expected = (this.sequences.get(scope) ?? 0) + 1;
    if (event.sequence !== expected) {
      throw new Error(
        `UI projection expected sequence ${expected} in ${scope}, received ${event.sequence}`,
      );
    }
    this.sequences.set(scope, event.sequence);
  }

  private replace(changes: Partial<TerminalSnapshot>): TerminalSnapshot {
    this.snapshotValue = Object.freeze({
      ...this.snapshotValue,
      ...changes,
      revision: this.snapshotValue.revision + 1,
    });
    return this.snapshotValue;
  }

  private replaceWithoutSessionPicker(
    changes: Partial<TerminalSnapshot>,
  ): TerminalSnapshot {
    const next: Record<string, unknown> = { ...this.snapshotValue, ...changes };
    delete next.sessionPicker;
    delete next.approvalGrants;
    next.revision = this.snapshotValue.revision + 1;
    this.snapshotValue = Object.freeze(next) as unknown as TerminalSnapshot;
    return this.snapshotValue;
  }

  private replaceApprovalAware(
    changes: Omit<Partial<TerminalSnapshot>, "approval"> & { approval?: TerminalApproval },
    hasApproval: boolean,
  ): TerminalSnapshot {
    const next: Record<string, unknown> = { ...this.snapshotValue, ...changes };
    if (!hasApproval) delete next.approval;
    next.revision = this.snapshotValue.revision + 1;
    this.snapshotValue = Object.freeze(next) as unknown as TerminalSnapshot;
    return this.snapshotValue;
  }

  private replaceForRun(changes: Partial<TerminalSnapshot>): TerminalSnapshot {
    const next: Record<string, unknown> = { ...this.snapshotValue, ...changes };
    delete next.approval;
    delete next.usage;
    delete next.deliveryEvidence;
    delete next.artifactViewer;
    delete next.sessionPicker;
    delete next.approvalGrants;
    next.revision = this.snapshotValue.revision + 1;
    this.snapshotValue = Object.freeze(next) as unknown as TerminalSnapshot;
    return this.snapshotValue;
  }

  private replaceForSession(changes: Partial<TerminalSnapshot>): TerminalSnapshot {
    const next: Record<string, unknown> = {
      ...this.snapshotValue,
      runId: "",
      sequence: 0,
      conversation: Object.freeze([]),
      conversationTruncated: false,
      activities: Object.freeze([]),
      streamingAssistant: "",
      streamingTruncated: false,
      authoritativeFinal: "",
      authoritativeFinalTruncated: false,
      terminalType: "",
      terminalReason: "",
      ...changes,
    };
    delete next.approval;
    delete next.usage;
    delete next.deliveryEvidence;
    delete next.artifactViewer;
    delete next.sessionPicker;
    next.revision = this.snapshotValue.revision + 1;
    this.snapshotValue = Object.freeze(next) as unknown as TerminalSnapshot;
    return this.snapshotValue;
  }
}

function sessionCompletion(
  snapshotVersion: number,
  items: readonly SessionTranscriptItem[],
  hasMore: boolean,
): SessionCompletion | "NEW" {
  // A Session can be prepared before its first message is committed.
  if (snapshotVersion === 0 && items.length === 0 && !hasMore) return "NEW";
  const tail = items.at(-1);
  return tail !== undefined
      && tail.sequence === snapshotVersion
      && tail.role === "ASSISTANT"
      && tail.toolCalls.length === 0
    ? "COMPLETED"
    : "INCOMPLETE";
}

function appendConversation(
  existing: readonly TerminalConversationItem[],
  item: TerminalConversationItem,
): { readonly items: readonly TerminalConversationItem[]; readonly truncated: boolean } {
  let truncated = false;
  let nextItem = item;
  if (nextItem.content.length > MAX_CONVERSATION_CHARACTERS) {
    nextItem = Object.freeze({
      ...nextItem,
      content: nextItem.content.slice(0, MAX_CONVERSATION_CHARACTERS),
      truncated: true,
    });
    truncated = true;
  }
  const items = [...existing, nextItem];
  let characters = items.reduce((total, candidate) => total + candidate.content.length, 0);
  while (items.length > MAX_CONVERSATION_ITEMS
    || (characters > MAX_CONVERSATION_CHARACTERS && items.length > 1)) {
    const removed = items.shift();
    if (removed !== undefined) characters -= removed.content.length;
    truncated = true;
  }
  return { items: Object.freeze(items), truncated };
}

function sessionMatches(session: SessionSummary, tokens: readonly string[]): boolean {
  const searchable = normalizeSessionSearch([
    session.title,
    session.sessionId,
    session.provider,
    session.model,
    session.reasoningEffort,
    session.completion,
    session.forkedFromSessionId,
  ].join(" "));
  return tokens.every((token) => searchable.includes(token));
}

function normalizeSessionSearch(value: string): string {
  return value.toLocaleLowerCase("en-US").replace(/\s+/gu, " ").trim();
}

function appendActivity(
  existing: readonly TerminalActivity[],
  activity: TerminalActivity,
): readonly TerminalActivity[] {
  return existing.length >= MAX_ACTIVITIES
    ? [...existing.slice(existing.length - MAX_ACTIVITIES + 1), activity]
    : [...existing, activity];
}

function activityFrom(event: AppEvent): TerminalActivity {
  return Object.freeze({
    id: event.eventId,
    type: event.type,
    title: titleFor(event),
    detail: detailFor(event),
    authoritative: event.authoritative,
    occurredAt: event.occurredAt,
  });
}

function restoredToolActivity(
  sequence: number,
  runId: string,
  toolCallId: string,
  toolName: string,
  outcome: string,
  errorCode: string,
  occurredAt: string,
): TerminalActivity {
  const status = outcome || "UNKNOWN";
  const detail = [
    `outcome=${status}`,
    errorCode.length > 0 ? `error=${errorCode}` : "",
    `run=${runId}`,
    `call=${toolCallId}`,
  ].filter((part) => part.length > 0).join(" · ");
  return Object.freeze({
    id: `committed-tool-${sequence}-${toolCallId}`,
    type: "tool/restored",
    title: `${toolName} · ${status}`,
    detail: bounded(detail),
    authoritative: true,
    occurredAt,
  });
}

function titleFor(event: AppEvent): string {
  if (event.type.startsWith("tool/")) {
    return `${event.type} ${stringField(event.data, "toolName")}`.trim();
  }
  if (event.type === "approval/requested") {
    return `approval · ${nestedString(event.data, "tool", "name")}`;
  }
  return event.type;
}

function detailFor(event: AppEvent): string {
  const preferred = ["explanation", "reasonCode", "state", "runtimeCode"];
  for (const key of preferred) {
    const value = stringField(event.data, key);
    if (value.length > 0) return bounded(value);
  }
  const entries = Object.entries(event.data)
    .filter(([, value]) => typeof value === "string")
    .slice(0, 4)
    .map(([key, value]) => `${key}=${bounded(String(value))}`);
  return entries.join(" · ");
}

function approvalFrom(event: AppEvent): TerminalApproval | undefined {
  return parseApprovalEvidence(event);
}

function stringField(record: Readonly<Record<string, JsonValue>>, key: string): string {
  const value = record[key];
  return typeof value === "string" ? value : "";
}

function nestedString(
  record: Readonly<Record<string, JsonValue>>,
  parent: string,
  child: string,
): string {
  const nested = recordField(record, parent);
  return nested === undefined ? "" : stringField(nested, child);
}

function recordField(
  record: Readonly<Record<string, JsonValue>>,
  key: string,
): Readonly<Record<string, JsonValue>> | undefined {
  const value = record[key];
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? value as Readonly<Record<string, JsonValue>>
    : undefined;
}

function bounded(value: string): string {
  return value.length <= MAX_DETAIL_CHARACTERS
    ? value
    : `${value.slice(0, MAX_DETAIL_CHARACTERS)}…`;
}
