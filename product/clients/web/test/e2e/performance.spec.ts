import { expect, test } from "@playwright/test";
import type { Page } from "@playwright/test";

// A browser long task remains a hard failure. The frame-gap budget is wider
// because it also measures OS scheduling when several headless browsers share
// one CI host; it is intentionally not presented as pure React render time.
const FRAME_P95_BUDGET_MS = Number(process.env.LONGO_FRAME_P95_BUDGET_MS ?? 60);
const STREAMING_INPUT_P95_BUDGET_MS = Number(
  process.env.LONGO_STREAMING_INPUT_P95_BUDGET_MS ?? 60,
);
const REVIEW_READY_BUDGET_MS = Number(process.env.LONGO_REVIEW_READY_BUDGET_MS ?? 8_000);
const INTERACTION_READY_BUDGET_MS = Number(process.env.LONGO_INTERACTION_READY_BUDGET_MS ?? 750);
const STARTUP_READY_BUDGET_MS = Number(process.env.LONGO_STARTUP_READY_BUDGET_MS ?? 5_000);

test.describe("real Chromium product performance gates", { tag: "@performance" }, () => {
  test("makes the shared Browser/Desktop renderer interactive without an unbounded startup surface", async ({ page }) => {
    await page.addInitScript(() => {
      const probe = { longTasks: [] as number[] };
      Object.defineProperty(window, "__longoStartupProbe", { value: probe });
      if (PerformanceObserver.supportedEntryTypes.includes("longtask")) {
        const observer = new PerformanceObserver((entries) => {
          for (const entry of entries.getEntries()) probe.longTasks.push(entry.duration);
        });
        observer.observe({ type: "longtask", buffered: true });
      }
    });
    await page.goto("/?fixture=empty");
    const composer = page.getByRole("textbox", { name: "任务输入" });
    await expect(composer).toBeVisible({ timeout: STARTUP_READY_BUDGET_MS });
    await expect(page.getByRole("heading", { name: /想在 longo 中完成什么/u })).toBeVisible();
    await expect(page.getByText("正在加载…", { exact: true })).toHaveCount(0);

    const metrics = await page.evaluate(() => {
      const probe = (window as typeof window & {
        __longoStartupProbe?: { readonly longTasks: readonly number[] };
      }).__longoStartupProbe;
      return {
        readyMs: performance.now(),
        domElements: document.querySelectorAll("*").length,
        maxLongTaskMs: Math.max(0, ...(probe?.longTasks ?? [])),
      };
    });

    expect(metrics.readyMs).toBeLessThanOrEqual(STARTUP_READY_BUDGET_MS);
    expect(metrics.domElements).toBeLessThan(1_500);
    expect(metrics.maxLongTaskMs).toBeLessThanOrEqual(500);
  });

  test("scrolls 1,000 authoritative Timeline rows without a long task or unbounded DOM", async ({ page }) => {
    await page.goto("/?fixture=long");
    await expect(page.locator("[data-timeline-key^='long-']").last()).toBeVisible();

    const metrics = await page.evaluate(async () => {
      const scroll = document.querySelector<HTMLElement>("[data-timeline-scroll]");
      if (scroll === null) throw new Error("Timeline scroll owner is unavailable");
      const startedAt = performance.now();
      const longTasks: number[] = [];
      const observer = PerformanceObserver.supportedEntryTypes.includes("longtask")
        ? new PerformanceObserver((entries) => {
            for (const entry of entries.getEntries()) {
              if (entry.startTime >= startedAt) longTasks.push(entry.duration);
            }
          })
        : undefined;
      observer?.observe({ type: "longtask", buffered: true });
      const frames: number[] = [];
      let previous = performance.now();
      for (let frame = 0; frame < 48; frame++) {
        await new Promise<void>((resolve) => requestAnimationFrame((time) => {
          frames.push(time - previous);
          previous = time;
          const progress = (frame + 1) / 48;
          scroll.scrollTop = (scroll.scrollHeight - scroll.clientHeight) * (1 - progress);
          scroll.dispatchEvent(new Event("scroll"));
          resolve();
        }));
      }
      await new Promise<void>((resolve) => requestAnimationFrame(() => resolve()));
      observer?.takeRecords().forEach((entry) => {
        if (entry.startTime >= startedAt) longTasks.push(entry.duration);
      });
      observer?.disconnect();
      const sortedFrames = [...frames].sort((left, right) => left - right);
      return {
        frameP95Ms: sortedFrames[Math.min(sortedFrames.length - 1, Math.floor(sortedFrames.length * 0.95))] ?? 0,
        maxFrameMs: Math.max(0, ...frames),
        longTasks,
        renderedRows: document.querySelectorAll("[data-timeline-key]").length,
      };
    });

    expect(metrics.renderedRows).toBeLessThan(60);
    expect(metrics.longTasks).toEqual([]);
    expect(metrics.frameP95Ms).toBeLessThanOrEqual(FRAME_P95_BUDGET_MS);
  });

  test("coalesces sustained streaming within the frame and DOM budgets", async ({ page }) => {
    await page.goto("/?fixture=streaming");
    await expect(page.locator("[data-timeline-key^='long-299-']")).toBeVisible();
    await installInteractionProbe(page, "streaming");

    const composer = page.getByRole("textbox", { name: "任务输入" });
    await composer.fill("验证持续流式输出性能");
    await markInteraction(page, "streaming");
    await page.locator("[data-composer-action='steer']").click();
    const liveRow = page.locator("[data-timeline-key='fixture-live-assistant']");
    await expect(liveRow).toContainText("流式片段 20。", { timeout: 5_000 });

    const chunkBeforeTyping = await latestStreamingChunk(liveRow);
    await installInputLatencyProbe(page, "streaming-input");
    await composer.pressSequentially("steer-while-streaming-1234567890", { delay: 4 });
    await expect(composer).toContainText("steer-while-streaming-1234567890");
    await expect.poll(() => latestStreamingChunk(liveRow)).toBeGreaterThan(chunkBeforeTyping);
    const inputMetrics = await finishInputLatencyProbe(page, "streaming-input");

    await expect(page.locator("[data-timeline-key='fixture-live-assistant']"))
      .toContainText("流式片段 240。", { timeout: 10_000 });
    const metrics = await finishInteractionProbe(page, "streaming");

    expect(inputMetrics.samples).toBeGreaterThanOrEqual(20);
    expect(inputMetrics.p95Ms).toBeLessThanOrEqual(STREAMING_INPUT_P95_BUDGET_MS);
    expect(metrics.renderedRows).toBeLessThan(60);
    expect(metrics.longTasks).toEqual([]);
    expect(metrics.frameP95Ms).toBeLessThanOrEqual(FRAME_P95_BUDGET_MS);
  });

  test("opens 2,048 changed files and an 8,000-line authoritative Diff with bounded file DOM", async ({ page }) => {
    test.setTimeout(30_000);
    await page.goto("/?fixture=large-review");
    await page.getByRole("button", { name: "查看变更" }).click();
    const panel = page.locator("[data-review-surface]");
    await expect(panel).toBeVisible();
    await installInteractionProbe(page, "review");
    await markInteraction(page, "review");
    await panel.locator("[data-change-file-row]").first().click();

    const workspace = page.getByRole("region", { name: "变更审查" });
    await expect(workspace.locator("[data-change-file-list]")).toHaveAttribute("data-total-rows", "2048");
    await expect(workspace.locator("[data-column-number='4000']").last()).toBeVisible({
      timeout: REVIEW_READY_BUDGET_MS,
    });
    const metrics = await finishInteractionProbe(page, "review");

    expect(await workspace.locator("[data-change-file-row]").count()).toBeLessThan(60);
    expect(metrics.readyMs).toBeLessThanOrEqual(REVIEW_READY_BUDGET_MS);
    expect(metrics.maxLongTaskMs).toBeLessThanOrEqual(1_000);
  });

  test("pages a 32 MiB command Artifact without putting it in protocol or DOM state", async ({ page }) => {
    await page.goto("/?fixture=huge-output");
    await page.getByRole("button", { name: "查看变更" }).click();
    const review = page.locator("[data-review-surface]");
    await review.getByRole("tab", { name: "详情" }).click();
    await review.getByRole("tab", { name: "输出" }).click();
    const artifact = review.getByRole("button", { name: /标准输出/u });
    await expect(artifact).toContainText("33554432 字节");
    await installInteractionProbe(page, "artifact");
    await markInteraction(page, "artifact");
    await artifact.click();

    const viewer = review.getByRole("region", { name: "运行详情" });
    const content = viewer.locator("pre");
    await expect(content).toBeVisible();
    const metrics = await finishInteractionProbe(page, "artifact");
    expect(await content.evaluate((element) => element.textContent?.length ?? 0)).toBe(64 * 1_024);
    await expect(viewer.getByRole("button", { name: "下一页" })).toBeEnabled();
    expect(metrics.readyMs).toBeLessThanOrEqual(INTERACTION_READY_BUDGET_MS);
    expect(metrics.longTasks).toEqual([]);

    await viewer.getByRole("button", { name: "下一页" }).click();
    await expect(viewer.locator("pre")).toContainText("byte 65536");
    expect(await viewer.locator("pre").evaluate((element) => element.textContent?.length ?? 0)).toBe(64 * 1_024);
    expect(await viewer.locator("pre").evaluate((element) => element.textContent?.length ?? 0)).toBeLessThanOrEqual(64 * 1_024);
    await viewer.getByRole("button", { name: "上一页" }).click();
    await expect(content).toContainText("byte 0");
    await viewer.getByRole("button", { name: "下一页" }).click();
    await expect(content).toContainText("byte 65536");
    expect(await content.evaluate((element) => element.textContent?.length ?? 0)).toBe(64 * 1_024);
    // Traverse past the cache limit in both directions: bounded DOM alone
    // cannot detect indefinitely retained offscreen page payloads.
    for (let index = 2; index < 40; index++) {
      await viewer.getByRole("button", { name: "下一页" }).click();
      await expect(content).toContainText(`byte ${index * 64 * 1_024}`);
      expect(Number(await viewer.getAttribute("data-artifact-cached-pages"))).toBeLessThanOrEqual(16);
      expect(Number(await viewer.getAttribute("data-artifact-cached-text-bytes"))).toBeLessThanOrEqual(2 * 1_024 * 1_024);
    }
    for (let index = 38; index >= 0; index--) {
      await viewer.getByRole("button", { name: "上一页" }).click();
      await expect(content).toContainText(`byte ${index * 64 * 1_024}`);
      expect(Number(await viewer.getAttribute("data-artifact-cached-pages"))).toBeLessThanOrEqual(16);
      expect(Number(await viewer.getAttribute("data-artifact-cached-text-bytes"))).toBeLessThanOrEqual(2 * 1_024 * 1_024);
      expect(await content.evaluate((element) => element.textContent?.length ?? 0)).toBe(64 * 1_024);
    }
  });
});

