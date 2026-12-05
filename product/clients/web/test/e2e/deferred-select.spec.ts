import AxeBuilder from "@axe-core/playwright";
import { expect, test } from "@playwright/test";

for (const activation of ["click", "Enter", " ", "ArrowDown", "ArrowUp"] as const) {
  test(`loads a Composer selector only on intent and preserves ${JSON.stringify(activation)} activation`, async ({ page }) => {
    let menuRequests = 0;
    page.on("request", (request) => {
      if (new URL(request.url()).pathname.endsWith("/foundation/ui/select-menu.tsx")) menuRequests++;
    });
    await page.goto("/?fixture=empty");
    await expect(page.getByRole("textbox", { name: "任务输入" })).toBeVisible();
    const trigger = page.getByRole("combobox", { name: "选择任务权限" });
    await expect(trigger).toContainText("请求批准");
    expect(menuRequests).toBe(0);
    if (activation === "click") await trigger.click();
    else await trigger.press(activation);
    await expect(page.getByRole("listbox")).toBeVisible();
    expect(menuRequests).toBe(1);
    const accessibility = await new AxeBuilder({ page }).include('[role="listbox"]').analyze();
    expect(accessibility.violations.filter((issue) => ["serious", "critical"].includes(issue.impact ?? ""))).toEqual([]);
    await page.keyboard.press("Escape");
    await expect(page.getByRole("listbox")).toHaveCount(0);
    await expect(trigger).toBeFocused();
    await trigger.press("Enter");
    await page.getByRole("option", { name: /帮我批准/u }).click();
    await expect(trigger).toContainText("帮我批准");
    await expect(trigger).toBeFocused();
    expect(menuRequests).toBe(1);
  });
}

test("Escape during a cold selector load does not open a stale popup later", async ({ page }) => {
  let release!: () => void;
  const loading = new Promise<void>((resolve) => { release = resolve; });
  await page.route("**/src/foundation/ui/select-menu.tsx*", async (route) => {
    await loading;
    await route.continue();
  });
  try {
    await page.goto("/?fixture=empty");
    const trigger = page.getByRole("combobox", { name: "选择任务权限" });
    await trigger.click();
    await expect(trigger).toHaveAttribute("aria-busy", "true");
    await trigger.press("Escape");
    release();
    await expect(trigger).not.toHaveAttribute("aria-busy", "true");
    await expect(page.getByRole("listbox")).toHaveCount(0);
    await expect(trigger).toBeFocused();
    await trigger.click();
    await expect(page.getByRole("listbox")).toBeVisible();
  } finally {
    release();
  }
});

test("a selector chunk failure leaves the task and Composer usable", async ({ page }) => {
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await page.route("**/src/foundation/ui/select-menu.tsx*", (route) => route.abort());
  await page.goto("/?fixture=empty");
  const trigger = page.getByRole("combobox", { name: "选择任务权限" });
  await trigger.click();
  await expect(trigger.getByRole("alert")).toHaveText("菜单加载失败，请刷新后重试");
  await expect(trigger).toContainText("请求批准");
  const composer = page.getByRole("textbox", { name: "任务输入" });
  await composer.fill("keep my unsent work");
  await expect(composer).toContainText("keep my unsent work");
  expect(errors).toEqual([]);
});

test("leaving a cold selector to type does not steal focus when its module arrives", async ({ page }) => {
  let release!: () => void;
  const loading = new Promise<void>((resolve) => { release = resolve; });
  await page.route("**/src/foundation/ui/select-menu.tsx*", async (route) => {
    await loading;
    await route.continue();
  });
  try {
    await page.goto("/?fixture=empty");
    const trigger = page.getByRole("combobox", { name: "选择任务权限" });
    await trigger.click();
    await expect(trigger).toHaveAttribute("aria-busy", "true");
    const composer = page.getByRole("textbox", { name: "任务输入" });
    await composer.fill("do not steal my focus");
    const response = page.waitForResponse("**/src/foundation/ui/select-menu.tsx*");
    release();
    await response;
    // Synchronize with paint after the module response, not an arbitrary sleep.
    await page.evaluate(() => new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
    await expect(page.getByRole("listbox")).toHaveCount(0);
    await expect(composer).toBeFocused();
    await expect(composer).toContainText("do not steal my focus");
  } finally {
    release();
  }
});
