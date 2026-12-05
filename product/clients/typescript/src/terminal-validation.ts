import type { InitializeResult } from "../../protocol/generated/app-protocol.js";
import { AppProtocolViolation } from "./errors.js";

export function assertTerminalIdentity(value: string): void {
  if (value.trim().length === 0 || value.length > 160) {
    throw new TypeError("Invalid terminal identity");
  }
}

export function invalidTerminalResult(): AppProtocolViolation {
  return new AppProtocolViolation(
    "client.result-invalid",
    "Invalid terminal result",
  );
}

export function requireTerminalCapabilities(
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
