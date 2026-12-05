import { describe, expect, test } from "vitest";
import type { AppEvent } from "@ohyusu/longo-app-client/client";
import { workspaceMayHaveChanged } from "@/app/bootstrap/runtime-event-rules";

describe("live Diff refresh routing", () => {
  test("refreshes after any settled write-capable tool but not ordinary reads", () => {
    expect(workspaceMayHaveChanged(toolFinished("apply_patch", "SUCCEEDED"))).toBe(true);
    expect(workspaceMayHaveChanged(toolFinished("edit_file", "SUCCEEDED"))).toBe(true);
    expect(workspaceMayHaveChanged(toolFinished("write_file", "SUCCEEDED"))).toBe(true);
    expect(workspaceMayHaveChanged(toolFinished("run_command", "SUCCEEDED"))).toBe(true);
    expect(workspaceMayHaveChanged(toolFinished("future_product_tool", "SUCCEEDED"))).toBe(true);

    expect(workspaceMayHaveChanged(toolFinished("read_file", "SUCCEEDED"))).toBe(false);
    expect(workspaceMayHaveChanged(toolFinished("read_files", "SUCCEEDED"))).toBe(false);
    expect(workspaceMayHaveChanged(toolFinished("search_files", "SUCCEEDED"))).toBe(false);
    expect(workspaceMayHaveChanged(toolFinished("list_files", "SUCCEEDED"))).toBe(false);
    expect(workspaceMayHaveChanged(toolFinished("run_command", "KNOWN_FAILURE"))).toBe(true);
    expect(workspaceMayHaveChanged(toolFinished("apply_patch", "FAILED"))).toBe(true);
  });
});

function toolFinished(toolName: string, outcome: string): AppEvent {
  return {
    schemaVersion: 1,
    eventId: `event:${toolName}:${outcome}`,
    sessionId: "session_1",
    runId: "run_1",
    turnId: "turn_1",
    toolCallId: `call:${toolName}`,
    sequence: 1,
    occurredAt: "2026-09-20T00:00:00Z",
    type: "tool/finished",
    authoritative: true,
    data: { toolName, outcome },
  };
}
