import type {
  SessionRunEvidenceParams,
  SessionRunEvidenceResult,
} from "@ohyusu/longo-app-client/client";
import { describe, expect, test } from "vitest";
import {
  openSessionRunEvidenceWindow,
  prependSessionRunEvidenceWindow,
} from "@/app/bootstrap/session-run-evidence-window";

describe("Session run-evidence window", () => {
  test("opens only the newest bounded page before the workbench renders", async () => {
    const requests: SessionRunEvidenceParams[] = [];
    const client = {
      readSessionRunEvidence: async (params: SessionRunEvidenceParams) => {
        requests.push(params);
        return page(params, [9, 10], true, 9);
      },
    };

    const window = await openSessionRunEvidenceWindow(client, "session-1", 10, 2);

    expect(requests).toEqual([{
      sessionId: "session-1",
      snapshotVersion: 10,
      beforeVersion: 0,
      maxItems: 2,
    }]);
    expect(window).toMatchObject({
      snapshotVersion: 10,
      nextBeforeVersion: 9,
      hasMore: true,
      pagesLoaded: 1,
    });
  });

  test("keeps the earlier evidence notice when the client page budget is spent", async () => {
    const client = { readSessionRunEvidence: async (params: SessionRunEvidenceParams) => page(params, [4], true, 4) };
    const next = await prependSessionRunEvidenceWindow(client, { sessionId: "s", snapshotVersion: 10,
      nextBeforeVersion: 5, hasMore: true, items: evidence([5]), pagesLoaded: 19 }, 1);
    expect(next).toMatchObject({ hasMore: false, hasEarlierEvidence: true, pagesLoaded: 20 });
  });

  test("prepends exactly one older page against the frozen snapshot", async () => {
    const requests: SessionRunEvidenceParams[] = [];
    const client = {
      readSessionRunEvidence: async (params: SessionRunEvidenceParams) => {
        requests.push(params);
        return page(params, [5, 7], false, 0);
      },
    };
    const current = {
      sessionId: "session-1",
      snapshotVersion: 10,
      nextBeforeVersion: 9,
      items: evidence([9, 10]),
      hasMore: true,
      pagesLoaded: 1,
    };

    const next = await prependSessionRunEvidenceWindow(client, current, 2);

    expect(requests).toEqual([{
      sessionId: "session-1",
      snapshotVersion: 10,
      beforeVersion: 9,
      maxItems: 2,
    }]);
    expect(next.items.map((item) => item.sessionVersion)).toEqual([5, 7, 9, 10]);
    expect(next).toMatchObject({ hasMore: false, pagesLoaded: 2 });
  });
});

function page(
  params: SessionRunEvidenceParams,
  versions: readonly number[],
  hasMore: boolean,
  nextBeforeVersion: number,
): SessionRunEvidenceResult {
  return {
    sessionId: params.sessionId,
    found: true,
    snapshotVersion: params.snapshotVersion,
    beforeVersion: params.beforeVersion === 0
      ? params.snapshotVersion + 1 : params.beforeVersion,
    items: evidence(versions),
    hasMore,
    nextBeforeVersion,
  };
}

function evidence(versions: readonly number[]) {
  return versions.map((sessionVersion) => ({
    sessionVersion,
    runId: `run-${sessionVersion}`,
    occurredAt: `2026-08-15T08:${sessionVersion.toString().padStart(2, "0")}:00Z`,
    terminalType: "FAILED" as const,
    data: {},
  }));
}
