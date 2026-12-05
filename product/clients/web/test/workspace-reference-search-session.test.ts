import { describe, expect, test, vi } from "vitest";
import type {
  WorkspaceReferenceSearchResult,
  WorkspaceReferenceSearchSessionParams,
  WorkspaceReferenceSearchSessionStopParams,
} from "@ohyusu/longo-app-client/client";
import { WorkspaceReferenceSearchSession } from "@/app/bootstrap/workspace-reference-search-session";

const emptyResult = (query: string): WorkspaceReferenceSearchResult => ({
  query,
  candidates: [],
  totalMatches: 0,
  truncated: false,
  coverage: "COMPLETE",
  truncationReasons: [],
});

describe("WorkspaceReferenceSearchSession", () => {
  test("reuses one Java search session while typing and releases it after idle", async () => {
    vi.useFakeTimers();
    const searches: WorkspaceReferenceSearchSessionParams[] = [];
    const stops: WorkspaceReferenceSearchSessionStopParams[] = [];
    const client = {
      searchWorkspaceReferencesInSession: vi.fn(async (
        params: WorkspaceReferenceSearchSessionParams,
      ) => {
        searches.push(params);
        return emptyResult(params.query);
      }),
      stopWorkspaceReferenceSearch: vi.fn(async (
        params: WorkspaceReferenceSearchSessionStopParams,
      ) => {
        stops.push(params);
        return { searchSessionId: params.searchSessionId, stopped: true };
      }),
    };
    let identity = 0;
    const session = new WorkspaceReferenceSearchSession(
      client,
      () => `workspace-search:${String(++identity).padStart(32, "0")}`,
      3_000,
    );

    await session.search({ sessionId: "session-worktree", query: "a", kinds: ["FILE", "DIRECTORY"], limit: 40 });
    vi.advanceTimersByTime(2_000);
    await session.search({ sessionId: "session-worktree", query: "agent", kinds: ["FILE", "DIRECTORY"], limit: 40 });

    expect(searches).toHaveLength(2);
    expect(searches[1]?.searchSessionId).toBe(searches[0]?.searchSessionId);
    expect(stops).toHaveLength(0);

    vi.advanceTimersByTime(3_000);
    expect(stops).toEqual([{ sessionId: "session-worktree", searchSessionId: searches[0]?.searchSessionId }]);

    await session.search({ sessionId: "session-worktree", query: "runtime", kinds: ["FILE"], limit: 20 });
    expect(searches[2]?.searchSessionId).not.toBe(searches[0]?.searchSessionId);
    vi.useRealTimers();
  });

  test("does not expire a session while an overlapping search is still active", async () => {
    vi.useFakeTimers();
    let releaseSecond!: () => void;
    const secondPending = new Promise<void>((resolve) => {
      releaseSecond = resolve;
    });
    let calls = 0;
    const stopWorkspaceReferenceSearch = vi.fn(async (
      params: WorkspaceReferenceSearchSessionStopParams,
    ) => ({ searchSessionId: params.searchSessionId, stopped: true }));
    const client = {
      searchWorkspaceReferencesInSession: vi.fn(async (
        params: WorkspaceReferenceSearchSessionParams,
      ) => {
        calls += 1;
        if (calls === 2) await secondPending;
        return emptyResult(params.query);
      }),
      stopWorkspaceReferenceSearch,
    };
    const session = new WorkspaceReferenceSearchSession(
      client,
      () => `workspace-search:${"a".repeat(32)}`,
      3_000,
    );

    const first = session.search({ sessionId: "", query: "a", kinds: ["FILE"], limit: 20 });
    const second = session.search({ sessionId: "", query: "agent", kinds: ["FILE"], limit: 20 });
    await first;
    vi.advanceTimersByTime(4_000);
    expect(stopWorkspaceReferenceSearch).not.toHaveBeenCalled();

    releaseSecond();
    await second;
    vi.advanceTimersByTime(3_000);
    expect(stopWorkspaceReferenceSearch).toHaveBeenCalledOnce();
    vi.useRealTimers();
  });

  test("releases the previous workspace lease before searching another task environment", async () => {
    const searches: WorkspaceReferenceSearchSessionParams[] = [];
    const stops: WorkspaceReferenceSearchSessionStopParams[] = [];
    let identity = 0;
    const session = new WorkspaceReferenceSearchSession({
      searchWorkspaceReferencesInSession: vi.fn(async (params) => {
        searches.push(params);
        return emptyResult(params.query);
      }),
      stopWorkspaceReferenceSearch: vi.fn(async (params) => {
        stops.push(params);
        return { searchSessionId: params.searchSessionId, stopped: true };
      }),
    }, () => `workspace-search:${String(++identity).padStart(32, "0")}`, 60_000);

    await session.search({ sessionId: "session-local", query: "local", kinds: ["FILE"], limit: 20 });
    await session.search({ sessionId: "session-worktree", query: "isolated", kinds: ["FILE"], limit: 20 });

    expect(searches).toHaveLength(2);
    expect(searches[1]?.searchSessionId).not.toBe(searches[0]?.searchSessionId);
    expect(stops).toEqual([{
      sessionId: "session-local",
      searchSessionId: searches[0]?.searchSessionId,
    }]);
    session.close();
  });
});