interface InteractionMetrics {
  readonly readyMs: number;
  readonly frameP95Ms: number;
  readonly maxFrameMs: number;
  readonly longTasks: readonly number[];
  readonly maxLongTaskMs: number;
  readonly renderedRows: number;
}

interface InputLatencyMetrics {
  readonly samples: number;
  readonly p95Ms: number;
  readonly maxMs: number;
}

async function latestStreamingChunk(liveRow: ReturnType<Page["locator"]>): Promise<number> {
  return liveRow.evaluate((element) => {
    const matches = [...(element.textContent ?? "").matchAll(/流式片段\s+(\d+)。/gu)];
    return Number(matches.at(-1)?.[1] ?? 0);
  });
}

async function installInputLatencyProbe(page: Page, name: string): Promise<void> {
  await page.evaluate((probeName) => {
    const composer = document.querySelector<HTMLElement>("[data-composer-input='true']");
    if (composer === null) throw new Error("Composer input is unavailable");
    const samples: number[] = [];
    const pendingFrames = new Set<number>();
    const onInput = () => {
      const startedAt = performance.now();
      const handle = requestAnimationFrame(() => {
        pendingFrames.delete(handle);
        // A frame timestamp can precede an input that started during that frame.
        samples.push(performance.now() - startedAt);
      });
      pendingFrames.add(handle);
    };
    composer.addEventListener("input", onInput, true);
    Object.assign(window, {
      [`__longoInputProbe_${probeName}`]: {
        composer,
        onInput,
        pendingFrames,
        samples,
      },
    });
  }, name);
}

