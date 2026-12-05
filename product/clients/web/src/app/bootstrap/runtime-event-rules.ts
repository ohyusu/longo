import type {
  AppEvent,
  SessionRunEvidence,
} from "@ohyusu/longo-app-client/client";

const WORKSPACE_READ_ONLY_TOOL_NAMES = new Set([
  "read_file",
  "read_files",
  "search_files",
  "list_files",
]);

export function restoredTerminalEvent(
  sessionId: string,
  item: SessionRunEvidence,
): AppEvent {
  return {
    schemaVersion: 1,
    eventId: `restored-terminal:${item.runId}`,
    sessionId,
    runId: item.runId,
    turnId: "",
    toolCallId: "",
    sequence: 1,
    occurredAt: item.occurredAt,
    type: item.terminalType === "COMPLETED" ? "run/completed" : "run/failed",
    authoritative: true,
    data: item.data,
  };
}

export function workspaceMayHaveChanged(event: AppEvent): boolean {
  if (event.type !== "tool/finished") {
    return false;
  }
  const toolName = event.data.toolName;
  // This is only a refresh hint; Java remains the authority and may return an
  // empty Diff. Unknown future tools are treated conservatively so a new
  // Product write capability cannot silently leave Review stale.
  return typeof toolName === "string"
    && toolName.length > 0
    && !WORKSPACE_READ_ONLY_TOOL_NAMES.has(toolName);
}
