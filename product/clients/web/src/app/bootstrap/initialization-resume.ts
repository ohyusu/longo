import type { InitializeResult } from "@ohyusu/longo-app-client/client";

const INITIALIZATION_KEY = "compileflow.app-client.initialization.v1";

/**
 * Renderer-crash continuity only. This cache contains immutable capability
 * negotiation, never Agent/Session truth, and is accepted only for the exact
 * Java process epoch confirmed by server_hello.
 */
export function readRetainedInitialization(epoch: string): unknown | undefined {
  if (!validEpoch(epoch)) return undefined;
  try {
    const value: unknown = JSON.parse(window.sessionStorage.getItem(INITIALIZATION_KEY) ?? "null");
    return isRecord(value)
      && Object.keys(value).sort().join(",") === "epoch,result"
      && value.epoch === epoch
      ? value.result
      : undefined;
  } catch {
    return undefined;
  }
}

export function retainInitialization(epoch: string, result: InitializeResult): void {
  if (!validEpoch(epoch)) return;
  try {
    window.sessionStorage.setItem(INITIALIZATION_KEY, JSON.stringify({ epoch, result }));
  } catch {
    // Browser storage is an optimization for same-process Renderer recovery.
    // Java remains authoritative and a full Product restart remains safe.
  }
}

function validEpoch(value: string): boolean {
  return /^[A-Za-z0-9_-]{22}$/u.test(value);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
