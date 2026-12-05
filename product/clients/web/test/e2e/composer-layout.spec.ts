import { expect, test, type Locator } from "@playwright/test";
import AxeBuilder from "@axe-core/playwright";

async function expectContainedControls(surface: Locator) {
  const clipped = await surface.evaluate((root) => {
    const bounds = root.getBoundingClientRect();
    return [...root.querySelectorAll<HTMLElement>("button,[role=combobox]")].flatMap((control) => {
      const rect = control.getBoundingClientRect();
      if (!rect.width || !rect.height) return [];
      const name = control.getAttribute("aria-label") ?? control.textContent;
      if (rect.left < bounds.left - 1 || rect.right > bounds.right + 1 || rect.top < bounds.top - 1
        || rect.bottom > bounds.bottom + 1 || rect.right > window.innerWidth || rect.left < 0) return [name];
      if (control.matches(":disabled,[aria-disabled=true]")) return [];
      const hit = document.elementFromPoint(rect.left + rect.width / 2, rect.top + rect.height / 2);
      return hit !== null && control.contains(hit) ? [] : [name];
    });
  });
  expect(clipped).toEqual([]);
}

for (const fixture of ["empty", "running", "file-links"] as const) {
  for (const locale of ["zh", "en"] as const) {
    test(`${fixture} keeps controls usable across container widths in ${locale}`, async ({ page }) => {
      await page.setViewportSize({ width: 1536, height: 960 });
      await page.goto(`/?fixture=${fixture}`);
      if (locale === "en") {
        await page.getByRole("button", { name: "设置", exact: true }).click();
        const dialog = page.getByRole("dialog");
        await dialog.getByRole("button", { name: "外观" }).click();
        await dialog.getByRole("radio", { name: "English" }).click();
        await dialog.getByRole("button", { name: "Close dialog" }).click();
      }
      const composer = page.locator("[data-composer-surface]");
      await composer.getByRole("textbox").fill("Review the retry behavior");
      if (fixture === "file-links") await page.locator('[data-markdown-link="workspace"]').click();
      for (const width of [1536, 1100, 768, 390, 320]) {
        await page.setViewportSize({ width, height: 960 });
        await expect(composer).toBeVisible();
        await expect(async () => expectContainedControls(composer)).toPass();
        const title = page.locator("[data-completion-title]");
        if (await title.count()) {
          expect(await title.evaluate((element) => element.scrollWidth <= element.clientWidth
            && element.scrollHeight <= element.clientHeight)).toBe(true);
        }
        const model = composer.locator("[data-composer-model]");
        await model.click();
        await expect(page.getByRole("menu").first()).toBeVisible();
        await page.keyboard.press("Escape");
        await expect(page.getByRole("menu")).toHaveCount(0);
        await expectContainedControls(composer);
        if (width === 390) await page.screenshot({ path: `/tmp/compileflow-composer-${fixture}-${locale}.png`, fullPage: true });
      }
      const accessibility = await new AxeBuilder({ page }).include("[data-composer-surface]").analyze();
      expect(accessibility.violations).toEqual([]);
    });
  }
}

test("long attachment names leave preview and removal reachable", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 960 });
  await page.goto("/?fixture=empty");
  const composer = page.locator("[data-composer-surface]");
  await composer.locator("[data-attachment-input]").setInputFiles({
    name: `${"long-workspace-filename-".repeat(8)}.txt`, mimeType: "text/plain", buffer: Buffer.from("Evidence to review"),
  });
  const attachment = composer.locator("[data-composer-attachment]");
  await expect(attachment).toBeVisible();
  await expectContainedControls(composer);
  await attachment.getByRole("button", { name: "查看", exact: true }).click();
  await expect(composer).toContainText("Evidence to review");
  await attachment.getByRole("button", { name: /移除/ }).click();
  await expect(attachment).toHaveCount(0);
});
