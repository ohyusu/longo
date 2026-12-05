import type {
  LongoAppClient,
  WorkspaceReferenceSearchParams,
  WorkspaceReferenceSearchResult,
} from "@ohyusu/longo-app-client/client";

type WorkspaceReferenceSearchClient = Pick<
  LongoAppClient,
  "searchWorkspaceReferencesInSession" | "stopWorkspaceReferenceSearch"
>;

/**
 * Reuses one Java-owned, query-neutral workspace observation while the user is
 * actively refining a reference query. The browser owns only its short-lived
 * lease identity; indexing, bounds and reference truth remain in Product Host.
 */
export class WorkspaceReferenceSearchSession {
  private searchSessionId = "";
  private executionSessionId = "";
  private activeSearches = 0;
  private stopTimer: ReturnType<typeof globalThis.setTimeout> | undefined;

  public constructor(
    private readonly client: WorkspaceReferenceSearchClient,
    private readonly createSessionId: () => string,
    private readonly idleMilliseconds = 3_000,
  ) {}

  public async search(
    params: WorkspaceReferenceSearchParams,
  ): Promise<WorkspaceReferenceSearchResult> {
    if (this.searchSessionId.length > 0 && this.executionSessionId !== params.sessionId) {
      this.stopActiveSession();
    }
    this.executionSessionId = params.sessionId;
    this.cancelScheduledStop();
    this.activeSearches += 1;
    try {
      return await this.client.searchWorkspaceReferencesInSession({
        searchSessionId: this.activeSessionId(),
        ...params,
      });
    } finally {
      this.activeSearches -= 1;
      if (this.activeSearches === 0) {
        this.scheduleStop();
      }
    }
  }

  public close(): void {
    this.cancelScheduledStop();
    this.stopActiveSession();
  }

  private activeSessionId(): string {
    if (this.searchSessionId.length === 0) {
      this.searchSessionId = this.createSessionId();
    }
    return this.searchSessionId;
  }

  private scheduleStop(): void {
    this.cancelScheduledStop();
    this.stopTimer = globalThis.setTimeout(() => {
      this.stopTimer = undefined;
      this.stopActiveSession();
    }, this.idleMilliseconds);
  }

  private cancelScheduledStop(): void {
    if (this.stopTimer !== undefined) {
      globalThis.clearTimeout(this.stopTimer);
      this.stopTimer = undefined;
    }
  }

  private stopActiveSession(): void {
    const searchSessionId = this.searchSessionId;
    const sessionId = this.executionSessionId;
    this.searchSessionId = "";
    this.executionSessionId = "";
    if (searchSessionId.length === 0) {
      return;
    }
    void this.client.stopWorkspaceReferenceSearch({ sessionId, searchSessionId }).catch(() => undefined);
  }
}
