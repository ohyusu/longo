import { expect, test } from "@playwright/test";
import type { openJournalProbe } from "./fixtures/session-command-journal";

declare global {
  interface Window {
    commandProbe: Awaited<ReturnType<typeof openJournalProbe>>;
    commandSubmission: Promise<void>;
    releaseJournalLock: () => void;
  }
}

test("two same-origin pages retain distinct originals before offering them to the authority", async ({ context }) => {
  const pages = await Promise.all([context.newPage(), context.newPage()]);
  await context.route("**/journal-test-page", route => route.fulfill({ contentType: "text/html", body: "<!doctype html>" }));
  const [key] = await Promise.all(pages.map(async (page, i) => {
    await page.goto("/journal-test-page");
    return page.evaluate(async sessionId => {
      const fixturePath = "/test/e2e/fixtures/session-command-journal.ts";
      const fixture = await import(fixturePath) as typeof import("./fixtures/session-command-journal");
      window.commandProbe = await fixture.openJournalProbe(sessionId);
      return fixture.journalKey;
    }, "task-" + i);
  }));
  const first = pages[0]!;
  await first.evaluate(async journalKey => {
    let acquired!: () => void;
    const entered = new Promise<void>(ok => { acquired = ok; });
    void navigator.locks.request(journalKey, () => new Promise<void>(release => {
      window.releaseJournalLock = release;
      acquired();
    }));
    await entered;
  }, key!);
  try {
    await Promise.all(pages.map(page => page.evaluate(() => { window.commandSubmission = window.commandProbe.submit(); })));
    await expect.poll(() => first.evaluate(async journalKey =>
      (await navigator.locks.query()).pending?.filter(lock => lock.name === journalKey).length, key!)).toBe(2);
    expect(await first.evaluate(() => window.commandProbe.recover())).toEqual([]);
    expect(await Promise.all(pages.map(page => page.evaluate(() => window.commandProbe.offers)))).toEqual([[], []]);
  } finally {
    await first.evaluate(() => window.releaseJournalLock());
  }
  const offered = await Promise.all(pages.map(page => page.evaluate(async () => {
    await window.commandSubmission;
    return window.commandProbe.offers;
  })));
  expect(offered.map(keys => keys.length)).toEqual([1, 1]);
  expect(offered[0]![0]).not.toBe(offered[1]![0]);
  const recovered = await first.evaluate(() => window.commandProbe.recover());
  expect(recovered.sort((a, b) => a.sessionId.localeCompare(b.sessionId))).toEqual(
    offered.map((keys, i) => ({ sessionId: "task-" + i, key: keys[0], accepted: false })),
  );
});
