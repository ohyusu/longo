import type {
  InitializeResult,
  TerminalCloseParams,
  TerminalCloseResult,
  TerminalListParams,
  TerminalListResult,
  TerminalOpenParams,
  TerminalOpenResult,
  TerminalReadParams,
  TerminalReadResult,
  TerminalResizeParams,
  TerminalResizeResult,
  TerminalSnapshot,
  TerminalWriteParams,
  TerminalWriteResult,
} from "../../protocol/generated/app-protocol.js";
import { hasExactKeys, isCanonicalText, isIntegerInRange, isRecord } from "./protocol-value-validation.js";
import { AppProtocolViolation } from "./errors.js";

export function assertTerminalIdentity(value: string): void {
  if (value.trim().length === 0 || value.length > 160) {
    throw new TypeError("Invalid terminal identity");
  }
}

function invalidTerminalResult(): AppProtocolViolation {
  return new AppProtocolViolation(
    "client.result-invalid",
    "Invalid terminal result",
  );
}

function requireTerminalCapabilities(
  initialized: InitializeResult | undefined,
): InitializeResult["capabilities"] {
  const capabilities = initialized?.capabilities;
  if (capabilities?.interactiveTerminals !== true) {
    throw invalidTerminalResult();
  }
  return capabilities;
}

export function assertTerminalDimensions(columns: number, rows: number): void {
  if (
    !Number.isInteger(columns) ||
    columns < 20 ||
    columns > 1_000 ||
    !Number.isInteger(rows) ||
    rows < 4 ||
    rows > 500
  ) {
    throw new TypeError("Invalid terminal dimensions");
  }
}

function assertTerminalSnapshot(value: unknown, sessionId?: string): TerminalSnapshot {
  if (!isRecord(value)
    || !hasExactKeys(value, ["terminalId", "sessionId", "title", "status", "outputCursor", "exitCode"])
    || typeof value.terminalId !== "string" || value.terminalId.trim().length === 0
    || value.terminalId.length > 160
    || typeof value.sessionId !== "string" || !isCanonicalText(value.sessionId, 160)
    || value.sessionId.length > 160
    || (sessionId !== undefined && value.sessionId !== sessionId)
    || typeof value.title !== "string" || value.title.trim().length === 0 || value.title.length > 160
    || (value.status !== "RUNNING" && value.status !== "EXITED")
    || !isIntegerInRange(value.outputCursor, 0, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(value.exitCode, -1, Number.MAX_SAFE_INTEGER)
    || (value.status === "RUNNING" && value.exitCode !== -1)
    || (value.status === "EXITED" && value.exitCode < 0)) {
      throw invalidTerminalResult();
  }
  return value as unknown as TerminalSnapshot;
}

export function assertTerminalListResult(
  value: unknown,
  params: TerminalListParams,
  initialized: InitializeResult | undefined,
): TerminalListResult {
  const capabilities = requireTerminalCapabilities(initialized);
  if (!isRecord(value) || !hasExactKeys(value, ["terminals"])
    || !Array.isArray(value.terminals)
    || value.terminals.length > capabilities.maxTerminalSessions) {
    throw invalidTerminalResult();
  }
  const identities = new Set<string>();
  for (const item of value.terminals) {
    const terminal = assertTerminalSnapshot(item, params.sessionId);
    if (identities.has(terminal.terminalId)) {
      throw invalidTerminalResult();
    }
    identities.add(terminal.terminalId);
  }
  return value as unknown as TerminalListResult;
}

function assertTerminalOutputResult(
  value: unknown,
  terminal: TerminalSnapshot,
  requestedCursor: number,
  maxCharacters: number,
): void {
  if (!isRecord(value) || typeof value.output !== "string" || value.output.length > maxCharacters
    || !isIntegerInRange(value.nextCursor, 0, terminal.outputCursor)
    || typeof value.truncated !== "boolean") {
    throw invalidTerminalResult();
  }
  const start = value.nextCursor - value.output.length;
  if (start < requestedCursor || value.truncated !== (start > requestedCursor)) {
    throw invalidTerminalResult();
  }
}

export function assertTerminalOpenResult(
  value: unknown,
  params: TerminalOpenParams,
  initialized: InitializeResult | undefined,
): TerminalOpenResult {
  const capabilities = requireTerminalCapabilities(initialized);
  if (!isRecord(value) || !hasExactKeys(value, ["terminal", "output", "nextCursor", "truncated"])) {
    throw invalidTerminalResult();
  }
  const terminal = assertTerminalSnapshot(value.terminal, params.sessionId);
  assertTerminalOutputResult(value, terminal, 0, capabilities.maxTerminalReadCharacters);
  return value as unknown as TerminalOpenResult;
}

export function assertTerminalReadResult(
  value: unknown,
  params: TerminalReadParams,
  initialized: InitializeResult | undefined,
): TerminalReadResult {
  requireTerminalCapabilities(initialized);
  if (!isRecord(value) || !hasExactKeys(value, ["terminal", "output", "nextCursor", "truncated"])) {
    throw invalidTerminalResult();
  }
  const terminal = assertTerminalSnapshot(value.terminal);
  if (terminal.terminalId !== params.terminalId) {
    throw invalidTerminalResult();
  }
  assertTerminalOutputResult(value, terminal, params.cursor, params.maxCharacters);
  return value as unknown as TerminalReadResult;
}

export function assertTerminalWriteResult(value: unknown, params: TerminalWriteParams): TerminalWriteResult {
  if (!isRecord(value) || !hasExactKeys(value, ["terminalId", "accepted"])
    || value.terminalId !== params.terminalId || typeof value.accepted !== "boolean") {
    throw invalidTerminalResult();
  }
  return value as unknown as TerminalWriteResult;
}

export function assertTerminalResizeResult(value: unknown, params: TerminalResizeParams): TerminalResizeResult {
  if (!isRecord(value) || !hasExactKeys(value, ["terminalId", "columns", "rows", "accepted"])
    || value.terminalId !== params.terminalId || value.columns !== params.columns || value.rows !== params.rows
    || typeof value.accepted !== "boolean") {
    throw invalidTerminalResult();
  }
  return value as unknown as TerminalResizeResult;
}

export function assertTerminalCloseResult(value: unknown, params: TerminalCloseParams): TerminalCloseResult {
  if (!isRecord(value) || !hasExactKeys(value, ["terminalId", "closed"])
    || value.terminalId !== params.terminalId || typeof value.closed !== "boolean") {
    throw invalidTerminalResult();
  }
  return value as unknown as TerminalCloseResult;
}
