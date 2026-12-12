import type {
  LongoAppClient,
  SessionRunEvidence,
  SessionRunEvidenceResult,
} from "@ohyusu/longo-app-client/client";

export interface SessionRunEvidenceWindow {
  readonly sessionId: string;
  readonly snapshotVersion: number;
  readonly nextBeforeVersion: number;
  readonly items: readonly SessionRunEvidence[];
  /** Further pages can be requested within the client budget. */
  readonly hasMore: boolean;
  /** The server still has facts outside this window. */
  readonly hasEarlierEvidence?: boolean;
  readonly pagesLoaded: number;
}

type RunEvidenceReader = Pick<LongoAppClient, "readSessionRunEvidence">;

/** Opens only the newest bounded evidence window from one fixed Java Session snapshot. */
export async function openSessionRunEvidenceWindow(
  client: RunEvidenceReader,
  sessionId: string,
  snapshotVersion: number,
  maxItems: number,
): Promise<SessionRunEvidenceWindow | undefined> {
  const page = await client.readSessionRunEvidence({
    sessionId,
    snapshotVersion,
    beforeVersion: 0,
    maxItems,
  });
  return sessionRunEvidenceWindowFromPage(page);
}

/** Projects one Java snapshot-bound evidence page without issuing another read. */
export function sessionRunEvidenceWindowFromPage(
  page: SessionRunEvidenceResult,
): SessionRunEvidenceWindow | undefined {
  if (!page.found) return undefined;
  return {
    sessionId: page.sessionId,
    snapshotVersion: page.snapshotVersion,
    nextBeforeVersion: page.nextBeforeVersion,
    items: page.items,
    hasMore: page.hasMore,
    hasEarlierEvidence: page.hasMore,
    pagesLoaded: 1,
  };
}

/** Prepends one older page without changing the frozen Java snapshot identity. */
export async function prependSessionRunEvidenceWindow(
  client: RunEvidenceReader,
  current: SessionRunEvidenceWindow,
  maxItems: number,
  maxPages = 20,
): Promise<SessionRunEvidenceWindow> {
  if (!current.hasMore || current.pagesLoaded >= maxPages) {
    return { ...current, hasMore: false };
  }
  const page = await client.readSessionRunEvidence({
    sessionId: current.sessionId,
    snapshotVersion: current.snapshotVersion,
    beforeVersion: current.nextBeforeVersion,
    maxItems,
  });
  if (!page.found) return { ...current, hasMore: false };
  const pagesLoaded = current.pagesLoaded + 1;
  return {
    sessionId: current.sessionId,
    snapshotVersion: current.snapshotVersion,
    nextBeforeVersion: page.nextBeforeVersion,
    items: [...page.items, ...current.items],
    hasMore: page.hasMore && pagesLoaded < maxPages,
    hasEarlierEvidence: page.hasMore,
    pagesLoaded,
  };
}
