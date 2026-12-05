import { expect, test } from "@playwright/test";
import AxeBuilder from "@axe-core/playwright";

for (const width of [1536, 1100, 390]) {
  test(`file citation opens bounded task preview at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const errors: string[] = [];
    page.on("pageerror", (error) => errors.push(error.message));
    await page.goto("/?fixture=file-links");
    const link = page.locator('[data-markdown-link="workspace"]');
    await expect(link).toHaveText("OrderService.java");
    await link.click();
    const files = page.locator("[data-workspace-files-view]");
    await expect(files).toBeVisible();
    await expect(files.locator("pre")).toHaveText("  void submit() {}\n}");
    await expect(files).toContainText("2");
    await expect(files.getByRole("button", { name: "加入上下文" })).toBeVisible();
    await page.screenshot({ path: `/tmp/compileflow-file-link-${width}.png`, fullPage: true });
    const a11y = await new AxeBuilder({ page }).include("[data-workspace-files-view]").analyze();
    expect(a11y.violations).toEqual([]);
    await files.getByRole("button", { name: "加入上下文" }).click();
    if (width < 1400) {
      const back = page.getByRole("button", { name: /返回任务|回到任务|返回对话/ });
      if (await back.count()) await back.first().click();
    }
    await expect(page.getByRole("textbox", { name: "任务输入" })).toBeVisible();
    await expect(page.getByRole("textbox", { name: "任务输入" })).toContainText("OrderService.java");
    expect(errors).toEqual([]);
  });
}
