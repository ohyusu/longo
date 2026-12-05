import { expect, test } from "@playwright/test";

test("keeps an artifact preview keyboard boundary local to Review", async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1600, height: 1000 });
  await page.goto("/?fixture=changes-ready");
  await page.getByRole("button", { name: "查看完整输出", exact: true }).click();
  const review = page.locator("[data-review-surface]");
  await expect(review).toBeVisible();
  const trigger = review.getByRole("button", { name: /完整命令输出/u });
  await trigger.focus();
  await page.keyboard.press("Enter");

  const viewer = review.getByRole("region", { name: "运行详情" });
  const close = viewer.getByRole("button", { name: "关闭详情" });
  await expect(viewer).toBeVisible();
  await expect(close).toBeFocused();

  const observations: unknown[] = [];
  const record = async (step: string) => observations.push(await page.evaluate((stepName) => {
    const active = document.activeElement;
    return {
      step: stepName,
      tag: active?.tagName,
      label: active?.getAttribute("aria-label") ?? active?.textContent?.trim().slice(0, 80),
      inReview: Boolean(active?.closest("[data-review-surface]")),
      inViewer: Boolean(active?.closest("[data-artifact-cached-pages]")),
      inInertSubtree: Boolean(active?.closest("[inert]")),
    };
  }, step));

  await record("keyboard-open");
  expect(await trigger.evaluate((element) => element.closest("[inert]") !== null)).toBe(true);
  // This is an actual browser focus attempt against a covered button. jsdom
  // cannot establish the native inert behavior exercised here.
  await trigger.evaluate((element) => (element as HTMLElement).focus());
  await expect(close).toBeFocused();
  await page.keyboard.press("Shift+Tab");
  await record("shift-tab-before-viewer");
  expect(await page.evaluate(() => document.activeElement?.closest("[data-review-surface]") === null)).toBe(true);
  await page.keyboard.press("Tab");
  await expect(close).toBeFocused();

  // Browsers may include an overflowing pre in their native tab sequence.
  // Bound the traversal and require that it can leave this nonmodal region.
  for (let step = 0; step < 4; step++) {
    await page.keyboard.press("Tab");
    await record(`tab-after-viewer-${step}`);
    const remainsInViewer = await viewer.evaluate((element) => element.contains(document.activeElement));
    if (!remainsInViewer) break;
  }
  expect(await page.evaluate(() => document.activeElement?.closest("[data-review-surface]") === null)).toBe(true);

  await close.focus();
  await page.keyboard.press("Escape");
  await expect(viewer).toHaveCount(0);
  await expect(trigger).toBeFocused();
  expect(await trigger.evaluate((element) => element.closest("[inert]") === null)).toBe(true);
  await record("escape-restored-trigger");

  await trigger.click();
  await expect(close).toBeFocused();
  const composer = page.getByRole("textbox", { name: "任务输入", exact: true });
  await composer.click();
  await expect(composer).toBeFocused();
  await record("uncovered-composer-remains-interactive");
  await close.click();
  await expect(viewer).toHaveCount(0);
  await expect(trigger).toBeFocused();
  await record("pointer-close-restored-trigger");

  await testInfo.attach("native-focus-observations", {
    body: JSON.stringify(observations, null, 2),
    contentType: "application/json",
  });
});
