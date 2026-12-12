import type { PromptDraft } from "@ohyusu/longo-app-client/prompt";
import {
  promptDraftFromProductState,
  promptDraftToProductState,
} from "@ohyusu/longo-app-client/prompt";

const STORAGE_KEY_PREFIX = "compileflow.product.draft-recovery.v1:";
const MAX_ENVELOPE_CHARACTERS = 384 * 1_024;

interface DraftRecoveryEnvelope {
  readonly schemaVersion: 1;
  readonly sessionId: string;
  readonly baseRevision: number;
  readonly token: string;
  readonly draft: ReturnType<typeof promptDraftToProductState>;
}

export interface RecoveredDraft {
  readonly token: string;
  readonly draft: PromptDraft;
}

/**
 * A page-lifetime write-ahead buffer for the short interval before Java Product
 * State acknowledges a structured Composer draft. It is crash recovery only:
 * Java remains the durable cross-host authority and Lexical state never enters
 * this envelope.
 */
export function stageDraftRecovery(
  storage: Storage,
  sessionId: string,
  baseRevision: number,
  draft: PromptDraft,
): string | undefined {
  try {
    const token = crypto.randomUUID();
    const envelope: DraftRecoveryEnvelope = {
      schemaVersion: 1,
      sessionId,
      baseRevision,
      token,
      draft: promptDraftToProductState(draft),
    };
    const encoded = JSON.stringify(envelope);
    if (encoded.length > MAX_ENVELOPE_CHARACTERS) return undefined;
    storage.setItem(storageKey(sessionId), encoded);
    return token;
  } catch {
    return undefined;
  }
}

export function recoverDraft(
  storage: Storage,
  sessionId: string,
  durableRevision: number,
): RecoveredDraft | undefined {
  const envelope = readEnvelope(storage, sessionId);
  if (envelope === undefined) return undefined;
  if (envelope.sessionId !== sessionId || envelope.baseRevision !== durableRevision) {
    clear(storage, sessionId);
    return undefined;
  }
  try {
    return Object.freeze({
      token: envelope.token,
      draft: promptDraftFromProductState(envelope.draft),
    });
  } catch {
    clear(storage, sessionId);
    return undefined;
  }
}

/**
 * Clear the exact draft Java acknowledged. If the user typed again while that
 * save was in flight, retain the newer draft and rebase it onto the returned
 * durable revision so a Renderer reload can still recover it.
 */
export function acknowledgeDraftRecovery(
  storage: Storage,
  sessionId: string,
  acknowledgedToken: string,
  durableRevision: number,
): void {
  const envelope = readEnvelope(storage, sessionId);
  if (envelope === undefined || envelope.sessionId !== sessionId || envelope.baseRevision > durableRevision) return;
  if (envelope.token === acknowledgedToken) {
    clear(storage, sessionId);
    return;
  }
  try {
    storage.setItem(storageKey(sessionId), JSON.stringify({
      ...envelope,
      baseRevision: durableRevision,
    } satisfies DraftRecoveryEnvelope));
  } catch {
    // Java Product State remains authoritative if ephemeral recovery is unavailable.
  }
}

function readEnvelope(storage: Storage, sessionId: string): DraftRecoveryEnvelope | undefined {
  try {
    const encoded = storage.getItem(storageKey(sessionId));
    if (encoded === null || encoded.length === 0
      || encoded.length > MAX_ENVELOPE_CHARACTERS) {
      if (encoded !== null) clear(storage, sessionId);
      return undefined;
    }
    const value: unknown = JSON.parse(encoded);
    if (!isRecord(value)
      || Object.keys(value).sort().join(",") !== "baseRevision,draft,schemaVersion,sessionId,token"
      || value.schemaVersion !== 1
      || typeof value.sessionId !== "string"
      || value.sessionId.length > 256
      || !Number.isSafeInteger(value.baseRevision)
      || (value.baseRevision as number) < 0
      || typeof value.token !== "string"
      || !/^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/u
        .test(value.token)
      || !isRecord(value.draft)) {
      clear(storage, sessionId);
      return undefined;
    }
    return value as unknown as DraftRecoveryEnvelope;
  } catch {
    clear(storage, sessionId);
    return undefined;
  }
}

function clear(storage: Storage, sessionId: string): void {
  try {
    storage.removeItem(storageKey(sessionId));
  } catch {
    // Ephemeral recovery is fail-open by design.
  }
}

function storageKey(sessionId: string): string {
  return `${STORAGE_KEY_PREFIX}${encodeURIComponent(sessionId)}`;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
