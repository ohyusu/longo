import type { TerminalReadResult } from "@ohyusu/longo-app-client/client";

/**
 * Polls only while a PTY can still produce output. Product Host publishes
 * EXITED after its reader reaches EOF, so a drained EXITED cursor is final.
 */
export function nextTerminalReadDelay(result: TerminalReadResult): number | undefined {
  if (result.terminal.status === "EXITED") {
    return result.nextCursor < result.terminal.outputCursor ? 0 : undefined;
  }
  return result.output.length > 0 ? 50 : 180;
}
