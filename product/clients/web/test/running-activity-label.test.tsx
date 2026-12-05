import { act, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, test, vi } from "vitest";
import { createProductI18n, ProductI18nProvider } from "@/product/i18n/product-i18n";
import { formatDurationMillis, RunningActivityLabel } from "@/product/task/running-activity-label";

describe("Provider-owned retry waiting", () => {
  afterEach(() => vi.useRealTimers());

  test.each(["zh-CN", "en-US"] as const)("shows a bounded wait without pretending to dispatch (%s)", (locale) => {
    vi.useFakeTimers();
    const now = new Date("2026-09-10T10:00:00Z");
    vi.setSystemTime(now);
    const label = (waiting: boolean) => <ProductI18nProvider locale={locale}>
      <RunningActivityLabel label={waiting ? "backoff" : "attempt"} startedAt={now.toISOString()}
        lastProgressAt={now.toISOString()} slowLabel="slow"
        {...(waiting ? { retryDelayMillis: 120_000 } : {})} />
    </ProductI18nProvider>;
    const view = render(label(true));
    const countdown = view.container.querySelector("[data-retry-countdown]");
    expect(countdown?.textContent).toContain("120");
    expect(countdown?.getAttribute("aria-hidden")).toBe("true");
    expect(view.container.textContent).not.toContain(" · 0s");
    act(() => vi.advanceTimersByTime(61_000));
    expect(countdown?.textContent).toContain("59");
    expect(view.container.textContent).not.toContain("slow");
    expect(view.container.textContent).not.toContain("1m 1s");
    act(() => vi.advanceTimersByTime(60_000));
    expect(countdown?.textContent).toContain(locale === "zh-CN" ? "等待重试开始" : "Waiting for retry to start");
    expect(view.container.textContent).not.toContain("attempt");
    view.rerender(label(false));
    expect(view.container.querySelector("[data-retry-countdown]")).toBeNull();
    view.unmount();
    expect(vi.getTimerCount()).toBe(0);
  });

  test("still reports an overdue retry instead of counting below zero", () => {
    vi.useFakeTimers();
    const now = new Date("2026-09-10T10:00:00Z");
    vi.setSystemTime(now);
    render(<ProductI18nProvider locale="zh-CN">
      <RunningActivityLabel label="waiting" startedAt={now.toISOString()} lastProgressAt={now.toISOString()}
        slowLabel="slow" retryDelayMillis={30_000} />
    </ProductI18nProvider>);
    act(() => vi.advanceTimersByTime(90_000));
    expect(screen.getByText("slow")).toBeDefined();
    expect(screen.getByText(/1 分钟 30 秒/u)).toBeDefined();
  });

  test("keeps the clock alive when a new model turn starts between timer ticks", () => {
    vi.useFakeTimers();
    const initial = Date.parse("2026-09-10T10:00:00Z");
    vi.setSystemTime(initial);
    const label = (startedAt: string) => <ProductI18nProvider locale="en-US">
      <RunningActivityLabel label="waiting" startedAt={startedAt} lastProgressAt={startedAt}
        slowLabel="slow" retryDelayMillis={120_000} />
    </ProductI18nProvider>;
    const view = render(label(new Date(initial).toISOString()));
    act(() => vi.advanceTimersByTime(500));
    view.rerender(label(new Date(initial + 500).toISOString()));
    expect(vi.getTimerCount()).toBe(1);
    act(() => vi.advanceTimersByTime(61_000));
    expect(view.container.querySelector("[data-retry-countdown]")?.textContent).toContain("59");
    expect(view.container.textContent).not.toContain("1m 1s");
    view.unmount();
    expect(vi.getTimerCount()).toBe(0);
  });

  test("starts ticking after hydration and survives a Host timestamp ahead of the browser clock", () => {
    vi.useFakeTimers();
    const initial = Date.parse("2026-09-10T10:00:00Z");
    vi.setSystemTime(initial);
    const label = (startedAt: string) => <ProductI18nProvider locale="en-US">
      <RunningActivityLabel label="waiting" startedAt={startedAt} lastProgressAt={startedAt} slowLabel="slow" />
    </ProductI18nProvider>;
    const view = render(label(""));
    expect(vi.getTimerCount()).toBe(0);
    view.rerender(label(new Date(initial + 2_000).toISOString()));
    expect(vi.getTimerCount()).toBe(1);
    act(() => vi.advanceTimersByTime(5_000));
    expect(view.container.textContent).toContain("3s");
    view.rerender(label(""));
    expect(vi.getTimerCount()).toBe(0);
    view.unmount();
  });

  test("localizes command durations instead of leaking English units into Chinese", () => {
    vi.useFakeTimers();
    const now = new Date("2026-09-10T10:00:04.800Z");
    vi.setSystemTime(now);
    render(<ProductI18nProvider locale="zh-CN">
      <RunningActivityLabel label="正在运行" startedAt="2026-09-10T10:00:00.000Z" slowLabel="运行较慢" />
    </ProductI18nProvider>);
    expect(screen.getByText(/4 秒/u)).toBeDefined();
    expect(formatDurationMillis(createProductI18n("zh-CN"), 4_800)).toBe("4.8 秒");
  });
});
