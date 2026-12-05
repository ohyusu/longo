import type { TerminalReadResult } from "@ohyusu/longo-app-client/client";
import { describe, expect, test } from "vitest";
import { nextTerminalReadDelay } from "@/product/terminal/terminal-polling";

describe("nextTerminalReadDelay", () => {
  test("stops after the authoritative exited cursor is fully drained", () => {
    expect(nextTerminalReadDelay(readResult("EXITED", 12, 12, "done"))).toBeUndefined();
  });

  test("drains retained exited output without adding an idle delay", () => {
    expect(nextTerminalReadDelay(readResult("EXITED", 8, 12, "page"))).toBe(0);
  });

  test("keeps responsive and idle running intervals distinct", () => {
    expect(nextTerminalReadDelay(readResult("RUNNING", 12, 12, "chunk"))).toBe(50);
    expect(nextTerminalReadDelay(readResult("RUNNING", 12, 12, ""))).toBe(180);
  });
});

function readResult(
  status: "RUNNING" | "EXITED",
  nextCursor: number,
  outputCursor: number,
  output: string,
): TerminalReadResult {
  return {
    terminal: {
      terminalId: "terminal-1",
      sessionId: "session-1",
      title: "zsh",
      status,
      outputCursor,
      exitCode: status === "EXITED" ? 0 : -1,
    },
    output,
    nextCursor,
    truncated: false,
  };
}