async function finishInputLatencyProbe(page: Page, name: string): Promise<InputLatencyMetrics> {
  await page.evaluate(() => new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
  }));
  return page.evaluate((probeName) => {
    const state = (window as unknown as Record<string, {
      composer: HTMLElement;
      onInput: EventListener;
      pendingFrames: Set<number>;
      samples: number[];
    }>)[`__longoInputProbe_${probeName}`];
    if (state === undefined) throw new Error(`Missing input latency probe ${probeName}`);
    state.composer.removeEventListener("input", state.onInput, true);
    for (const handle of state.pendingFrames) cancelAnimationFrame(handle);
    const sorted = [...state.samples].sort((left, right) => left - right);
    return {
      samples: sorted.length,
      p95Ms: sorted[Math.min(sorted.length - 1, Math.ceil(sorted.length * 0.95) - 1)] ?? 0,
      maxMs: Math.max(0, ...sorted),
    };
  }, name);
}

async function installInteractionProbe(page: Page, name: string): Promise<void> {
  await page.evaluate((probeName) => {
    const state = {
      startedAt: 0,
      frames: [] as number[],
      longTasks: [] as number[],
      running: true,
      previousFrame: performance.now(),
      observer: undefined as PerformanceObserver | undefined,
    };
    if (PerformanceObserver.supportedEntryTypes.includes("longtask")) {
      state.observer = new PerformanceObserver((entries) => {
        if (state.startedAt === 0) return;
        for (const entry of entries.getEntries()) {
          if (entry.startTime >= state.startedAt) state.longTasks.push(entry.duration);
        }
      });
      state.observer.observe({ type: "longtask", buffered: true });
    }
    const frame = (time: number) => {
      if (!state.running) return;
      if (state.startedAt > 0) state.frames.push(time - state.previousFrame);
      state.previousFrame = time;
      requestAnimationFrame(frame);
    };
    requestAnimationFrame(frame);
    Object.assign(window, { [`__longoProbe_${probeName}`]: state });
  }, name);
}

