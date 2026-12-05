import { createEmptyProjectionSnapshot, type ProjectionStore } from "@ohyusu/longo-app-client/projection";
import type { WorkbenchActions } from "@/product/shell/workbench-actions";
import type { AppTransportState } from "@/transport/app-websocket-transport";
import type { RendererBootstrap } from "./authenticate-browser";

export function protocolApprovalPolicy(
  policy: "request-approval" | "auto-review" | "full-access",
): "REQUEST_APPROVAL" | "AUTO_REVIEW" | "FULL_ACCESS" {
  switch (policy) {
    case "auto-review": return "AUTO_REVIEW";
    case "full-access": return "FULL_ACCESS";
    default: return "REQUEST_APPROVAL";
  }
}

export function normalizedTextMediaType(value: string): string | undefined {
  const exact = value.trim().toLowerCase().split(";", 1)[0] || "text/plain";
  if (exact.startsWith("text/")) return exact;
  if (exact === "application/json"
    || exact === "application/xml"
    || exact === "application/yaml"
    || exact === "application/x-yaml") return exact;
  return undefined;
}

export function safeAttachmentLabel(value: string): string {
  const safe = Array.from(value.trim()).map((character) => {
    const codePoint = character.codePointAt(0)!;
    return codePoint < 32 || codePoint === 127
      || /\p{Cf}/u.test(character) ? "�" : character;
  }).join("");
  return (safe || "attachment.txt").slice(0, 380);
}

export function emptyReferenceSearch(): Awaited<
  ReturnType<WorkbenchActions["searchReferences"]>
> {
  return {
    references: [],
    coverage: "COMPLETE",
    totalMatches: 0,
    truncated: false,
    truncationReasons: [],
  };
}

export function connectionView(
  state: AppTransportState,
  projection: ProjectionStore,
) {
  const current = projection.getSnapshot().connection;
  switch (state.status) {
    case "connecting":
    case "reconnecting":
      return {
        status: state.status,
        epoch: current.epoch,
        sequence: current.sequence,
        detail: state.detail,
      } as const;
    case "ready":
      return {
        status: "ready",
        epoch: state.epoch,
        sequence: state.sequence,
        detail: "connection.ready",
      } as const;
    case "resyncing":
      return {
        status: "resyncing",
        epoch: state.epoch,
        sequence: state.sequence,
        detail: `connection.resyncing:${state.reason}`,
      } as const;
    case "closed":
      return {
        status: "closed",
        epoch: current.epoch,
        sequence: current.sequence,
        detail: state.detail,
      } as const;
  }
}

/**
 * The transport intentionally closes after a resync snapshot. Keep that
 * causal signal separate from the final closed state so bootstrap can retry
 * exactly once with the persisted authority cursor.
 */
export function shouldRetryAfterResync(
  resyncRequested: boolean,
  lastState: AppTransportState | undefined,
  attempt: number,
): boolean {
  return attempt === 0 && (resyncRequested || lastState?.status === "resyncing");
}

/**
 * Reattached Run preservation is scoped to the Session that owns the Run.
 * Another Session may be running in parallel and must not change how the
 * selected Session's authoritative hydrate clears transient presentation.
 */
export function shouldPreserveReattachedRun(
  runningSessionIds: ReadonlySet<string>,
  selectedSessionId: string,
): boolean {
  return selectedSessionId.length > 0 && runningSessionIds.has(selectedSessionId);
}

export function authoritativeEmptySnapshot(bootstrap: RendererBootstrap) {
  void bootstrap;
  return createEmptyProjectionSnapshot();
}