async function markInteraction(page: Page, name: string): Promise<void> {
  await page.evaluate((probeName) => {
    const state = (window as unknown as Record<string, {
      startedAt: number;
      previousFrame: number;
    }>)[`__longoProbe_${probeName}`];
    if (state === undefined) throw new Error(`Missing performance probe ${probeName}`);
    state.startedAt = performance.now();
    state.previousFrame = state.startedAt;
  }, name);
}

async function finishInteractionProbe(page: Page, name: string): Promise<InteractionMetrics> {
  await page.evaluate(() => new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
  }));
  return page.evaluate((probeName) => {
    const state = (window as unknown as Record<string, {
      startedAt: number;
      frames: number[];
      longTasks: number[];
      running: boolean;
      observer?: PerformanceObserver;
    }>)[`__longoProbe_${probeName}`];
    if (state === undefined || state.startedAt === 0) throw new Error(`Unstarted performance probe ${probeName}`);
    state.running = false;
    state.observer?.takeRecords().forEach((entry) => {
      if (entry.startTime >= state.startedAt) state.longTasks.push(entry.duration);
    });
    state.observer?.disconnect();
    const sortedFrames = [...state.frames].sort((left, right) => left - right);
    return {
      readyMs: performance.now() - state.startedAt,
      frameP95Ms: sortedFrames[Math.min(sortedFrames.length - 1, Math.floor(sortedFrames.length * 0.95))] ?? 0,
      maxFrameMs: Math.max(0, ...state.frames),
      longTasks: state.longTasks,
      maxLongTaskMs: Math.max(0, ...state.longTasks),
      renderedRows: document.querySelectorAll("[data-timeline-key]").length,
    };
  }, name);
}
