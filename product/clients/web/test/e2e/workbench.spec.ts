import AxeBuilder from "@axe-core/playwright";
import { expect, test } from "@playwright/test";
import type { Page } from "@playwright/test";

const verificationFollowUp = "项目状态与上次交付点一致时，直接运行最匹配的现有检查，不要重复浏览或改写。只有检查失败或范围不足时再定位、修复并重跑一次。";

async function openReviewPanel(page: Page, locale: "zh" | "en" = "zh") {
  const changes = page.getByRole("button", {
    name: locale === "zh" ? "查看变更" : "View changes",
    exact: true,
  });
  const taskResult = page.getByRole("button", {
    name: locale === "zh" ? "查看任务结果" : "Review task result",
    exact: true,
  });
  await expect(changes.or(taskResult).first()).toBeVisible();
  const entry = await changes.isVisible() ? changes : taskResult;
  await entry.click();
  const review = page.locator("[data-review-surface]");
  await expect(review).toBeVisible();
  return review;
}

async function openFocusedReview(page: Page, locale: "zh" | "en" = "zh") {
  const overview = await openReviewPanel(page, locale);
  await overview.getByRole("button", {
    name: "src/main/java/OrderService.java",
  }).click();
  const review = page.getByRole("region", {
    name: locale === "zh" ? "变更审查" : "Changes review",
  });
  await expect(review).toBeVisible();
  return review;
}

test("paints a stable Product-owned startup surface before React and Java projection are ready", async ({ page }) => {
  let releaseModule!: () => void;
  const moduleAdmission = new Promise<void>((resolve) => {
    releaseModule = resolve;
  });
  await page.route("**/src/main.tsx*", async (route) => {
    await moduleAdmission;
    await route.continue();
  });

  const navigation = page.goto("/?fixture=empty");
  const startup = page.locator(".startup-shell");
  try {
    await expect(startup).toBeVisible();
    await expect(startup).toHaveAttribute("aria-busy", "true");
    await expect(startup).toHaveAccessibleName("Longo Code");
    await expect(page.locator(".startup-brand")).toHaveText("L");
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor))
      .toBe("rgb(241, 241, 239)");
  } finally {
    releaseModule();
  }
  await navigation;
  await expect(startup).toHaveCount(0);
  await expect(page.getByRole("heading", { name: "新任务" })).toBeVisible();
});

test("keeps the lazy task rail fallback accessible throughout its pulse animation", async ({ page }) => {
  let releaseTaskRail!: () => void;
  const taskRailAdmission = new Promise<void>((resolve) => {
    releaseTaskRail = resolve;
  });
  await page.route("**/src/product/session/session-rail.tsx*", async (route) => {
    await taskRailAdmission;
    await route.continue();
  });

  const navigation = page.goto("/?fixture=empty");
  const fallback = page.locator("[data-task-rail-fallback]");
  try {
    await expect(fallback).toBeVisible();
    await page.waitForTimeout(750);
    const results = await new AxeBuilder({ page }).include("[data-task-rail-fallback]").analyze();
    expect(results.violations.filter((violation) => violation.impact === "critical"
      || violation.impact === "serious")).toEqual([]);
  } finally {
    releaseTaskRail();
  }
  await navigation;
  await expect(fallback).toHaveCount(0);
});

test("includes the blocking interaction in the first ready product frame", async ({ page }) => {
  await page.addInitScript(() => {
    const recordFirstReadyFrame = () => {
      const main = document.querySelector('main[data-product-state-ready="true"]');
      if (main === null || Reflect.has(globalThis, "__longoFirstReadyFrame")) return;
      Reflect.set(globalThis, "__longoFirstReadyFrame", {
        approval: main.querySelector("[data-approval-dock]") !== null,
        composer: main.querySelector('[aria-label="任务输入"]') !== null,
      });
    };
    new MutationObserver(recordFirstReadyFrame).observe(document, {
      attributes: true,
      childList: true,
      subtree: true,
    });
    recordFirstReadyFrame();
  });

  await page.goto("/?fixture=approval");
  await expect.poll(() => page.evaluate(() => Reflect.get(globalThis, "__longoFirstReadyFrame")))
    .toEqual({ approval: true, composer: true });
});

test("copies immutable prompts, replies and commands as exact plain text", async ({ page, context }) => {
  await context.grantPermissions(["clipboard-read", "clipboard-write"]);
  await page.goto("/?fixture=changes-ready");

  const failedProgress = page.locator("[data-run-progress]").filter({ hasText: "包含失败步骤" });
  await expect(failedProgress).toContainText("有步骤未完成");
  await expect(failedProgress).not.toContainText("已完成工作");

  await page.getByRole("button", { name: "复制回复" }).click();
  await expect(page.getByRole("button", { name: "已复制" })).toBeVisible();
  expect(await page.evaluate(() => navigator.clipboard.readText()))
    .toBe("改动已完成，但有 1 项定向测试未通过。可以继续处理这个失败项。");

  await page.getByRole("button", { name: "复制命令" }).click();
  expect(await page.evaluate(() => navigator.clipboard.readText()))
    .toBe("./mvnw -Dtest=OrderServiceTest test");

  await page.getByRole("button", { name: "复制请求" }).click();
  expect(await page.evaluate(() => navigator.clipboard.readText()))
    .toBe("修复 OrderService 的重试语义，并运行有针对性的验证。");
});

test("opens only the exact historical command output selected from Timeline", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await page.getByRole("button", { name: "查看完整输出", exact: true }).click();

  const review = page.getByRole("region", { name: "审查与交付" });
  await expect(review).toBeVisible();
  await expect(review.getByRole("tab", { name: /输出/u })).toHaveAttribute("aria-selected", "true");
  await expect(review.locator("[data-output-command]")).toHaveText("./mvnw -Dtest=OrderServiceTest test");
  await expect(review.getByRole("button", { name: /完整命令输出/u })).toHaveCount(1);
});

test("undoes only the reviewed task changes through an explicit safety boundary", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const review = await openReviewPanel(page);
  await review.getByRole("button", { name: "撤销任务改动" }).click();

  const dialog = page.getByRole("dialog", { name: "撤销本任务的改动" });
  await expect(dialog).toBeVisible();
  await expect(dialog).toContainText("如果文件后来被修改，将拒绝覆盖");
  await expect(dialog.getByText("src/main/java/OrderService.java", { exact: true })).toBeVisible();
  await expect(dialog.getByRole("button", { name: "确认撤销" })).toBeVisible();
  const accessibility = await new AxeBuilder({ page }).include("[role=dialog]").analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);

  await dialog.getByRole("button", { name: "确认撤销" }).click();
  await expect(dialog.getByText("任务改动已撤销", { exact: true })).toBeVisible();
  await dialog.getByRole("button", { name: "返回任务" }).click();

  await expect(dialog).toBeHidden();
  await expect(page.getByText("任务改动已撤销", { exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "撤销任务改动" })).toHaveCount(0);
});

test("moves deep change review into a dedicated full-width workspace", async ({ page }) => {
  let releaseDiff!: () => void;
  const allowDiff = new Promise<void>((resolve) => { releaseDiff = resolve; });
  await page.route("**/src/foundation/diff/pierre-diff-renderer.tsx*", async (route) => {
    await allowDiff;
    await route.continue();
  });

  await page.goto("/?fixture=changes-ready");

  const panel = await openReviewPanel(page);
  await expect(panel.getByRole("button", { name: "审查变更" })).toHaveCount(0);
  await panel.getByRole("button", { name: "src/main/java/OrderService.java" }).click();
  const review = page.getByRole("region", { name: "变更审查" });
  await expect(review).toBeVisible();
  await expect(page.getByRole("button", { name: /返回任务|返回审查/u })).toBeVisible();
  await expect(page.getByRole("heading", { name: "修复订单重试语义", exact: true }))
    .toHaveAttribute("title", "修复订单重试语义");
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  const files = review.getByRole("complementary", { name: "变更文件" });
  await expect(files).toBeVisible();
  await expect(files.getByRole("button", { name: /OrderService\.java/u })).toHaveAttribute("aria-current", "true");
  await expect(review.getByText("OrderService.java", { exact: true }).first()).toBeVisible();
  await expect(page.locator('[role="listbox"][aria-label="Typeahead menu"]')).toHaveCount(0);
  const bounds = await review.boundingBox();
  expect(bounds?.width).toBeGreaterThan(900);

  try {
    await expect(review.getByText("正在载入差异视图…", { exact: true })).toBeVisible();
  } finally {
    releaseDiff();
  }
  await review.locator("[data-column-number='129']").click();
  const comment = review.getByRole("textbox", {
    name: "对新文件第 129 行的审查意见",
  });
  await comment.fill("保留同一条结算路径，避免重复重试。");
  await comment.press("Meta+Enter");
  await expect(page.getByRole("button", { name: "编辑反馈（1）" })).toBeVisible();
  await expect(files.getByLabel("1 条待发送意见")).toBeVisible();

  const accessibility = await new AxeBuilder({ page }).include('[aria-label="变更审查"]').analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);

  await page.getByRole("button", { name: "编辑反馈（1）" }).click();
  await expect(page.getByRole("dialog", { name: "审查与交付" })).toHaveCount(0);
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  const composer = page.getByRole("textbox", { name: "任务输入" });
  await expect(composer).toContainText("请按以下审查意见修改：");
  await expect(composer.locator("[data-reference-type='review-comment']")).toHaveAttribute(
    "aria-label",
    "src/main/java/OrderService.java:新文件第 129 行: 保留同一条结算路径，避免重复重试。",
  );
});

test("returns from a task action Diff to the complete Review workflow", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await page.getByRole("button", { name: "审查变更" }).click();
  const review = page.getByRole("region", { name: "变更审查" });
  await expect(review.getByRole("complementary", { name: "变更文件" })).toBeVisible();
  await review.getByRole("button", { name: "返回审查总览" }).click();

  const result = page.getByRole("region", { name: "任务结果" });
  await expect(result).toBeVisible();
  await expect(page.getByRole("tab", { name: /变更/u })).toBeVisible();
  await expect(page.getByRole("tab", { name: /检查/u })).toBeVisible();
  await expect(page.getByRole("tab", { name: /详情/u })).toBeVisible();
  await expect(page.getByRole("heading", { name: "项目变更" })).toBeVisible();
  await expect(page.getByRole("button", { name: "返回变更列表" })).toHaveCount(0);
  await expect(page.locator("[data-review-task-goal]"))
    .toContainText("修复订单重试时丢失业务上下文的问题");
});

test("blocks delivery while an exact review comment is still unsent", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");

  const panel = await openReviewPanel(page);
  await expect(panel.getByRole("button", { name: "提交变更" })).toBeVisible();
  await expect(panel.getByRole("button", { name: "审查变更" })).toHaveCount(0);
  await panel.getByRole("button", { name: "src/main/java/OrderService.java" }).click();

  const review = page.getByRole("region", { name: "变更审查" });
  await review.locator("[data-column-number='129']").click();
  const comment = review.getByRole("textbox", {
    name: "对新文件第 129 行的审查意见",
  });
  await comment.fill("先补充边界测试，再交付这次变更。");
  await comment.press("Meta+Enter");
  await page.getByRole("button", { name: "编辑反馈（1）" }).click();

  const composer = page.getByRole("textbox", { name: "任务输入" });
  await expect(composer.locator("[data-reference-type='review-comment']")).toBeVisible();
  const composerAccessibility = await new AxeBuilder({ page }).include("[data-composer-surface]").analyze();
  expect(composerAccessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);

  const reopened = await openReviewPanel(page);
  const result = reopened.getByRole("region", { name: "任务结果" });
  await expect(result).toHaveAttribute("data-pending-review-feedback", "1");
  await expect(result.getByText("1 条审阅意见待发送", { exact: true })).toBeVisible();
  await expect(result.getByText("先发送或移除这些意见，再提交当前变更。", { exact: true })).toBeVisible();
  await expect(reopened.getByRole("button", { name: "提交变更" })).toHaveCount(0);
  await result.getByRole("button", { name: "返回反馈" }).click();
  await expect(reopened).toHaveCount(0);
  await expect(composer).toBeFocused();

  await page.getByRole("button", {
    name: "移除 src/main/java/OrderService.java:新文件第 129 行",
    exact: true,
  }).click();
  await expect(composer.locator("[data-reference-type='review-comment']")).toHaveCount(0);
  await expect(composer).not.toContainText("请按以下审查意见修改：");

  const deliveryAfterRemoval = await openReviewPanel(page);
  await expect(deliveryAfterRemoval.getByRole("region", { name: "任务结果" }))
    .toHaveAttribute("data-pending-review-feedback", "0");
  await expect(deliveryAfterRemoval.getByRole("button", { name: "提交变更" })).toBeVisible();
});

test("runs an isolated task beside background work without blocking review", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] worktree:create:")
      || message.text() === "[fixture] composer:send") intents.push(message.text());
  });
  await page.goto("/?fixture=parallel-tasks");

  const background = page.locator("[data-session-id='session-parallel-background']");
  await expect(background).toHaveAttribute("data-session-phase", "running");
  await expect(background).toContainText("隔离工作区");
  await expect(background).not.toContainText("Worktree");
  await expect(page.locator("[data-background-task-boundary]"))
    .toContainText("当前任务可并行处理");
  await expect(page.locator("[data-composer-action='send']")).toBeVisible();

  await page.getByRole("button", { name: "审查变更", exact: true }).click();
  await expect(page.getByRole("button", { name: "提交变更", exact: true })).toBeVisible();

  await page.getByRole("button", { name: "新建任务", exact: true }).click();
  const landing = page.getByRole("region", { name: "新任务" });
  const environment = landing.getByRole("combobox", { name: "选择任务执行环境" });
  await environment.click();
  await page.getByRole("option", { name: /隔离工作区/u }).click();
  await landing.getByRole("textbox", { name: "任务输入" }).fill("并行检查缓存失效并运行定向测试");
  await landing.locator("[data-composer-action='send']").click();

  await expect.poll(() => intents.some((intent) => intent.startsWith("[fixture] worktree:create:")))
    .toBe(true);
  await expect.poll(() => intents).toContain("[fixture] composer:send");
});

test("restores unsent Review feedback after switching away from the task", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const review = await openFocusedReview(page);
  await review.locator("[data-column-number='129']").click();
  const comment = review.getByRole("textbox", {
    name: "对新文件第 129 行的审查意见",
  });
  await comment.fill("保留这条审查意见，切换任务后继续处理。");
  await comment.press("Meta+Enter");

  await page.getByRole("button", {
    name: "审查 Artifact 分页边界 · 可审阅 · 8月15日",
    exact: true,
  }).click();
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await page.getByRole("button", {
    name: "修复订单重试语义 · 检查未通过 · 8月15日",
    exact: true,
  }).click();
  await expect(page.locator("h1")).toHaveText("修复订单重试语义");

  const composer = page.getByRole("textbox", { name: "任务输入" });
  await expect(composer).toContainText("请按以下审查意见修改：");
  await expect(composer.locator("[data-reference-type='review-comment']")).toHaveAttribute(
    "aria-label",
    "src/main/java/OrderService.java:新文件第 129 行: 保留这条审查意见，切换任务后继续处理。",
  );
  const reopened = await openReviewPanel(page);
  await expect(reopened.getByRole("region", { name: "任务结果" }))
    .toHaveAttribute("data-pending-review-feedback", "1");
});

test("does not carry task-scoped Review state into a new task", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const completedTask = page.locator('[data-session-id="session-current"]');
  await expect(completedTask).toContainText("检查未通过");
  await openReviewPanel(page);
  await page.getByRole("button", { name: "新建任务", exact: true }).click();

  await expect(page.getByRole("region", { name: "新任务" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  await expect(completedTask).toContainText("检查未通过");
  await expect(completedTask).not.toContainText("可审阅");
});

test("keeps Project as the navigation axis and task status as an inline fact", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const navigation = page.getByRole("complementary", { name: "工作与项目" });
  await expect(navigation.getByRole("heading", { name: "任务 · 3" })).toBeVisible();
  await expect(navigation.getByRole("heading", { name: /需要你处理|等待审查|进行中/u })).toHaveCount(0);
  await expect(navigation.locator('[data-session-attention="checks-failed"]')).toHaveCount(1);
  await expect(navigation.locator('[data-session-phase="completed"][data-session-attention="review"]')).toHaveCount(1);
  await expect(navigation.locator('[data-session-id="session-current"]')).toContainText("检查未通过");

  const taskTitles = await navigation.locator("[data-session-selected]").evaluateAll((rows) =>
    rows.map((row) => row.querySelector("button")?.textContent ?? ""),
  );
  expect(taskTitles[0]).toContain("修复订单重试语义");
  expect(taskTitles[1]).toContain("审查 Artifact 分页边界");
  expect(taskTitles[2]).toContain("核对远端发布结果");
});

test("switches transcript density without changing authoritative task state", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await expect(page.locator("[data-work-group]")).toHaveCount(1);
  await expect(page.getByRole("button", { name: "记录视图" })).toHaveCount(0);
  await page.getByRole("button", { name: "设置", exact: true }).click();
  const settings = page.getByRole("dialog", { name: "Longo Code 设置" });
  await settings.getByRole("button", { name: "外观" }).click();
  const transcript = settings.getByRole("group", { name: "对话显示" });
  await transcript.getByRole("radio", { name: /摘要/u }).click();
  await settings.getByRole("button", { name: "关闭对话框" }).click();

  await expect(page.locator("[data-work-group]")).toHaveCount(0);
  await expect(page.getByText("./mvnw -Dtest=OrderServiceTest test", { exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "查看变更" })).toBeVisible();

  await page.getByRole("button", { name: "设置", exact: true }).click();
  await settings.getByRole("button", { name: "外观" }).click();
  await settings.getByRole("group", { name: "对话显示" })
    .getByRole("radio", { name: /诊断/u }).click();
  await settings.getByRole("button", { name: "关闭对话框" }).click();

  const workGroup = page.locator("[data-work-group]");
  await expect(workGroup).toHaveCount(1);
  await expect(workGroup).toHaveAttribute("data-expanded", "true");
});

test("shows immediate feedback while the Settings surface is loading", async ({ page }) => {
  let releaseSettings: (() => void) | undefined;
  const settingsRequested = new Promise<void>((resolve) => {
    releaseSettings = resolve;
  });
  await page.route("**/src/product/settings/settings-dialog.tsx*", async (route) => {
    await settingsRequested;
    await route.continue();
  });
  await page.goto("/?fixture=changes-ready");

  const settingsTrigger = page.getByRole("button", { name: "设置", exact: true });
  const fallback = page.getByRole("dialog", { name: "Longo Code 设置" })
    .filter({ has: page.locator("[data-settings-fallback]") });
  const closeFallback = fallback.getByRole("button", { name: "关闭", exact: true });
  try {
    await settingsTrigger.click();
    await expect(fallback).toBeVisible();
    await expect(fallback).toHaveAccessibleDescription("正在打开设置…");
    await expect(closeFallback).toBeFocused();
    await page.keyboard.press("Escape");
    await expect(fallback).toHaveCount(0);
    await expect(settingsTrigger).toBeFocused();

    await settingsTrigger.click();
    await closeFallback.click();
    await expect(fallback).toHaveCount(0);

    await settingsTrigger.click();
    await expect(closeFallback).toBeFocused();
    await page.keyboard.press("Tab");
    await expect(closeFallback).toBeFocused();
    await page.keyboard.press("Shift+Tab");
    await expect(closeFallback).toBeFocused();
    await page.keyboard.press("Enter");
    await expect(fallback).toHaveCount(0);
    await expect(settingsTrigger).toBeFocused();

    await settingsTrigger.click();
    await expect(closeFallback).toBeFocused();
    releaseSettings?.();
    await expect(page.getByRole("dialog", { name: "Longo Code 设置" })).toBeVisible();
    await expect(fallback).toHaveCount(0);
  } finally {
    releaseSettings?.();
  }
});

test("opens Review on the concern that needs attention and toggles the pane closed", async ({ page }) => {
  await page.setViewportSize({ width: 1600, height: 1000 });
  await page.goto("/?fixture=unknown-diagnostic");

  const open = page.getByRole("button", { name: "查看任务结果" });
  await expect(open).toBeVisible();
  await open.click();

  const review = page.getByRole("complementary", { name: "审查与交付" });
  await expect(review).toBeVisible();
  await expect(review.getByRole("tab", { name: /详情/u })).toHaveAttribute("aria-selected", "true");
  await expect(review.getByText("结果待确认", { exact: true }).first()).toBeVisible();

  await page.getByRole("button", { name: "关闭审查面板" }).click();
  await expect(review).toHaveCount(0);
});

test("loads an older authoritative task page and resumes the exact task", async ({ page }) => {
  await page.goto("/?fixture=tasks-paged");

  const navigation = page.getByRole("complementary", { name: "工作与项目" });
  await expect(navigation.getByRole("heading", { name: "任务 · 3/4" })).toBeVisible();
  await navigation.getByRole("button", { name: "加载更早任务" }).click();

  await expect(navigation.getByRole("heading", { name: "任务 · 4" })).toBeVisible();
  const older = navigation.getByRole("button", { name: /^梳理模型路由与成本边界 /u });
  await expect(older).toBeVisible();
  await older.click();

  await expect(older.locator("xpath=ancestor::*[@data-session-selected][1]")).toHaveAttribute(
    "data-session-selected",
    "true",
  );
  await expect(page.getByText(
    "模型路由方案已完成：日常验证默认使用 DeepSeek Flash。",
    { exact: true },
  ).last()).toBeVisible();
});

test("finds and resumes an older task without loading every directory page first", async ({ page }) => {
  await page.goto("/?fixture=tasks-paged");

  const navigation = page.getByRole("complementary", { name: "工作与项目" });
  await expect(navigation.getByRole("heading", { name: "任务 · 3/4" })).toBeVisible();
  await navigation.getByRole("button", { name: "命令中心" }).click();
  const center = page.getByRole("dialog", { name: "命令中心" });
  await center.getByRole("combobox").fill("模型路由");

  const result = center.getByRole("option", { name: "梳理模型路由与成本边界" });
  await expect(result).toBeVisible();
  await result.click();

  await expect(page.getByRole("heading", { name: "梳理模型路由与成本边界" })).toBeVisible();
  await expect(page.getByText(
    "模型路由方案已完成：日常验证默认使用 DeepSeek Flash。",
    { exact: true },
  ).last()).toBeVisible();
  await expect(navigation.getByRole("heading", { name: "任务 · 4" })).toBeVisible();
  await expect(navigation.getByRole("button", { name: "加载更早任务" })).toHaveCount(0);
});

test("searches projects and opens an exact Java-projected task through the thin Desktop bridge", async ({ page }) => {
  await page.addInitScript(() => {
    const accepted = <T,>(value: T) => Promise.resolve({ supported: true as const, value });
    const noopSubscription = () => () => undefined;
    Object.defineProperty(window, "longoDesktop", { value: {
      host: "desktop",
      selectWorkspace: () => accepted(null),
      listRecentWorkspaces: () => accepted([
        { path: "/workspaces/compileflow", name: "compileflow", lastOpenedAt: "2026-08-14T12:20:00Z" },
      ]),
      openWorkspace: (path: string, sessionId?: string) => {
        (window as typeof window & { __openedTask?: readonly string[] }).__openedTask = [path, sessionId ?? ""];
        return accepted(path);
      },
      revealWorkspace: () => {
        const target = window as typeof window & { __revealedWorkspace?: number };
        target.__revealedWorkspace = (target.__revealedWorkspace ?? 0) + 1;
        return accepted(undefined);
      },
      revealFile: () => accepted(undefined),
      openInExternalEditor: () => accepted(undefined),
      openExternalUrl: () => accepted(undefined),
      showNotification: () => accepted(undefined),
      setBadge: () => accepted(undefined),
      setWindowTitle: () => accepted(undefined),
      setProductLocale: () => accepted(undefined),
      onMenuCommand: noopSubscription,
      onNotificationActivated: (listener: (sessionId: string) => void) => {
        (window as typeof window & { __activateNotification?: (sessionId: string) => void })
          .__activateNotification = listener;
        return () => undefined;
      },
      onWorkspaceTransition: noopSubscription,
      getPlatform: () => accepted("darwin"),
      getAppVersion: () => accepted("fixture"),
      checkUpdate: () => accepted({ available: false, version: "fixture" }),
      restartProduct: () => accepted(undefined),
      restartToUpdate: () => accepted(undefined),
      getProductConfiguration: () => accepted(null),
      saveProductConfiguration: () => accepted({
        provider: "deepseek", model: "deepseek-v4-flash", reasoningEffort: "high", credentialConfigured: false,
      }),
      removeProductCredential: () => accepted(undefined),
    }});
  });
  await page.goto("/?fixture=changes-ready");

  const openLocation = page.getByRole("button", { name: "打开位置" });
  await expect(openLocation).toBeVisible();
  await openLocation.click();
  await expect.poll(() => page.evaluate(() =>
    (window as typeof window & { __revealedWorkspace?: number }).__revealedWorkspace)).toBe(1);

  const draft = "切换项目后继续审查这个尚未发送的问题";
  await page.getByRole("textbox", { name: "任务输入" }).fill(draft);
  await page.keyboard.press("ControlOrMeta+K");
  let palette = page.getByRole("dialog", { name: "命令中心" });
  await palette.getByRole("combobox").fill("打开项目位置");
  await palette.getByRole("combobox").press("Enter");
  await expect.poll(() => page.evaluate(() =>
    (window as typeof window & { __revealedWorkspace?: number }).__revealedWorkspace)).toBe(2);

  await page.keyboard.press("ControlOrMeta+K");
  palette = page.getByRole("dialog", { name: "命令中心" });
  await palette.getByRole("combobox").fill("切换项目");
  await palette.getByRole("combobox").press("Enter");
  const projectPicker = page.getByRole("dialog", { name: "切换项目" });
  await expect(projectPicker.getByText("longo", { exact: true })).toBeVisible();
  await expect(projectPicker.getByRole("button", { name: /compileflow/u })).toBeVisible();
  await projectPicker.getByRole("button", { name: /compileflow/u }).click();
  await expect(projectPicker).toHaveCount(0);
  await expect.poll(() => page.evaluate(() =>
    (window as typeof window & { __openedTask?: readonly string[] }).__openedTask)).toEqual([
      "/workspaces/compileflow",
      "",
    ]);
  await expect(page.getByRole("textbox", { name: "任务输入" })).toContainText(draft);

  await page.getByRole("button", { name: "命令中心" }).click();
  const center = page.getByRole("dialog", { name: "命令中心" });
  const search = center.getByRole("combobox");
  await search.fill("Durable");
  const result = center.getByRole("option", { name: "审查 Durable 恢复边界" });
  await expect(result).toContainText("compileflow");
  await result.click();
  await expect.poll(() => page.evaluate(() =>
    (window as typeof window & { __openedTask?: readonly string[] }).__openedTask)).toEqual([
      "/workspaces/compileflow",
      "durable-audit",
    ]);

  await page.evaluate(() => {
    (window as typeof window & { __activateNotification?: (sessionId: string) => void })
      .__activateNotification?.("session-unknown");
  });
  await expect(page.locator("[data-session-selected='true']")).toContainText("核对远端发布结果");
});

test("keeps the current project and unsent draft when Java cannot settle project navigation", async ({ page }) => {
  await page.addInitScript(() => {
    const accepted = <T,>(value: T) => Promise.resolve({ supported: true as const, value });
    const noopSubscription = () => () => undefined;
    Object.defineProperty(window, "longoDesktop", { value: {
      host: "desktop",
      selectWorkspace: () => accepted(null),
      listRecentWorkspaces: () => accepted([
        { path: "/workspaces/compileflow", name: "compileflow", lastOpenedAt: "2026-08-14T12:20:00Z" },
      ]),
      openWorkspace: (path: string) => {
        const target = window as typeof window & { __projectOpenAttempts?: string[] };
        target.__projectOpenAttempts = [...(target.__projectOpenAttempts ?? []), path];
        return accepted(path);
      },
      revealWorkspace: () => accepted(undefined),
      revealFile: () => accepted(undefined),
      openInExternalEditor: () => accepted(undefined),
      openExternalUrl: () => accepted(undefined),
      showNotification: () => accepted(undefined),
      setBadge: () => accepted(undefined),
      setWindowTitle: () => accepted(undefined),
      setProductLocale: () => accepted(undefined),
      onMenuCommand: noopSubscription,
      onNotificationActivated: noopSubscription,
      onWorkspaceTransition: noopSubscription,
      getPlatform: () => accepted("darwin"),
      getAppVersion: () => accepted("fixture"),
      checkUpdate: () => accepted({ available: false, version: "fixture" }),
      restartProduct: () => accepted(undefined),
      restartToUpdate: () => accepted(undefined),
      getProductConfiguration: () => accepted(null),
      saveProductConfiguration: () => accepted({
        provider: "deepseek", model: "deepseek-v4-flash", reasoningEffort: "high", credentialConfigured: false,
      }),
      removeProductCredential: () => accepted(undefined),
    }});
  });
  await page.goto("/?fixture=product-state-save-failure");

  const draft = "这段未发送输入不能因为切项目失败而丢失";
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill(draft);
  await page.keyboard.press("ControlOrMeta+K");
  const palette = page.getByRole("dialog", { name: "命令中心" });
  await palette.getByRole("combobox").fill("切换项目");
  await palette.getByRole("combobox").press("Enter");
  const projectPicker = page.getByRole("dialog", { name: "切换项目" });
  await projectPicker.getByRole("button", { name: /compileflow/u }).click();

  await expect.poll(() => page.evaluate(() =>
    (window as typeof window & { __projectOpenAttempts?: string[] }).__projectOpenAttempts ?? [])).toEqual([]);
  await expect(page.getByText("项目没有切换，当前草稿仍然保留。请稍后重试。", { exact: true })).toBeVisible();
  await expect(projectPicker).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(editor).toContainText(draft);
});

test("explains why project switching waits instead of exposing a dead command", async ({ page }) => {
  await page.addInitScript(() => {
    const accepted = <T,>(value: T) => Promise.resolve({ supported: true as const, value });
    const noopSubscription = () => () => undefined;
    Object.defineProperty(window, "longoDesktop", { value: {
      host: "desktop",
      selectWorkspace: () => accepted(null),
      listRecentWorkspaces: () => accepted([
        { path: "/workspaces/compileflow", name: "compileflow", lastOpenedAt: "2026-08-14T12:20:00Z" },
      ]),
      openWorkspace: (path: string) => {
        const target = window as typeof window & { __projectOpenAttempts?: string[] };
        target.__projectOpenAttempts = [...(target.__projectOpenAttempts ?? []), path];
        return accepted(path);
      },
      revealWorkspace: () => accepted(undefined),
      revealFile: () => accepted(undefined),
      openInExternalEditor: () => accepted(undefined),
      openExternalUrl: () => accepted(undefined),
      showNotification: () => accepted(undefined),
      setBadge: () => accepted(undefined),
      setWindowTitle: () => accepted(undefined),
      setProductLocale: () => accepted(undefined),
      onMenuCommand: noopSubscription,
      onNotificationActivated: noopSubscription,
      onWorkspaceTransition: noopSubscription,
      getPlatform: () => accepted("darwin"),
      getAppVersion: () => accepted("fixture"),
      checkUpdate: () => accepted({ available: false, version: "fixture" }),
      restartProduct: () => accepted(undefined),
      restartToUpdate: () => accepted(undefined),
      getProductConfiguration: () => accepted(null),
      saveProductConfiguration: () => accepted({
        provider: "deepseek", model: "deepseek-v4-flash", reasoningEffort: "high", credentialConfigured: false,
      }),
      removeProductCredential: () => accepted(undefined),
    }});
  });
  await page.goto("/?fixture=running");
  await expect(page.locator('main[data-product-state-ready="true"]')).toBeVisible();

  await page.keyboard.press("ControlOrMeta+K");
  const palette = page.getByRole("dialog", { name: "命令中心" });
  await palette.getByRole("combobox").fill("切换项目");
  const command = palette.getByRole("option", { name: "切换项目" });
  await expect(command).toBeEnabled();
  await command.click();

  const picker = page.getByRole("dialog", { name: "切换项目" });
  await expect(picker.getByRole("status")).toHaveText(
    "当前任务仍在进行。完成或停止任务后即可切换项目；当前任务不会被意外中断。",
  );
  await expect(picker.getByRole("button", { name: /compileflow/u })).toBeDisabled();
  await expect(picker.getByRole("button", { name: "选择其他文件夹…" })).toBeDisabled();
  await expect.poll(() => page.evaluate(() =>
    (window as typeof window & { __projectOpenAttempts?: string[] }).__projectOpenAttempts ?? [])).toEqual([]);
});

test("opens the contextual review action directly on the diff workspace", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");

  await page.locator("[data-context-status]")
    .getByRole("button", { name: "审查变更" }).click();

  const review = page.getByRole("region", { name: "变更审查" });
  await expect(review).toBeVisible();
  await expect(review.getByRole("complementary", { name: "变更文件" })).toBeVisible();
  await expect(review.getByText("OrderService.java", { exact: true }).first()).toBeVisible();
  await expect(review.getByRole("button", { name: "提交变更" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);

  await review.getByRole("button", { name: "返回审查总览" }).click();
  const overview = page.getByRole("region", { name: "审查与交付" });
  await expect(overview).toBeVisible();
  await overview.getByRole("button", { name: "返回任务" }).click();
  await expect(page.getByRole("log", { name: "助手工作记录" })).toBeVisible();
  await expect(page.getByRole("region", { name: "变更审查" })).toHaveCount(0);
});

test("continues from deep Diff review directly into the required checks", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await page.locator("[data-context-status]")
    .getByRole("button", { name: "审查变更" }).click();
  const review = page.getByRole("region", { name: "变更审查" });
  await expect(review.getByRole("button", { name: "继续处理失败项" })).toBeVisible();

  await review.getByRole("button", { name: "继续处理失败项" }).click();
  await expect(review).toHaveCount(0);
  await expect(page.getByRole("textbox", { name: "任务输入" })).toContainText(verificationFollowUp);
});

test("preserves keyboard focus across Task, Review, and deep Diff navigation", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const reviewTrigger = page.getByRole("button", { name: "查看变更" });
  await reviewTrigger.focus();
  await page.keyboard.press("Enter");

  const taskHeading = page.getByRole("heading", { name: "修复订单重试语义", exact: true });
  await expect(taskHeading).toBeFocused();
  await expect(taskHeading).toHaveCSS("outline-style", "none");
  await page.getByRole("button", { name: "src/main/java/OrderService.java" }).click();

  await expect(taskHeading).toBeFocused();
  await page.getByRole("button", { name: "返回审查总览" }).click();
  await expect(taskHeading).toBeFocused();
  const backToTask = page.getByRole("button", { name: "返回任务" });
  await backToTask.click();
  await expect(reviewTrigger).toBeFocused();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
});

test("shows restored dialog focus only for keyboard dismissal", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const settings = page.getByRole("button", { name: "设置", exact: true });
  await settings.click();
  await page.getByRole("button", { name: "关闭对话框" }).click();
  await expect(settings).not.toBeFocused();

  await settings.focus();
  await page.keyboard.press("Enter");
  await page.keyboard.press("Escape");
  await expect(settings).toBeFocused();
});

test("turns failed checks into an explicit unsent repair-and-verification task", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");
  const panel = await openReviewPanel(page);
  await panel.getByRole("button", { name: "继续处理失败项" }).click();

  const composer = page.getByRole("textbox", { name: "任务输入" });
  await expect(composer).toContainText(verificationFollowUp);
  await expect(page.getByRole("region", { name: "审查与交付" })).toHaveCount(0);
  await expect(composer).toBeFocused();
});

test("prepares the same verification task only once across task and Review surfaces", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");
  await page.getByRole("button", { name: "继续处理失败项" }).click();
  await page.getByRole("button", { name: "审查变更" }).click();
  await page.getByRole("button", { name: "继续处理失败项" }).click();

  const composer = page.getByRole("textbox", { name: "任务输入" });
  let text = await composer.innerText();
  expect(text.split(verificationFollowUp)).toHaveLength(2);

  await composer.fill("先保留我的说明");
  await page.getByRole("button", { name: "继续处理失败项" }).click();
  text = await composer.innerText();
  expect(text).toContain("先保留我的说明");
  expect(text.split(verificationFollowUp)).toHaveLength(2);
});

test("keeps the task objective and success criteria editable as one revisioned product contract", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await page.getByRole("button", { name: "查看目标" }).click();
  const dialog = page.getByRole("dialog", { name: "编辑目标" });
  await dialog.getByRole("textbox", { name: "目标" }).fill("证明订单重试上下文始终一致");
  await dialog.getByRole("button", { name: "添加标准" }).click();
  await dialog.getByPlaceholder("可验证的完成条件").last().fill("所有重试路径使用同一订单标识");
  await dialog.getByRole("button", { name: "保存目标" }).click();

  await expect(dialog).toHaveCount(0);
  await page.getByRole("button", { name: "查看目标" }).click();
  await expect(page.getByRole("dialog", { name: "编辑目标" })
    .getByRole("textbox", { name: "目标" })).toHaveValue("证明订单重试上下文始终一致");
  await expect(page.getByRole("dialog", { name: "编辑目标" })
    .getByPlaceholder("可验证的完成条件")).toHaveCount(3);
});

test("does not present settled changes as deliverable when current checks do not cover them", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await openReviewPanel(page);
  const result = page.getByRole("region", { name: "任务结果" });
  await expect(page.locator("[data-review-attention]")).toHaveCount(0);
  await expect(result).toHaveAttribute("data-completion-readiness", "blocked");
  await expect(result.getByText("检查未通过", { exact: true })).toBeVisible();
  await expect(result.getByText("2 个文件 · +24 −7", { exact: true })).toBeVisible();
  await expect(result.getByText("检查：待重新验证", { exact: true })).toBeVisible();
  const goal = result.locator("[data-review-task-goal]");
  await expect(goal).toContainText("修复订单重试时丢失业务上下文的问题");
  await expect(goal).toContainText("2 项成功标准");
  await goal.locator("summary").click();
  await expect(goal).toContainText("相关定向测试与编译全部通过");
  await expect(result).not.toContainText("可信检查");
});

test("keeps the current goal readable without allowing mid-run contract edits", async ({ page }) => {
  await page.goto("/?fixture=running");

  await page.getByRole("button", { name: "查看目标" }).click();
  const dialog = page.getByRole("dialog", { name: "任务目标" });
  await expect(dialog.getByRole("textbox", { name: "目标" })).toHaveAttribute("readonly", "");
  await expect(dialog.locator('input[value="相关定向测试与编译全部通过"]')).toBeVisible();
  await expect(dialog.getByRole("button", { name: "保存目标" })).toHaveCount(0);
});

test("shows concrete active work without a duplicate generic exploration or model row", async ({ page }) => {
  await page.goto("/?fixture=running");

  const operation = page.locator("[data-operation-row]").filter({ hasText: "批量读取文件" });
  await expect(operation).toBeVisible();
  await expect(operation).toContainText("4 个文件");
  await expect(operation).toContainText("product/shell/workbench.tsx");
  await expect(operation).toContainText("product/timeline/timeline-row-view.tsx");
  await expect(operation).not.toContainText("product/clients/web/src/product/shell/workbench.tsx");
  await expect(page.getByText("探索代码库", { exact: true })).toHaveCount(0);
  const activity = page.locator("[data-context-status='running']");
  await expect(activity).toContainText("正在读取文件");
  await expect(page.getByText("模型正在推理", { exact: false })).toHaveCount(0);
});

test("keeps ordinary active work distinct from project checks", async ({ page }) => {
  await page.goto("/?fixture=running");

  const review = await openReviewPanel(page);
  await review.getByRole("tab", { name: "检查", exact: true }).click();
  const checks = review.getByRole("tabpanel", { name: "检查" });
  await expect(checks.getByText("任务仍在进行", { exact: true })).toBeVisible();
  await expect(checks.getByText("当前工作完成后，这里会显示与最新改动对应的检查结果。", { exact: true })).toBeVisible();
  await expect(checks.getByText("正在检查当前变更", { exact: true })).toHaveCount(0);
  await expect(checks.getByRole("button", { name: "准备提交" })).toHaveCount(0);
});

test("turns the prioritized failed-check status into the next unsent task", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const context = page.locator("[data-context-status='danger']");
  await expect(context).toHaveCount(1);
  await expect(context).toContainText("2 个文件已更改 · +24 −7");
  await expect(context).toContainText("检查未通过，需要处理后再交付");
  await expect(context.getByRole("button", { name: "审查变更" })).toBeVisible();
  await expect(context.getByRole("button", { name: "继续处理失败项" })).toBeVisible();
  await expect(page.locator("[data-context-status], [data-approval-dock], [data-question-dock], [data-pending-input-dock]"))
    .toHaveCount(1);
  await context.getByRole("button", { name: "继续处理失败项" }).click();
  await expect(page.getByRole("textbox", { name: "任务输入" }))
    .toContainText(verificationFollowUp);
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeFocused();
});

test("loads model usage only when Review details need it", async ({ page }) => {
  const usageRequests: string[] = [];
  page.on("request", (request) => {
    if (request.url().includes("usage-evidence-card")) usageRequests.push(request.url());
  });
  await page.goto("/?fixture=delivery-ready");

  const review = await openReviewPanel(page);
  await expect(review.getByRole("tab", { name: "变更" })).toHaveAttribute("aria-selected", "true");
  expect(usageRequests).toEqual([]);

  await review.getByRole("tab", { name: "详情" }).click();
  await expect(review.getByRole("region", { name: "模型使用" })).toBeVisible();
  expect(usageRequests).toHaveLength(1);
});

test("previews and commits only the exact reviewed task changes through Product-owned Git delivery", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");

  const usage = page.locator("[data-run-usage]");
  await expect(usage).toBeVisible();
  await expect(usage).toHaveAttribute("aria-label", "查看模型使用详情");
  await usage.focus();
  await expect(usage).toBeFocused();
  await usage.hover();
  await expect(page.getByRole("tooltip")).toContainText("模型服务输入缓存读取 8,064（64.6%）");
  await expect(page.getByRole("tooltip")).toContainText("首段响应 p95 842 毫秒");
  const timeline = page.getByRole("log", { name: "助手工作记录" });
  await expect(timeline.getByText("最新代码已通过检查，可以审查和交付。", { exact: true })).toHaveCount(0);
  await usage.click();
  const review = page.locator("[data-review-surface]");
  await expect(review).toBeVisible();
  await expect(review.getByRole("tab", { name: /详情/u })).toHaveAttribute("aria-selected", "true");
  await expect(review.getByRole("region", { name: "模型使用" })).toBeVisible();
  const result = page.getByRole("region", { name: "任务结果" });
  await expect(result).toHaveAttribute("data-completion-readiness", "ready");
  const usageEvidence = review.getByRole("region", { name: "模型使用" });
  await expect(usageEvidence).toContainText("执行用量14,356 tokens");
  await expect(usageEvidence).toContainText("模型输入缓存64.6%模型服务复用了 8,064 tokens");
  await expect(usageEvidence).toContainText("当前上下文0.3%3,164 / 1,000,000 tokens");
  await expect(usageEvidence.locator("summary")).toHaveText("完整用量与性能");
  await usageEvidence.locator("summary").click();
  await expect(usageEvidence.locator("[data-auxiliary-provider-usage]"))
    .toContainText("自动生成任务标题DeepSeek Flash已结算");
  await expect(usageEvidence.locator("[data-auxiliary-provider-usage]"))
    .toContainText("输入 182 · 输出 8 · USD 0.0000642");
  await expect(usageEvidence.getByText("12,480 tokens", { exact: true })).toBeVisible();
  await expect(usageEvidence).toContainText("未从缓存读取4,416 tokens");
  await expect(usageEvidence).toContainText("最近一次请求2,800 输入 · 缓存 78.5%");
  await expect(usageEvidence).toHaveAttribute("data-request-prefix-stable", "4");
  await expect(usageEvidence).toHaveAttribute("data-request-prefix-total", "4");
  await expect(usageEvidence).toContainText("缓存连续请求结构4/4 次仅追加历史");
  await expect(usageEvidence).toContainText("完整响应 p954,180 毫秒");
  await expect(usageEvidence).toContainText("服务商报告费用未报告");
  await expect(usageEvidence.getByRole("button", { name: "查看估算依据" }))
    .toBeVisible();
  await expect(usageEvidence.getByRole("button", { name: "查看估算依据" }))
    .toHaveAttribute("title", "deepseek-official-usd-2026-09-10-v4.1-peak-offpeak");
  await page.getByRole("tab", { name: /检查/u }).click();
  const checks = page.getByRole("tabpanel", { name: "检查 · 已通过" });
  await expect(checks).toContainText("最新检查已覆盖当前变更，可以继续审查和交付。");
  await expect(checks).toContainText("检查方式 · Maven");
  await expect(checks).toContainText("检查记录");
  await expect(checks).not.toContainText("OrderServiceTest · 18 项通过 · 0 项失败");
  await expect(checks).not.toContainText("Targeted tests and compilation passed");
  await page.getByRole("tab", { name: "变更" }).click();
  await result.getByRole("button", { name: "提交变更" }).click();

  const dialog = page.getByRole("dialog", { name: "交付已审查的变更" });
  await expect(dialog.getByText("fix/order-retry", { exact: true })).toBeVisible();
  await expect(dialog.getByText("src/main/java/OrderService.java", { exact: true })).toBeVisible();
  await expect(dialog.getByText("src/test/java/OrderServiceTest.java", { exact: true })).toBeVisible();
  await expect(dialog.getByRole("textbox", { name: "提交说明" }))
    .toHaveValue("修复订单重试时丢失业务上下文的问题，并证明重试语义没有回归。");

  const accessibility = await new AxeBuilder({ page }).include("[role=dialog]").analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);

  await dialog.getByRole("button", { name: "确认提交" }).click();
  await expect(dialog.getByText("变更已提交", { exact: true })).toBeVisible();
  await expect(dialog.getByText("提交 444444444444", { exact: true })).toBeVisible();
  await dialog.getByRole("button", { name: "返回任务" }).click();
  await expect(page.getByRole("region", { name: "变更审查" })).toHaveCount(0);
  await expect(page.getByRole("log", { name: "助手工作记录" })).toBeVisible();
  const delivered = page.getByRole("status").filter({ hasText: "任务已交付" });
  await expect(delivered).toBeVisible();
  await expect(delivered.getByRole("button", { name: "审查变更" })).toBeVisible();
  await expect(delivered.getByRole("button", { name: "继续交付" })).toBeVisible();
  await delivered.getByRole("button", { name: "继续交付" }).click();
  const resumedDelivery = page.getByRole("dialog", { name: "交付已审查的变更" });
  await expect(resumedDelivery.getByText("这些变更已经提交", { exact: true })).toBeVisible();
  await expect(resumedDelivery.getByRole("button", { name: "推送分支" })).toBeVisible();
});

test("delivers a reviewed task through Push and GitHub pull request at minimum Desktop width", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 720 });
  await page.goto("/?fixture=delivery-ready");

  await openReviewPanel(page);
  await page.getByRole("region", { name: "任务结果" })
    .getByRole("button", { name: "提交变更" }).click();
  const dialog = page.getByRole("dialog", { name: "交付已审查的变更" });
  await dialog.getByRole("button", { name: "确认提交" }).click();
  await expect(dialog.getByText("变更已提交", { exact: true })).toBeVisible();

  await dialog.getByRole("button", { name: "推送分支" }).click();
  await expect(dialog.getByText("分支可以安全推送", { exact: true })).toBeVisible();
  await dialog.getByRole("button", { name: "推送到 https://github.com/example/longo.git" }).click();
  await expect(dialog.getByText("分支已推送", { exact: true })).toBeVisible();
  await expect(dialog.getByRole("button", { name: "返回任务" })).toBeVisible();

  await dialog.getByRole("button", { name: "创建拉取请求" }).click();
  await expect(dialog.getByText("example/longo · main ← fix/order-retry", { exact: true }))
    .toBeVisible();
  await expect(dialog.getByRole("textbox", { name: "标题" }))
    .toHaveValue("修复订单重试时丢失业务上下文的问题，并证明重试语义没有回归。");
  await expect(dialog.getByRole("button", { name: "取消" })).toBeVisible();
  await dialog.getByRole("checkbox", { name: "先创建为草稿" }).check();

  const accessibility = await new AxeBuilder({ page }).include("[role=dialog]").analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);
  expect(await dialog.evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);

  await dialog.getByRole("button", { name: "创建拉取请求" }).click();
  await expect(dialog.getByText("拉取请求已创建", { exact: true })).toBeVisible();
  await expect(dialog).toContainText("example/longo · 进行中 · main ← fix/order-retry");
  await expect(dialog.getByText("#41 · 修复订单重试时丢失业务上下文的问题，并证明重试语义没有回归。", {
    exact: true,
  })).toBeVisible();
  await expect(dialog.getByRole("button", { name: "在 GitHub 中打开" })).toBeVisible();
  await expect(dialog.getByRole("button", { name: "返回任务" })).toBeVisible();
});

test("resumes remote delivery from Java commit truth after Renderer delivery state is lost", async ({ page }) => {
  await page.goto("/?fixture=delivery-committed");

  const delivered = page.getByRole("status").filter({ hasText: "任务已交付" });
  await expect(delivered).toBeVisible();
  await expect(delivered.getByRole("button", { name: "继续交付" })).toBeVisible();
  await expect(page.getByRole("button", { name: "提交变更", exact: true })).toHaveCount(0);

  await delivered.getByRole("button", { name: "继续交付" }).click();
  const dialog = page.getByRole("dialog", { name: "交付已审查的变更" });
  await expect(dialog.getByText("这些变更已经提交", { exact: true })).toBeVisible();
  await expect(dialog.getByText("提交 444444444444", { exact: true })).toBeVisible();
  await expect(dialog.getByRole("button", { name: "推送分支" })).toBeVisible();
});

test("recovers committed, pushed, and merged delivery facts without repeating side effects", async ({ page }) => {
  await page.goto("/?fixture=delivery-recovered");

  const delivered = page.getByRole("status").filter({ hasText: "任务已交付" });
  await delivered.getByRole("button", { name: "继续交付" }).click();
  const dialog = page.getByRole("dialog", { name: "交付已审查的变更" });
  await expect(dialog.getByText("这些变更已经提交", { exact: true })).toBeVisible();

  await dialog.getByRole("button", { name: "推送分支" }).click();
  await expect(dialog.getByText("远端已经包含本次提交", { exact: true })).toBeVisible();
  await expect(dialog.getByRole("button", { name: /推送到/u })).toHaveCount(0);

  await dialog.getByRole("button", { name: "创建拉取请求" }).click();
  await expect(dialog.getByText("拉取请求已经存在", { exact: true })).toBeVisible();
  await expect(dialog).toContainText("example/longo · 已合并 · main ← fix/order-retry");
  await expect(dialog.getByRole("button", { name: "创建拉取请求" })).toHaveCount(0);
  await expect(dialog.getByRole("button", { name: "在 GitHub 中打开" })).toBeVisible();
});

test("never retries an UNKNOWN pull request and reconciles the exact hosted result", async ({ page }) => {
  await page.goto("/?fixture=delivery-pr-unknown");

  await openReviewPanel(page);
  await page.getByRole("region", { name: "任务结果" })
    .getByRole("button", { name: "提交变更" }).click();
  const dialog = page.getByRole("dialog", { name: "交付已审查的变更" });
  await dialog.getByRole("button", { name: "确认提交" }).click();
  await dialog.getByRole("button", { name: "推送分支" }).click();
  await dialog.getByRole("button", { name: "推送到 https://github.com/example/longo.git" }).click();
  await dialog.getByRole("button", { name: "创建拉取请求" }).click();
  await dialog.getByRole("button", { name: "创建拉取请求" }).click();

  await expect(dialog.getByText("创建结果暂时无法确认", { exact: true })).toBeVisible();
  await expect(dialog).toContainText("不会自动重试");
  await expect(dialog.getByRole("button", { name: "复制诊断信息" })).toBeVisible();
  await expect(dialog.getByText("git.pull-request-outcome-unknown", { exact: false })).toHaveCount(0);
  await expect(dialog.getByText("GitHub accepted the request", { exact: false })).toHaveCount(0);
  await expect(dialog.getByRole("button", { name: "创建拉取请求" })).toHaveCount(0);

  await dialog.getByRole("button", { name: "核对 GitHub" }).click();
  await expect(dialog.getByText("拉取请求已经存在", { exact: true })).toBeVisible();
  await expect(dialog.getByText("#41 · 修复订单重试时丢失业务上下文的问题，并证明重试语义没有回归。", {
    exact: true,
  })).toBeVisible();
  await expect(dialog.getByRole("button", { name: "在 GitHub 中打开" })).toBeVisible();
});

test("opens model usage in the dedicated Review workspace at medium Desktop widths", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.goto("/?fixture=delivery-ready");

  await page.getByRole("button", { name: "查看模型使用详情" }).click();

  const review = page.getByRole("region", { name: "审查与交付" });
  await expect(review).toBeVisible();
  await expect(review.getByRole("button", { name: "返回任务" })).toBeVisible();
  await expect(review.getByRole("tab", { name: /详情/u })).toHaveAttribute("aria-selected", "true");
  await expect(review.getByRole("region", { name: "模型使用" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
});

test("escalates context pressure without turning the header into a dashboard", async ({ page }) => {
  await page.goto("/?fixture=context-pressure");

  const usage = page.locator("[data-run-usage]");
  await expect(usage).toBeVisible();
  await expect(usage).toHaveAttribute("data-usage-tone", "warning");
  await expect(usage).toHaveText("");
  await usage.hover();
  await expect(page.getByRole("tooltip")).toContainText("当前上下文 870,364 / 1,000,000（87%）");
  await expect(page.getByRole("tooltip")).toContainText("自动重试已发起 1/1 次 · 计划等待 500 毫秒");

  const accessibility = await new AxeBuilder({ page }).include("[data-workbench-header]").analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);

  await usage.click();
  const usageEvidence = page.getByRole("region", { name: "模型使用" });
  await usageEvidence.locator("summary").click();
  const retryEvidence = usageEvidence.locator("[data-provider-retry-usage]");
  await expect(retryEvidence).toContainText("自动重试已发起 1/1 次");
  await expect(retryEvidence).toContainText("计划等待 500 毫秒 · 模型服务限流");
  await expect(retryEvidence).not.toContainText("DEEPSEEK_HTTP_429");
});

test("keeps same-task auto compaction primary while retaining an explicit fresh-task fallback", async ({ page }) => {
  await page.goto("/?fixture=context-critical");

  await expect(page.locator("[data-run-usage]")).toHaveAttribute("data-usage-tone", "critical");
  const rail = page.locator("[data-context-status='compaction']");
  await expect(rail).toContainText("下次运行前会自动整理");
  await expect(rail).toContainText("完整任务记录仍保留在本机");
  await expect(rail.getByRole("button")).toHaveCount(0);

  await page.getByRole("button", { name: "命令中心", exact: true }).click();
  const center = page.getByRole("dialog", { name: "命令中心" });
  await center.getByRole("combobox").fill("在新任务中继续");
  await center.getByRole("combobox").press("Enter");

  const landing = page.getByRole("region", { name: "新任务" });
  await expect(landing).toBeVisible();
  const composer = landing.getByRole("textbox", { name: "任务输入" });
  await expect(composer).toBeFocused();
  await expect(composer).toContainText("在新的上下文中继续下面的任务");
  await expect(composer).toContainText("修复订单重试时丢失业务上下文的问题");
  await expect(composer).toContainText("最近检查：已通过 · 对应当前变更");
  await expect(composer).not.toContainText("passed / CURRENT");
  await expect(composer).toContainText("开始修改前请重新检查当前工作区");
  await expect(page.locator("[data-run-usage]")).toHaveCount(0);
});

test("never retries an UNKNOWN commit blindly and reconciles it into a stable delivered task", async ({ page }) => {
  await page.goto("/?fixture=delivery-unknown");
  await openReviewPanel(page);
  await page.getByRole("region", { name: "任务结果" })
    .getByRole("button", { name: "提交变更" }).click();
  const dialog = page.getByRole("dialog", { name: "交付已审查的变更" });
  await dialog.getByRole("button", { name: "确认提交" }).click();

  await expect(dialog.getByText("提交结果暂时无法确认", { exact: true })).toBeVisible();
  await expect(dialog).toContainText("请先根据操作标识核对当前提交与交付状态");
  await expect(dialog.getByRole("button", { name: "确认提交", exact: true })).toHaveCount(0);
  await expect(dialog.getByRole("button", { name: "复制诊断信息", exact: true })).toBeVisible();
  await expect(dialog.getByText("git.commit-outcome-unknown", { exact: false })).toHaveCount(0);
  await expect(dialog.getByText("The branch moved while confirmation was being settled", { exact: true })).toHaveCount(0);
  await dialog.getByRole("button", { name: "核对提交结果" }).click();
  await expect(dialog.getByText("这些变更已经提交", { exact: true })).toBeVisible();
  await dialog.getByRole("button", { name: "关闭" }).click();
  await expect(page.getByRole("region", { name: "任务结果" })).toContainText("任务已交付");
});

test("keeps Git unchanged when a reviewed preview becomes stale and requires a fresh review", async ({ page }) => {
  await page.goto("/?fixture=delivery-stale");
  await openReviewPanel(page);
  await page.getByRole("region", { name: "任务结果" })
    .getByRole("button", { name: "提交变更" }).click();
  const dialog = page.getByRole("dialog", { name: "交付已审查的变更" });
  await dialog.getByRole("button", { name: "确认提交" }).click();

  await expect(dialog.getByText("项目已在审查后发生变化", { exact: true })).toBeVisible();
  await expect(dialog.getByText("项目内容已在审查后变化。没有提交任何内容；请重新核对当前变更。", { exact: true }))
    .toBeVisible();
  await expect(dialog.getByText("The repository changed after the commit preview was created", { exact: true }))
    .toBeHidden();
  await dialog.getByRole("button", { name: "重新核对" }).click();
  await expect(dialog.getByRole("button", { name: "确认提交" })).toBeVisible();
  await dialog.getByRole("button", { name: "关闭" }).click();
  await expect(page.getByRole("region", { name: "任务结果" }))
    .toContainText("检查已通过，变更可以审查");
});

test("renders the Agent-first shared workbench with bounded Timeline DOM", async ({ page }) => {
  const consoleErrors: string[] = [];
  page.on("console", (message) => {
    if (message.type() === "error") consoleErrors.push(message.text());
  });
  await page.goto("/?fixture=long");
  await expect(page.getByRole("main")).toHaveAttribute("data-host", "browser");
  await expect(page.getByRole("log", { name: "助手工作记录" })).toBeVisible();
  await expect(page.getByRole("region", { name: "任务输入" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "查看变更" })).toHaveAttribute("aria-expanded", "false");
  const renderedRows = await page.getByRole("log").locator("article").count();
  expect(renderedRows).toBeGreaterThan(0);
  expect(renderedRows).toBeLessThan(60);
  await page.getByRole("button", { name: "查看变更" }).click();
  const workPane = page.locator("[data-review-surface]");
  await expect(workPane).toBeVisible();
  await expect(workPane.getByRole("tab", { name: "方案" })).toHaveCount(0);
  await expect(workPane.getByRole("tab", { name: /^变更/ })).toBeVisible();
  await expect(workPane.getByRole("tab", { name: "文件" })).toBeVisible();
  await expect(workPane.getByRole("tab", { name: /^检查/ })).toBeVisible();
  await expect(workPane.getByRole("tab", { name: /^详情/ })).toBeVisible();
  await expect(page.getByRole("button", { name: "返回任务" })).toBeVisible();
  await expect(page.locator("[data-task-workspace]")).toHaveCount(0);
  expect(consoleErrors).toEqual([]);
});

test("keeps virtualized history outside the screen-reader live channel", async ({ page }) => {
  await page.goto("/?fixture=long");

  await expect(page.getByRole("log", { name: "助手工作记录" })).toHaveAttribute("aria-live", "off");
  await expect(page.locator("[data-timeline-announcement]")).toHaveCount(1);
});

test("prepends frozen session history without moving the row being read", async ({ page }) => {
  await page.goto("/?fixture=history-paged");

  const timeline = page.locator("[data-timeline-scroll]");
  await expect(page.locator("[data-timeline-key^='long-']").last()).toBeVisible();
  await timeline.evaluate((element) => {
    element.scrollTop = 0;
    element.dispatchEvent(new Event("scroll"));
  });
  await expect(page.getByText("正在载入更早记录…", { exact: true })).toBeVisible();
  const firstCurrentKey = await page.locator("[data-timeline-key^='long-']").evaluateAll((rows) => {
    const scroll = document.querySelector<HTMLElement>("[data-timeline-scroll]");
    if (scroll === null) return "";
    const viewportTop = scroll.getBoundingClientRect().top;
    return rows.find((row) => row.getBoundingClientRect().bottom > viewportTop)
      ?.getAttribute("data-timeline-key") ?? "";
  });
  expect(firstCurrentKey).not.toBe("");
  const firstCurrentRow = page.locator(`[data-timeline-key='${firstCurrentKey}']`);
  await expect(firstCurrentRow).toBeVisible();
  const before = await firstCurrentRow.boundingBox();

  await expect(page.getByText("正在载入更早记录…", { exact: true })).toHaveCount(0);
  const after = await firstCurrentRow.boundingBox();
  expect(before).not.toBeNull();
  expect(after).not.toBeNull();
  expect(Math.abs(after!.y - before!.y)).toBeLessThanOrEqual(2);
  expect(await timeline.evaluate((element) => element.scrollTop)).toBeGreaterThan(0);

  await timeline.hover();
  const scrollHeight = await timeline.evaluate((element) => element.scrollHeight);
  await page.mouse.wheel(0, -scrollHeight);
  await expect(page.locator("[data-timeline-key^='long-0-']")).toBeVisible();
});

test("keeps the reader in history when a new task row is appended", async ({ page }) => {
  await page.goto("/?fixture=long");

  const timeline = page.locator("[data-timeline-scroll]");
  await expect(page.locator("[data-timeline-key^='long-']").last()).toBeVisible();
  await timeline.evaluate((element) => {
    element.scrollTop = element.scrollHeight / 2;
    element.dispatchEvent(new Event("scroll"));
  });
  await expect(page.getByRole("button", { name: "回到最新" })).toBeVisible();
  const before = await timeline.evaluate((element) => element.scrollTop);

  const composer = page.getByRole("textbox", { name: "任务输入" });
  await composer.fill("补充一个不会打断历史阅读的任务说明");
  await page.locator("[data-composer-action='follow-up']").click();

  await expect(page.getByRole("button", { name: "回到最新" })).toBeVisible();
  const after = await timeline.evaluate((element) => element.scrollTop);
  expect(Math.abs(after - before)).toBeLessThanOrEqual(2);
  await expect(page.locator("[data-timeline-key='fixture-appended-1']")).toHaveCount(0);

  await page.getByRole("button", { name: "回到最新" }).click();
  await expect(page.locator("[data-timeline-key='fixture-appended-1']")).toBeVisible();
});

test("coalesces continuous streaming while following the live row at the end", async ({ page }) => {
  await page.goto("/?fixture=streaming");

  await expect(page.locator("[data-timeline-key^='long-299-']")).toBeVisible();
  await page.evaluate(() => {
    const scroll = document.querySelector("[data-timeline-scroll]");
    if (scroll === null) throw new Error("timeline unavailable");
    let mutationCallbacks = 0;
    const observer = new MutationObserver(() => mutationCallbacks++);
    observer.observe(scroll, { childList: true, characterData: true, subtree: true });
    Object.assign(window, {
      __longoStreamingMutations: () => mutationCallbacks,
      __longoStreamingObserver: observer,
    });
  });

  const composer = page.getByRole("textbox", { name: "任务输入" });
  await composer.fill("验证连续流式输出");
  await page.locator("[data-composer-action='steer']").click();

  const liveRow = page.locator("[data-timeline-key='fixture-live-assistant']");
  await expect(liveRow).toContainText("流式片段 240。", { timeout: 10_000 });
  const metrics = await page.evaluate(() => ({
    mutationCallbacks: (window as unknown as {
      __longoStreamingMutations: () => number;
    }).__longoStreamingMutations(),
    renderedRows: document.querySelectorAll("[data-timeline-key]").length,
    atEnd: (() => {
      const element = document.querySelector<HTMLElement>("[data-timeline-scroll]");
      return element !== null
        && element.scrollHeight - element.scrollTop - element.clientHeight <= 100;
    })(),
  }));
  expect(metrics.mutationCallbacks).toBeLessThan(80);
  expect(metrics.renderedRows).toBeLessThan(60);
  expect(metrics.atEnd).toBe(true);
});

test("does not let continuous streaming steal the reader from history", async ({ page }) => {
  await page.goto("/?fixture=streaming");

  const timeline = page.locator("[data-timeline-scroll]");
  await expect(page.locator("[data-timeline-key^='long-299-']")).toBeVisible();
  await timeline.evaluate((element) => {
    element.scrollTop = element.scrollHeight / 2;
    element.dispatchEvent(new Event("scroll"));
  });
  await expect(page.getByRole("button", { name: "回到最新" })).toBeVisible();
  const before = await timeline.evaluate((element) => element.scrollTop);

  const composer = page.getByRole("textbox", { name: "任务输入" });
  await composer.fill("验证阅读历史时的连续输出");
  await page.locator("[data-composer-action='steer']").click();
  await page.waitForTimeout(900);

  const after = await timeline.evaluate((element) => element.scrollTop);
  expect(Math.abs(after - before)).toBeLessThanOrEqual(2);
  await expect(page.getByRole("button", { name: "回到最新" })).toBeVisible();
  await expect(page.locator("[data-timeline-key='fixture-live-assistant']")).toHaveCount(0);
  await page.getByRole("button", { name: "回到最新" }).click();
  await expect(page.locator("[data-timeline-key='fixture-live-assistant']"))
    .toContainText("流式片段 240。", { timeout: 10_000 });
});

test("keeps the visible history anchor when an overscanned row above it expands", async ({ page }) => {
  await page.goto("/?fixture=long");

  const timeline = page.locator("[data-timeline-scroll]");
  await expect(page.locator("[data-timeline-key^='long-']").last()).toBeVisible();
  await timeline.evaluate((element) => {
    element.scrollTop = element.scrollHeight / 2;
    element.dispatchEvent(new Event("scroll"));
  });

  let candidates = { above: "", anchor: "", expanded: false };
  await expect.poll(async () => {
    candidates = await page.locator("[data-timeline-key]").evaluateAll((rows) => {
      const scroll = document.querySelector<HTMLElement>("[data-timeline-scroll]");
      if (scroll === null) return { above: "", anchor: "", expanded: false };
      const viewport = scroll.getBoundingClientRect();
      const measured = rows.map((row) => {
        const bounds = row.getBoundingClientRect();
        const progress = row.querySelector<HTMLElement>("[data-run-progress-disclosure]");
        const expandable = progress === null
          ? row.querySelector<HTMLElement>("button[aria-expanded='false']")
          : progress;
        return {
          key: row.getAttribute("data-timeline-key") ?? "",
          top: bounds.top,
          bottom: bounds.bottom,
          expandable: expandable !== null,
          expanded: expandable?.getAttribute("aria-expanded") === "true",
        };
      });
      const above = measured
        .filter((row) => row.expandable && row.bottom <= viewport.top)
        .sort((left, right) => right.bottom - left.bottom)[0]?.key ?? "";
      const anchor = measured
        .filter((row) => row.bottom > viewport.top)
        .sort((left, right) => left.top - right.top)[0]?.key ?? "";
      return {
        above,
        anchor,
        expanded: measured.find((row) => row.key === above)?.expanded ?? false,
      };
    });
    return candidates.above !== "" && candidates.anchor !== "";
  }).toBe(true);

  const anchor = page.locator(`[data-timeline-key='${candidates.anchor}']`);
  const before = await anchor.boundingBox();
  const progressDisclosure = page.locator(
    `[data-timeline-key='${candidates.above}'] [data-run-progress-disclosure]`,
  );
  const fallbackDisclosure = page.locator(
    `[data-timeline-key='${candidates.above}'] button[aria-expanded]`,
  ).first();
  const disclosure = await progressDisclosure.count() > 0 ? progressDisclosure : fallbackDisclosure;
  await disclosure
    .evaluate((button: HTMLElement) => button.click());
  await expect(disclosure).toHaveAttribute("aria-expanded", String(!candidates.expanded));
  await page.evaluate(() => new Promise<void>((resolve) => {
    requestAnimationFrame(() => resolve());
  }));
  const after = await anchor.boundingBox();
  expect(before).not.toBeNull();
  expect(after).not.toBeNull();
  expect(Math.abs(after!.y - before!.y)).toBeLessThanOrEqual(2);

  await disclosure
    .evaluate((button: HTMLElement) => button.click());
  await expect(disclosure).toHaveAttribute("aria-expanded", String(candidates.expanded));
  await page.evaluate(() => new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
  }));
  const afterCollapse = await anchor.boundingBox();
  expect(afterCollapse).not.toBeNull();
  expect(Math.abs(afterCollapse!.y - before!.y)).toBeLessThanOrEqual(2);

  await disclosure
    .evaluate((button: HTMLElement) => button.click());
  await expect(disclosure).toHaveAttribute("aria-expanded", String(!candidates.expanded));
  await page.evaluate(() => new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
  }));
  const afterReopen = await anchor.boundingBox();
  expect(afterReopen).not.toBeNull();
  expect(Math.abs(afterReopen!.y - before!.y)).toBeLessThanOrEqual(2);
});

test("retains the reader's text selection while live work grows below the viewport", async ({ page }) => {
  await page.goto("/?fixture=streaming");

  const timeline = page.locator("[data-timeline-scroll]");
  await expect(page.locator("[data-timeline-key^='long-299-']")).toBeVisible();
  const composer = page.getByRole("textbox", { name: "任务输入" });
  await composer.fill("验证阅读选择不会被实时输出破坏");
  await page.locator("[data-composer-action='steer']").click();
  await expect(page.locator("[data-timeline-key='fixture-live-assistant']"))
    .toContainText("流式片段", { timeout: 5_000 });
  await page.evaluate(() => new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
  }));
  await timeline.evaluate((element) => {
    element.scrollTop = element.scrollHeight / 2;
    element.dispatchEvent(new Event("scroll"));
  });
  await expect(page.getByRole("button", { name: "回到最新" })).toBeVisible();

  const selected = await page.locator("[data-timeline-key]").evaluateAll((rows) => {
    const scroll = document.querySelector<HTMLElement>("[data-timeline-scroll]");
    if (scroll === null) throw new Error("timeline unavailable");
    const viewport = scroll.getBoundingClientRect();
    const row = rows.find((candidate) => {
      const bounds = candidate.getBoundingClientRect();
      return bounds.top >= viewport.top && bounds.bottom <= viewport.bottom
        && (candidate.textContent?.trim().length ?? 0) >= 8;
    });
    if (row === undefined) throw new Error("no fully visible readable row");
    const walker = document.createTreeWalker(row, NodeFilter.SHOW_TEXT);
    const text = walker.nextNode();
    if (!(text instanceof Text) || text.data.length === 0) throw new Error("row has no selectable text");
    const range = document.createRange();
    range.selectNodeContents(text);
    const selection = window.getSelection();
    selection?.removeAllRanges();
    selection?.addRange(range);
    return {
      key: row.getAttribute("data-timeline-key") ?? "",
      text: selection?.toString() ?? "",
      y: row.getBoundingClientRect().y,
    };
  });
  expect(selected.key).not.toBe("");
  expect(selected.text).not.toBe("");

  await page.waitForTimeout(900);

  const retained = await page.evaluate((key) => {
    const row = document.querySelector<HTMLElement>(`[data-timeline-key='${key}']`);
    return {
      text: window.getSelection()?.toString() ?? "",
      y: row?.getBoundingClientRect().y ?? Number.NaN,
    };
  }, selected.key);
  expect(retained.text).toBe(selected.text);
  expect(Number.isFinite(retained.y)).toBe(true);
  expect(Math.abs(retained.y - selected.y)).toBeLessThanOrEqual(2);
  await expect(page.getByRole("button", { name: "回到最新" })).toBeVisible();
});

test("keeps the Desktop workbench on one aligned product grid", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto("/?fixture=changes-ready");

  const sessions = page.getByRole("complementary", { name: "工作与项目" });
  await expect(sessions).not.toHaveAttribute("aria-busy", "true");
  const timeline = page.getByRole("log", { name: "助手工作记录" }).locator(":scope > div");
  const composer = page.locator("[data-composer-surface]");
  const [sessionsBox, timelineBox, composerBox] = await Promise.all([
    sessions.boundingBox(),
    timeline.boundingBox(),
    composer.boundingBox(),
  ]);

  expect(sessionsBox?.width).toBeGreaterThanOrEqual(220);
  await expect(page.getByRole("button", { name: "查看变更" })).toBeVisible();
  expect(timelineBox?.width).toBeLessThanOrEqual(834);
  expect(composerBox?.width).toBeLessThanOrEqual(834);
  expect(Math.abs((timelineBox?.x ?? 0) - (composerBox?.x ?? 0))).toBeLessThanOrEqual(2);
  expect(Math.abs((timelineBox?.width ?? 0) - (composerBox?.width ?? 0))).toBeLessThanOrEqual(2);
  await expect(page.locator("[data-task-brief]")).toHaveCount(0);
  await expect(page.getByRole("button", { name: "查看目标" })).toBeVisible();
});

test("opens model settings explicitly and preserves the failed task", async ({ page }, testInfo) => {
  const recoveryIntents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] reconcile:")) recoveryIntents.push(message.text());
  });
  await page.goto("/?fixture=provider-rejected");
  const warning = page.getByText("模型凭据未通过验证", { exact: true });
  const recoveryRail = page.locator('[data-context-status="warning"]');
  await expect(warning).toBeVisible();
  await expect(recoveryRail).toContainText("任务未完成");
  await expect(recoveryRail.getByRole("button", { name: "继续任务", exact: true })).toBeVisible();
  await expect(page.getByText("工作已完成", { exact: true })).toHaveCount(0);
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(page.locator('[data-session-selected="true"]')).toBeVisible();
  const taskTitle = await page.locator("h1").textContent();
  await page.screenshot({ path: testInfo.outputPath("provider-recovery.png") });
  await page.getByRole("button", { name: "打开模型设置", exact: true }).click();
  const settings = page.getByRole("dialog", { name: "Longo Code 设置" });
  await expect(settings).toBeVisible();
  await expect(settings.getByRole("region", { name: "模型与凭据" })).toBeVisible();
  await expect(settings.locator('input[name="product-provider"][value="deepseek"]')).toBeChecked();
  await expect(settings.locator('input[name="product-provider"][value="openai"]')).not.toBeChecked();
  await expect(settings.locator('input[name="product-provider"][value="openai-compatible"]')).not.toBeChecked();
  await expect(settings.getByText("请在桌面版中管理系统凭据；浏览器入口会使用相同的安全模型配置。")).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(settings).toHaveCount(0);
  await expect(warning).toBeVisible();
  await expect(page.locator("h1")).toHaveText(taskTitle!);

  await recoveryRail.getByRole("button", { name: "继续任务", exact: true }).click();
  await expect.poll(() => recoveryIntents).toEqual([
    "[fixture] reconcile:recovery-required:session-current",
  ]);
  await expect(recoveryRail).toBeHidden();
  await expect(page.locator('[data-session-selected="true"] [data-session-phase="running"]'))
    .toBeVisible();
  await expect(page.getByRole("button", { name: "继续任务", exact: true })).toHaveCount(0);
  await expect(warning).toBeVisible();
});

test("keeps high-frequency product metadata on a readable typography floor", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.goto("/?fixture=changes-ready");

  const readableMetadata = [
    page.locator("#project-navigation-heading"),
    page.locator("[data-session-phase-label]").first(),
    page.getByRole("combobox", { name: "选择任务权限" }),
  ];
  for (const locator of readableMetadata) {
    await expect(locator).toBeVisible();
    expect(await locator.evaluate((element) => Number.parseFloat(getComputedStyle(element).fontSize)))
      .toBeGreaterThanOrEqual(12);
  }

  await page.getByRole("button", { name: "设置", exact: true }).click();
  const settings = page.getByRole("dialog", { name: "Longo Code 设置" });
  const pricing = settings.getByText(/最高输入 US\$/u).first();
  await expect(pricing).toBeVisible();
  expect(await pricing.evaluate((element) => Number.parseFloat(getComputedStyle(element).fontSize)))
    .toBeGreaterThanOrEqual(12);
});

test("keeps check bookkeeping out of the narrative while preserving the task result", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");

  await expect(page.locator('[data-event-card][data-tone="positive"]')).toHaveCount(0);
  await expect(page.locator('[data-event-card][data-tone="danger"]')).toHaveCount(0);
  const recoveredFailure = page.locator("[data-run-progress]").filter({ hasText: "后续结果已更新" });
  await expect(recoveredFailure.getByRole("button", { name: /较早步骤曾未通过/u }))
    .toHaveAttribute("aria-expanded", "false");
  await expect(recoveredFailure.getByText("./mvnw -Dtest=OrderServiceTest test", { exact: true }))
    .toBeHidden();
  const completed = page.locator('[data-context-status="default"]');
  await expect(completed).toContainText("检查已通过，变更可以审查");
  await completed.getByRole("button", { name: "审查变更", exact: true }).click();
  await expect(page.getByRole("region", { name: "变更审查" })).toContainText("检查：已通过");
  await page.getByRole("button", { name: "返回审查总览", exact: true }).click();
  const result = page.getByRole("region", { name: "任务结果" });
  await expect(result).toContainText("检查已通过，变更可以审查");
  await expect(result).toContainText("检查：已通过");
});

test("has no serious accessibility violations in the primary workbench", async ({ page }) => {
  await page.goto("/");
  const results = await new AxeBuilder({ page })
    .analyze();
  expect(results.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);
});

test("keeps the restrained dark workbench accessible", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");
  await page.getByRole("button", { name: "设置", exact: true }).click();
  const settings = page.getByRole("dialog", { name: "Longo Code 设置" });
  await settings.getByRole("button", { name: "外观" }).click();
  await settings.getByRole("group", { name: "主题" }).getByRole("radio", { name: "深色" }).click();
  await settings.getByRole("button", { name: "关闭对话框" }).click();
  await expect(settings).toHaveCount(0);

  await expect(page.locator("html")).toHaveAttribute("data-theme", "dark");
  const results = await new AxeBuilder({ page }).analyze();
  expect(results.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);
});

test("turns a blank draft into a clear product starting point without placeholder promises", async ({ page }) => {
  await page.goto("/?fixture=empty");

  const landing = page.getByRole("region", { name: "新任务" });
  await expect(landing.getByRole("heading", { name: "想在 longo 中完成什么？" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  await expect(page.getByText(/0\s+个文件/u)).toHaveCount(0);
  await expect(page.getByText(/首版只提供/u)).toHaveCount(0);
  await expect(page.getByRole("button", { name: "查看变更" })).toHaveCount(0);
  await expect(landing.getByRole("button", { name: /理解代码/u })).toBeVisible();
  await expect(landing.getByRole("button", { name: /开始实施/u })).toBeVisible();
  const model = page.getByRole("button", { name: "选择新任务模型" });
  await expect(model).toContainText("DeepSeek Flash");
  await model.click();
  await page.getByRole("menuitem", { name: /模型：DeepSeek Flash/u }).click();
  await page.getByRole("menuitemradio", { name: /DeepSeek V4 Pro/u }).click();
  await expect(model).toContainText("DeepSeek V4 Pro");

  await landing.getByRole("button", { name: /理解代码/u }).click();
  const composer = landing.getByRole("textbox", { name: "任务输入" });
  await expect(composer).toContainText("解释这个项目的整体结构");
  await expect(page.getByText("默认", { exact: true })).toHaveCount(0);
  await expect(landing.getByRole("button", { name: /理解代码/u })).toHaveCount(0);
});

test("keeps rate-limit waiting understandable and cancellable at minimum Desktop width", async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 960, height: 640 });
  await page.clock.install();
  await page.goto("/?fixture=rate-limited");
  const rail = page.locator('[data-context-status="running"]');
  await expect(rail).toContainText("模型服务请求受限");
  await expect(page.locator("[data-timeline-announcement]"))
    .toHaveText("模型服务请求受限，稍后自动重试");
  await expect(rail).toContainText("第 2/3 次");
  await expect(rail.locator("[data-retry-countdown]")).toContainText("秒后重试");
  await page.clock.fastForward(61_000);
  await expect(rail).not.toContainText("模型响应较慢");
  const stop = page.locator("[data-composer-action='stop']");
  await expect(stop).toBeEnabled();
  const accessibility = await new AxeBuilder({ page }).include('[data-context-status="running"]').analyze();
  expect(accessibility.violations.filter((violation) => ["critical", "serious"].includes(violation.impact ?? ""))).toEqual([]);
  await page.screenshot({ path: testInfo.outputPath("rate-limit.png") });
  await stop.click();
  await expect(rail).toContainText("正在停止");
  await expect(page.locator("[data-retry-countdown]")).toHaveCount(0);
});

test("focuses Composer after an explicit new-task action", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");

  await expect(page.locator("[data-run-usage]")).toBeVisible();

  await page.getByRole("button", { name: "新建任务", exact: true }).click();
  await expect(page.getByRole("heading", { name: "想在 longo 中完成什么？" })).toBeVisible();
  const composer = page.getByRole("textbox", { name: "任务输入" });
  await expect(composer).toBeFocused();
  await page.keyboard.type("直接开始输入");
  await expect(composer).toContainText("直接开始输入");
  await expect(page.getByRole("button", { name: "查看变更" })).toHaveCount(0);
  await expect(page.locator("[data-run-usage]")).toHaveCount(0);
});

test("Back past an archived task keeps the visible selection across Forward and reload", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");
  await expect(page).toHaveURL(/session=session-current/u);
  const current = page.locator('[data-session-id="session-current"]');
  const previous = page.locator('[data-session-id="session-previous"]');
  await previous.getByRole("button").first().click();
  await expect(previous).toHaveAttribute("data-session-selected", "true");
  await current.getByRole("button", { name: /任务操作/u }).click();
  await page.getByRole("menuitem", { name: /归档任务/u }).click();
  await expect(current).toHaveCount(0);
  for (const visit of [() => page.goBack(), () => page.goForward(), () => page.reload()]) {
    await visit();
    await expect(page).toHaveURL(/session=session-previous/u);
    await expect(previous).toHaveAttribute("data-session-selected", "true");
    await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  }
});

test("does not turn browser history restoration into a new focus claim", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await page.getByRole("button", { name: "新建任务", exact: true }).click();
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeFocused();
  await page.getByRole("button", {
    name: "审查 Artifact 分页边界 · 可审阅 · 8月15日",
    exact: true,
  }).click();
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");

  await page.goBack();
  await expect(page.getByRole("heading", { name: "想在 longo 中完成什么？" })).toBeVisible();
  await expect(page.getByRole("textbox", { name: "任务输入" })).not.toBeFocused();
});

test("does not lose a quick start while the new task draft slot hydrates", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");

  await page.getByRole("button", { name: "新建任务", exact: true }).click();
  const product = page.locator("main[data-product-state-ready='true']");
  const landing = page.getByRole("region", { name: "新任务" });
  await expect(product).toBeVisible();
  await landing.getByRole("button", { name: /理解代码/u }).click();

  const composer = landing.getByRole("textbox", { name: "任务输入" });
  await expect(composer).toContainText("解释这个项目的整体结构");
  await page.waitForTimeout(500);
  await expect(composer).toContainText("解释这个项目的整体结构");
});

test("switches the model for later runs without replacing the current task", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const profile = page.locator("[data-composer-model]");
  await expect(profile).toContainText("DeepSeek Flash");
  await expect(profile).not.toContainText("最高");
  await expect(profile).toHaveAccessibleName(
    "此任务后续运行使用 DeepSeek Flash · 高；已开始的运行保持不变",
  );
  await profile.click();
  await expect(page.locator("[data-model-cache-switch-note]"))
    .toContainText("当前任务的既有输入缓存可能无法复用");
  await page.getByRole("menuitem", { name: /模型：DeepSeek Flash/u }).click();
  const pro = page.getByRole("menuitemradio", { name: /DeepSeek V4 Pro/u });
  await expect(pro).toContainText(/\d+万 上下文 · 自动输入缓存/u);
  await expect(pro).toContainText("缓存命中");
  const pricing = pro.locator("[data-model-profile-pricing]");
  await expect(pricing).toContainText("/ 百万 tokens");
  expect(await pricing.evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);
  const legacyFlash = page.getByRole("menuitemradio", { name: /DeepSeek V4 Flash · 100万/u });
  await expect(legacyFlash).toBeVisible();
  await legacyFlash.click();
  await expect(profile).toContainText("DeepSeek V4 Flash · 高");
  await profile.click();
  await page.getByRole("menuitem", { name: /模型：DeepSeek V4 Flash/u }).click();
  await pro.click();
  await expect(page.getByRole("dialog", { name: "Longo Code 设置" })).toHaveCount(0);
  await expect(profile).toContainText("DeepSeek V4 Pro · 高");
  await expect(page.locator("[data-session-id='session-current']"))
    .toHaveAttribute("data-session-selected", "true");

  await page.getByRole("button", {
    name: "审查 Artifact 分页边界 · 可审阅 · 8月15日",
    exact: true,
  }).click();
  await page.getByRole("button", {
    name: "修复订单重试语义 · 检查未通过 · 8月15日",
    exact: true,
  }).click();
  await expect(profile).toContainText("DeepSeek V4 Pro · 高");
});

test("keeps model capabilities and pricing complete at the exact Desktop minimum", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 640 });
  await page.goto("/?fixture=delivery-ready");

  await page.locator("[data-composer-model]").click();
  await page.getByRole("menuitem", { name: /模型：DeepSeek Flash/u }).click();
  const models = page.getByRole("menu", { name: /模型：DeepSeek Flash/u });
  await expect(models).toBeVisible();

  const pricing = models.locator("[data-model-profile-pricing]");
  await expect(pricing).toHaveCount(3);
  for (const line of await pricing.all()) {
    await expect(line).toContainText("/ 百万 tokens");
    expect(await line.evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);
    const box = await line.boundingBox();
    expect(box).not.toBeNull();
    expect(box!.x).toBeGreaterThanOrEqual(0);
    expect(box!.x + box!.width).toBeLessThanOrEqual(960);
    expect(box!.y).toBeGreaterThanOrEqual(0);
    expect(box!.y + box!.height).toBeLessThanOrEqual(640);
  }
});

test("keeps collaboration mode, permissions and model controls available during an active run", async ({ page }) => {
  await page.goto("/?fixture=running");

  const collaborationMode = page.getByRole("combobox", { name: "选择工作方式" });
  const permissions = page.getByRole("combobox", { name: "选择任务权限" });
  const model = page.locator("[data-composer-model]");
  await expect(collaborationMode).toBeVisible();
  await expect(collaborationMode).toContainText("执行");
  await expect(permissions).toBeVisible();
  await expect(permissions).toContainText("请求批准");
  await expect(model).toBeVisible();
  await expect(model).toContainText("DeepSeek Flash");

  await permissions.click();
  await expect(page.getByRole("option", { name: /请求批准/u })).toBeVisible();
  await expect(page.getByRole("option", { name: /帮我批准/u })).toBeVisible();
  await expect(page.getByRole("option", { name: /完全访问权限/u })).toBeVisible();
  await page.getByRole("option", { name: /帮我批准/u }).click();
  await expect(permissions).toContainText("帮我批准");
  await collaborationMode.click();
  await page.getByRole("option", { name: /规划/u }).click();
  await expect(collaborationMode).toContainText("规划");
  await expect(page.locator("[data-composer-action='stop']")).toBeVisible();
});

test("keeps Browser settings non-blocking while Java-owned work is active", async ({ page }) => {
  await page.goto("/?fixture=running");

  await page.getByRole("button", { name: "设置", exact: true }).click();
  const settings = page.getByRole("dialog", { name: "Longo Code 设置" });
  await expect(settings.getByText(/密钥由本机管理，不会回传到浏览器/u)).toBeVisible();
  await expect(settings.getByRole("button", { name: "检查连接" })).toBeDisabled();
  await expect(settings.locator("[data-provider-check-blocked]"))
    .toHaveText("当前任务使用现有连接；完成或停止后可以重新检查。");
  await expect(settings.getByText(/完成或停止该任务/u)).toHaveCount(0);
  await expect(settings.getByRole("button", { name: /保存/u })).toHaveCount(0);
  await settings.getByRole("button", { name: "关闭对话框" }).click();
  await expect(page.locator("[data-composer-action='stop']")).toBeVisible();
});

test("searches the bounded Java task summaries without a dead protocol action", async ({ page }) => {
  await page.goto("/");
  const work = page.getByRole("complementary", { name: "工作与项目" });
  await page.getByRole("button", { name: "命令中心" }).click();
  const center = page.getByRole("dialog", { name: "命令中心" });
  const search = center.getByRole("combobox");
  await expect(search).toBeFocused();
  await search.fill("Artifact");
  await expect(center.getByRole("option", { name: "审查 Artifact 分页边界" })).toBeVisible();
  await search.press("Escape");
  await expect(center).toHaveCount(0);
  await expect(work.getByText("修复订单重试语义", { exact: true })).toBeVisible();
});

test("renames a task through the accessible action menu in both product languages", async ({ page }) => {
  await page.goto("/");

  const actions = page.getByRole("button", { name: "“修复订单重试语义”的任务操作" });
  await actions.focus();
  await page.keyboard.press("Enter");
  await page.getByRole("menuitem", { name: "重命名" }).click();

  let dialog = page.getByRole("dialog", { name: "重命名任务" });
  const input = dialog.getByRole("textbox", { name: "任务名称" });
  await expect(input).toBeFocused();
  await expect(input).toHaveValue("修复订单重试语义");
  await input.fill("修复订单重试与验证");
  await dialog.getByRole("button", { name: "保存名称" }).click();
  await expect(page.locator("header").getByText("修复订单重试与验证", { exact: true })).toBeVisible();
  await expect(dialog).toHaveCount(0);

  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("dialog", { name: "Longo Code 设置" })
    .getByRole("button", { name: "外观" }).click();
  await page.getByRole("dialog", { name: "Longo Code 设置" })
    .getByRole("group", { name: "语言" }).getByRole("radio", { name: "English" }).click();
  await page.getByRole("dialog", { name: "Longo Code settings" })
    .getByRole("button", { name: "Close dialog" }).click();

  await page.getByRole("button", { name: "Task actions for “修复订单重试与验证”" }).click();
  await page.getByRole("menuitem", { name: "Rename" }).click();
  dialog = page.getByRole("dialog", { name: "Rename task" });
  await expect(dialog.getByRole("textbox", { name: "Task name" }))
    .toHaveValue("修复订单重试与验证");
  await expect(dialog.getByText("Choose a name that makes this work easy to find again. It stays on this device.", { exact: true }))
    .toBeVisible();
  const accessibility = await new AxeBuilder({ page }).include("[role=dialog]").analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);
});

test("branches a completed task without mutating or replacing the source task", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] fork-session:")) intents.push(message.text());
  });
  await page.goto("/?fixture=changes-ready");

  await expect(page.getByRole("complementary", { name: "工作与项目" }))
    .not.toHaveAttribute("aria-busy", "true");
  const tasks = page.locator("[data-session-id]");
  const originalCount = await tasks.count();
  const originalSelectedId = await page.locator("[data-session-selected=true]")
    .getAttribute("data-session-id");
  await page.getByRole("button", { name: "“修复订单重试语义”的任务操作" }).click();
  await page.getByRole("menuitem", { name: /创建任务分支/u }).click();

  await expect(tasks).toHaveCount(originalCount + 1);
  await expect.poll(() => intents.length).toBe(1);
  const selectedId = await page.locator("[data-session-selected=true]")
    .getAttribute("data-session-id");
  expect(selectedId).not.toBe(originalSelectedId);
  await expect(page.locator("[data-session-selected=true]")).not.toContainText("任务分支");
  await expect(page.locator("[data-session-selected=true]"))
    .toHaveAttribute("data-session-forked-from", originalSelectedId ?? "");
  await expect(page.locator("[data-session-selected=true] [data-session-phase-label]")).toHaveText("检查未通过");
  expect(intents[0]).toContain(`fork-session:${originalSelectedId}:session_`);
  await expect(page.getByRole("heading", { name: "修复订单重试语义" })).toBeVisible();

  const branchRow = page.locator(`[data-session-id="${selectedId}"]`);
  await branchRow.getByRole("button", { name: "“修复订单重试语义”的任务操作" }).click();
  await page.getByRole("menuitem", { name: /打开来源任务/u }).click();
  await expect(page.locator(`[data-session-id="${originalSelectedId}"]`))
    .toHaveAttribute("data-session-selected", "true");
  await expect(tasks).toHaveCount(originalCount + 1);
});

test("archives and restores a completed task without deleting its history", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] archive-session:")
      || message.text().startsWith("[fixture] restore-session:")) intents.push(message.text());
  });
  await page.goto("/?fixture=delivery-ready");
  const taskTitle = "修复订单重试语义";

  await page.getByRole("button", { name: `“${taskTitle}”的任务操作` }).click();
  await page.getByRole("menuitem", { name: /归档任务/u }).click();
  await expect.poll(() => intents).toContain("[fixture] archive-session:session-current");
  await expect(page.getByText(taskTitle, { exact: true })).toHaveCount(0);

  await page.getByRole("button", { name: "查看已归档任务" }).click();
  await expect(page.getByText(taskTitle, { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "搜索任务" }).click();
  await page.getByRole("textbox", { name: "搜索任务" }).fill("订单重试");
  const archivedResult = page.getByRole("option", { name: new RegExp(taskTitle, "u") });
  await expect(archivedResult).toContainText("恢复并打开");
  await archivedResult.click();
  await expect.poll(() => intents).toContain("[fixture] restore-session:session-current");
  await expect(page.getByRole("textbox", { name: "搜索任务" })).toHaveCount(0);
  await expect(page.locator('[data-session-id="session-current"]'))
    .toHaveAttribute("data-session-selected", "true");
  await expect(page.getByRole("heading", { name: taskTitle })).toBeVisible();
});

test("restores and opens an archived task directly from the task list", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] archive-session:")
      || message.text().startsWith("[fixture] restore-session:")) intents.push(message.text());
  });
  await page.goto("/?fixture=delivery-ready");
  const taskTitle = "修复订单重试语义";

  await page.getByRole("button", { name: `“${taskTitle}”的任务操作` }).click();
  await page.getByRole("menuitem", { name: /归档任务/u }).click();
  await expect.poll(() => intents).toContain("[fixture] archive-session:session-current");

  await page.getByRole("button", { name: "查看已归档任务" }).click();
  const archivedTask = page.locator('[data-session-id="session-current"]');
  await expect(archivedTask).toContainText(taskTitle);
  await expect(archivedTask.getByRole("button", { name: /恢复并打开/u })).toBeEnabled();
  await archivedTask.getByRole("button", { name: /恢复并打开/u }).click();

  await expect.poll(() => intents).toContain("[fixture] restore-session:session-current");
  await expect(page.locator('[data-session-id="session-current"]'))
    .toHaveAttribute("data-session-selected", "true");
  await expect(page.getByRole("heading", { name: taskTitle })).toBeVisible();
});

test("deletes a settled task only after confirmation and selects a retained fallback", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] delete-session:")) intents.push(message.text());
  });
  await page.goto("/?fixture=delivery-ready");
  const tasks = page.locator("[data-session-id]");
  await expect(tasks).toHaveCount(3);
  const originalCount = await tasks.count();

  await page.getByRole("button", { name: "“修复订单重试语义”的任务操作" }).click();
  await page.getByRole("menuitem", { name: /删除任务/u }).click();
  const dialog = page.getByRole("dialog", { name: "删除“修复订单重试语义”？" });
  await expect(dialog).toContainText("此操作不可撤销。任务对话和运行记录将永久删除，但不会还原项目中的代码改动。");
  await expect(dialog).not.toContainText("专属工作区");
  expect(intents).toEqual([]);
  await dialog.getByRole("button", { name: "取消", exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await expect(tasks).toHaveCount(originalCount);
  expect(intents).toEqual([]);

  await page.getByRole("button", { name: "“修复订单重试语义”的任务操作" }).click();
  await page.getByRole("menuitem", { name: /删除任务/u }).click();
  await expect(dialog).toBeVisible();
  await dialog.getByRole("button", { name: "永久删除" }).click();

  await expect.poll(() => intents).toContain("[fixture] delete-session:session-current");
  await expect(dialog).toHaveCount(0);
  await expect(tasks).toHaveCount(originalCount - 1);
  await expect(page.locator('[data-session-id="session-current"]')).toHaveCount(0);
  await expect(page.locator("[data-session-selected=true]")).not.toHaveAttribute("data-session-id", "session-current");
  await expect(page.getByRole("heading", { name: "修复订单重试语义" })).toHaveCount(0);
});

test("switches the whole product shell between Chinese and English without replaying state", async ({ page }) => {
  const englishCatalogRequests: string[] = [];
  page.on("request", (request) => {
    if (new URL(request.url()).pathname.endsWith("/product-messages-en.ts")) {
      englishCatalogRequests.push(request.url());
    }
  });
  await page.goto("/?fixture=empty");
  expect(englishCatalogRequests).toEqual([]);
  await page.getByRole("button", { name: "设置", exact: true }).click();

  let dialog = page.getByRole("dialog", { name: "Longo Code 设置" });
  await dialog.getByRole("button", { name: "外观" }).click();
  await expect.poll(() => englishCatalogRequests.length).toBe(1);
  await page.evaluate(() => {
    const observed = window as typeof window & {
      __longoMixedLocale?: boolean;
      __longoLocaleObserver?: MutationObserver;
    };
    const inspect = () => {
      const text = document.body.textContent ?? "";
      observed.__longoMixedLocale ||= document.documentElement.lang === "zh-CN"
        ? text.includes("Appearance") || text.includes("Send")
        : text.includes("外观") || text.includes("发送");
    };
    observed.__longoMixedLocale = false;
    observed.__longoLocaleObserver = new MutationObserver(inspect);
    observed.__longoLocaleObserver.observe(document.documentElement, {
      attributes: true,
      childList: true,
      subtree: true,
    });
    inspect();
  });
  await dialog.getByRole("group", { name: "语言" }).getByRole("radio", { name: "English" }).click();

  dialog = page.getByRole("dialog", { name: "Longo Code settings" });
  await expect(dialog.getByRole("heading", { name: "Appearance" })).toBeVisible();
  await expect.poll(() => englishCatalogRequests.length).toBe(1);
  await dialog.getByRole("button", { name: "Close dialog" }).click();
  await expect(page.getByRole("complementary", { name: "Work and projects" })).toBeVisible();
  await expect(page.getByRole("region", { name: "New task" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "Review and delivery" })).toHaveCount(0);
  await expect(page.getByText("Default", { exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Project", exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Send" })).toBeVisible();
  await expect(page.locator("html")).toHaveAttribute("lang", "en-US");
  expect(await page.evaluate(() => {
    const observed = window as typeof window & {
      __longoMixedLocale?: boolean;
      __longoLocaleObserver?: MutationObserver;
    };
    observed.__longoLocaleObserver?.disconnect();
    return observed.__longoMixedLocale;
  })).toBe(false);

  await page.getByRole("button", { name: "Settings" }).click();
  dialog = page.getByRole("dialog", { name: "Longo Code settings" });
  await dialog.getByRole("button", { name: "Appearance" }).click();
  await dialog.getByRole("group", { name: "Language" }).getByRole("radio", { name: "简体中文" }).click();
  await page.getByRole("dialog", { name: "Longo Code 设置" })
    .getByRole("button", { name: "关闭对话框" }).click();
  await expect(page.getByRole("complementary", { name: "工作与项目" })).toBeVisible();
  await expect(page.getByRole("region", { name: "新任务" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "项目", exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "发送" })).toBeVisible();
  await expect(page.locator("html")).toHaveAttribute("lang", "zh-CN");
});

test("loads the English catalog before the first English product frame", async ({ browser }, testInfo) => {
  const baseURL = testInfo.project.use.baseURL;
  if (typeof baseURL !== "string") throw new Error("Playwright baseURL is unavailable");
  const context = await browser.newContext({ baseURL, locale: "en-US" });
  const page = await context.newPage();
  const englishCatalogRequests: string[] = [];
  page.on("request", (request) => {
    if (new URL(request.url()).pathname.endsWith("/product-messages-en.ts")) {
      englishCatalogRequests.push(request.url());
    }
  });

  try {
    await page.goto("/?fixture=empty");
    await expect(page.getByRole("region", { name: "New task" })).toBeVisible();
    await expect(page.getByRole("button", { name: "Send" })).toBeVisible();
    await expect(page.locator("html")).toHaveAttribute("lang", "en-US");
    expect(englishCatalogRequests).toHaveLength(1);
    await expect(page.getByRole("region", { name: "新任务" })).toHaveCount(0);
  } finally {
    await context.close();
  }
});

test("keeps an unsaved Desktop model and credential draft through a live language switch", async ({ page }) => {
  await page.addInitScript(() => {
    const accepted = <T,>(value: T) => Promise.resolve({ supported: true as const, value });
    const noopSubscription = () => () => undefined;
    Object.defineProperty(window, "longoDesktop", { value: {
      host: "desktop",
      selectWorkspace: () => accepted(null),
      listRecentWorkspaces: () => accepted([]),
      openWorkspace: (path: string) => accepted(path),
      revealWorkspace: () => accepted(undefined),
      revealFile: () => accepted(undefined),
      openInExternalEditor: () => accepted(undefined),
      openExternalUrl: () => accepted(undefined),
      showNotification: () => accepted(undefined),
      setBadge: () => accepted(undefined),
      setWindowTitle: () => accepted(undefined),
      setProductLocale: () => accepted(undefined),
      onMenuCommand: noopSubscription,
      onNotificationActivated: noopSubscription,
      onWorkspaceTransition: noopSubscription,
      getPlatform: () => accepted("darwin"),
      getAppVersion: () => accepted("fixture"),
      checkUpdate: () => accepted({ available: false, version: "fixture" }),
      restartProduct: () => accepted(undefined),
      restartToUpdate: () => accepted(undefined),
      getProductConfiguration: () => accepted({
        provider: "deepseek",
        model: "deepseek-v4-pro",
        reasoningEffort: "max",
        credentialConfigured: true,
      }),
      listProductProviderConnections: () => accepted([{
        provider: "deepseek",
        credentialConfigured: true,
        credentialSource: "system",
      }]),
      listProductProviderModels: () => accepted({
        provider: "deepseek",
        models: ["deepseek-v4-pro", "deepseek-v4-flash"],
        source: "builtin",
        fetchedAt: "",
        stale: false,
        warning: "",
      }),
      checkProductConfiguration: (input: { provider: string; model: string }) => accepted({
        provider: input.provider,
        model: input.model,
        status: "READY",
        checkedAt: "2026-08-30T04:00:00Z",
      }),
      saveProductConfiguration: () => Promise.reject(new Error("secure store temporarily unavailable")),
      removeProductCredential: () => accepted(undefined),
    }});
  });
  await page.goto("/?fixture=empty");
  await page.getByRole("button", { name: "设置", exact: true }).click();

  let dialog = page.getByRole("dialog", { name: "Longo Code 设置" });
  await expect(dialog.locator("[data-configuration-status]")).toHaveAttribute(
    "data-configuration-status",
    "success",
  );
  await dialog.getByRole("group", { name: "新任务默认模型" })
    .getByText("DeepSeek V4 Flash", { exact: true }).click();
  await dialog.getByRole("radio", { name: "高", exact: true }).click();
  await dialog.getByLabel(/替换 API 密钥/u).fill("sk-local-unsaved-draft");
  await dialog.getByRole("button", { name: "外观" }).click();
  await dialog.getByRole("group", { name: "语言" }).getByRole("radio", { name: "English" }).click();

  dialog = page.getByRole("dialog", { name: "Longo Code settings" });
  await dialog.getByRole("button", { name: "Models and credentials" }).click();
  await expect(dialog.getByRole("radio", { name: /DeepSeek V4 Flash/u })).toBeChecked();
  await expect(dialog.getByRole("radio", { name: "High", exact: true })).toBeChecked();
  await expect(dialog.getByLabel(/Replace API key/u)).toHaveValue("sk-local-unsaved-draft");
  await dialog.getByRole("button", { name: "Save and reconnect" }).click();
  await expect(dialog.getByText("Secure configuration did not complete. Try again.")).toBeVisible();
  await expect(dialog.getByLabel(/Replace API key/u)).toHaveValue("sk-local-unsaved-draft");
  await expect(dialog.getByRole("button", { name: "Save and reconnect" })).toBeEnabled();
});

test("keeps workspace preferences global while task drafts remain task-scoped", async ({ page }) => {
  await page.goto("/?fixture=delivery-ready");
  await page.getByRole("button", { name: "设置", exact: true }).click();
  let dialog = page.getByRole("dialog", { name: "Longo Code 设置" });
  await dialog.getByRole("button", { name: "外观" }).click();
  await dialog.getByRole("group", { name: "语言" })
    .getByRole("radio", { name: "English" }).click();
  dialog = page.getByRole("dialog", { name: "Longo Code settings" });
  await dialog.getByRole("group", { name: "Theme" })
    .getByRole("radio", { name: "Dark" }).click();
  await dialog.getByRole("button", { name: "Close dialog" }).click();
  await page.evaluate(() => {
    const target = window as typeof window & { __productLanguageChanges?: string[] };
    target.__productLanguageChanges = [document.documentElement.lang];
    new MutationObserver(() => target.__productLanguageChanges?.push(document.documentElement.lang))
      .observe(document.documentElement, { attributes: true, attributeFilter: ["lang"] });
  });

  await page.getByRole("button", {
    name: "审查 Artifact 分页边界 · Ready to review · Aug 15",
    exact: true,
  }).click();

  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page.locator("html")).toHaveAttribute("lang", "en-US");
  await expect(page.locator("html")).toHaveAttribute("data-theme", "dark");
  await expect(page.getByRole("region", { name: "Task composer" })).toBeVisible();
  await expect(page.getByText("Ready to review", { exact: true }).first()).toBeVisible();
  await expect(page.getByText("方案待审", { exact: true })).toHaveCount(0);
  expect(await page.evaluate(() => (
    window as typeof window & { __productLanguageChanges?: string[] }
  ).__productLanguageChanges)).toEqual(["en-US"]);
});

test("opens the command palette from the composer and executes a state-aware workbench command", async ({ page }) => {
  const routedActions: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] select-session:")) routedActions.push(message.text());
  });
  await page.goto("/");
  await page.getByRole("textbox", { name: "任务输入" }).focus();
  await page.keyboard.press("ControlOrMeta+K");

  const palette = page.getByRole("dialog", { name: "命令中心" });
  await expect(palette).toBeVisible();
  const search = palette.getByRole("combobox");
  await expect(search).toBeFocused();
  const accessibility = await new AxeBuilder({ page }).include('[role="dialog"]').analyze();
  expect(accessibility.violations.filter((violation) =>
    violation.impact === "serious" || violation.impact === "critical")).toEqual([]);
  await search.fill("打开变更审查");
  await expect(palette.getByRole("option", { name: /打开变更审查/u })).toBeVisible();
  await search.press("Enter");

  await expect(palette).toHaveCount(0);
  await expect(page.getByRole("button", { name: "返回审查总览" })).toBeVisible();
  await page.getByRole("button", { name: "返回审查总览" }).click();
  const overview = page.getByRole("region", { name: "审查与交付" });
  await expect(overview).toBeVisible();
  await overview.getByRole("button", { name: "返回任务" }).click();
  await page.keyboard.press("ControlOrMeta+K");
  const taskPalette = page.getByRole("dialog", { name: "命令中心" });
  await taskPalette.getByRole("combobox").fill("切换到下一个任务");
  await taskPalette.getByRole("combobox").press("Enter");
  await expect.poll(() => routedActions).toContain("[fixture] select-session:session-previous");
});

test("uses one command center to switch authoritative tasks and attach workspace files", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await page.getByRole("button", { name: "命令中心", exact: true }).click();
  let center = page.getByRole("dialog", { name: "命令中心" });
  await expect(center.getByText("最近任务", { exact: true })).toBeVisible();
  await center.getByRole("combobox").fill("远端发布");
  await center.getByRole("option", { name: "核对远端发布结果" }).click();
  await expect(page.locator("h1")).toHaveText("核对远端发布结果");

  await page.getByRole("button", { name: "命令中心", exact: true }).click();
  center = page.getByRole("dialog", { name: "命令中心" });
  await center.getByRole("combobox").fill("@OrderService");
  await expect(center.getByText("文件", { exact: true })).toBeVisible();
  await center.getByRole("option", { name: "OrderService.java" }).click();
  await expect(page.getByRole("textbox", { name: "任务输入" }))
    .toContainText("@OrderService.java");
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeFocused();
});

test("switches and reloads the selected task together with its authoritative product projection", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");
  await expect(page).toHaveURL(/session=session-current/u);

  const project = page.getByRole("button", { name: "收起 longo 的任务" });
  await expect(project).toHaveAttribute("aria-expanded", "true");
  await project.click();
  const collapsedProject = page.getByRole("button", { name: "展开 longo 的任务" });
  await expect(collapsedProject).toHaveAttribute("aria-expanded", "false");
  await expect(page.getByRole("heading", { name: "任务 · 3" })).toHaveCount(0);
  await collapsedProject.click();
  await expect(page.getByRole("button", { name: "收起 longo 的任务" }))
    .toHaveAttribute("aria-expanded", "true");

  await page.getByRole("button", {
    name: "审查 Artifact 分页边界 · 可审阅 · 8月15日",
    exact: true,
  }).click();
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page).toHaveURL(/session=session-previous/u);
  await expect(page.getByRole("button", { name: "切换任务" })).toContainText("longo · main");
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("审查 Artifact 分页边界");
  await expect(page.locator('[data-context-status="default"]'))
    .toContainText("检查已通过，变更可以审查");
  await expect(page.getByRole("button", {
    name: "此任务后续运行使用 DeepSeek V4 Pro · 高；已开始的运行保持不变",
    exact: true,
  })).toBeVisible();
  await expect(page.getByText("最新改动尚未验证", { exact: true })).toHaveCount(0);

  await page.getByRole("button", {
    name: "核对远端发布结果 · 结果待确认 · 8月15日",
    exact: true,
  }).click();
  await expect(page.locator("h1")).toHaveText("核对远端发布结果");
  await expect(page).toHaveURL(/session=session-unknown/u);
  await expect(page.getByRole("button", { name: "切换任务" })).toContainText("longo · release/0.1");
  await expect(page.locator('[data-context-status="unknown"]'))
    .toContainText("结果待确认，不会自动重试");
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("核对远端发布结果");

  await page.getByRole("button", { name: "查看任务结果" }).click();
  const unknownReview = page.getByRole("region", { name: "审查与交付" });
  await expect(unknownReview).toContainText("longo · release/0.1");
  await expect(unknownReview).not.toContainText("fix/order-retry");
  await unknownReview.getByRole("button", { name: "返回任务" }).click();

  await page.goBack();
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("审查 Artifact 分页边界");
  await expect(page.locator('[data-context-status="default"]'))
    .toContainText("检查已通过，变更可以审查");

  // The URL contains only an opaque navigation hint. A fresh Renderer must
  // hydrate the exact task through the Java-shaped projection fixture rather
  // than reconstructing Session state from browser storage.
  await page.reload();
  await expect(page).toHaveURL(/session=session-previous/u);
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("审查 Artifact 分页边界");
  await expect(page.locator('[data-context-status="default"]'))
    .toContainText("检查已通过，变更可以审查");
});

test("keeps the projected project catalog visible in the Browser Host without inventing workspace authority", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const activeTasks = page.locator("[data-session-id]");
  await expect(activeTasks.nth(0).locator("[data-session-phase-label]")).toBeVisible();
  await expect(activeTasks.nth(0)).toContainText("检查未通过");
  await expect(activeTasks.nth(1)).toContainText("可审阅");
  await expect(activeTasks.nth(2)).toContainText("结果待确认");

  const inactiveProject = page.getByRole("button", { name: /compileflow\s*仅桌面版/u });
  await expect(inactiveProject).toBeVisible();
  await page.getByRole("button", { name: "展开 compileflow 的任务" }).click();
  const inactiveTask = page.getByText("审查 Durable 恢复边界").locator("xpath=ancestor::*[@data-project-session-id]");
  await expect(inactiveTask).toBeVisible();
  await expect(inactiveTask).toHaveAttribute("aria-disabled", "true");
  await expect(inactiveTask).not.toHaveRole("button");
  await expect(inactiveTask).toContainText("已回答");
  await expect(inactiveTask.locator('[data-project-session-status="completed"]')).toBeVisible();
  await expect(inactiveProject).toContainText("仅桌面版");
  await expect(page.getByText("浏览器入口仅连接当前项目；请在桌面版中切换到这个项目。"))
    .toBeVisible();
});

test("switches tasks with desktop shortcuts while Composer keeps focus", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  const composer = page.getByRole("textbox", { name: "任务输入" });
  await composer.click();
  await page.keyboard.press("Meta+]");
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("审查 Artifact 分页边界");
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeFocused();

  await page.keyboard.press("Meta+[");
  await expect(page.locator("h1")).toHaveText("修复订单重试语义");
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("修复订单重试语义");
  const restoredComposer = page.getByRole("textbox", { name: "任务输入" });
  await expect(restoredComposer).toBeFocused();
  await page.keyboard.type("继续核对");
  await expect(restoredComposer).toContainText("继续核对");
});

test("opens the global task switcher from the current task header", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");

  await page.getByRole("button", { name: "切换任务" }).click();
  const center = page.getByRole("dialog", { name: "命令中心" });
  const search = center.getByRole("combobox");
  await expect(search).toBeVisible();
  await expect(search).toBeFocused();
  await search.fill("远端发布");
  await center.getByRole("option", { name: "核对远端发布结果" }).click();
  await expect(page.locator("h1")).toHaveText("核对远端发布结果");
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("核对远端发布结果");
});

test("keeps task and Run shortcuts from crossing a modal boundary", async ({ page }) => {
  const routedActions: string[] = [];
  page.on("console", (message) => routedActions.push(message.text()));
  await page.goto("/?fixture=running");

  await page.getByRole("button", { name: "设置", exact: true }).click();
  const settings = page.getByRole("dialog", { name: "Longo Code 设置" });
  await expect(settings).toBeVisible();
  await settings.getByRole("button", { name: "外观" }).focus();
  await page.keyboard.press("Meta+]");
  await expect(page.locator("h1")).toHaveText("修复订单重试语义");
  await expect(settings).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(settings).toHaveCount(0);
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();
  expect(routedActions.some((message) => message.includes("cancel"))).toBe(false);
});

test("renames and archives tasks without losing the active Run identity", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] archive-session:")) intents.push(message.text());
  });
  await page.goto("/?fixture=running");

  await page.getByRole("button", {
    name: "审查 Artifact 分页边界 · 可审阅 · 8月15日",
    exact: true,
  }).click();
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page.getByText("“修复订单重试语义”仍在运行；你可以先为当前任务准备输入。"))
    .toBeVisible();
  await expect(page.getByRole("button", { name: "发送" })).toHaveCount(0);
  await page.getByRole("button", { name: "“审查 Artifact 分页边界”的任务操作" }).click();
  await page.getByRole("menuitem", { name: "重命名" }).click();
  let rename = page.getByRole("dialog", { name: "重命名任务" });
  await rename.getByRole("textbox", { name: "任务名称" }).fill("审查 Artifact 分页与运行详情");
  await rename.getByRole("button", { name: "保存名称" }).click();
  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页与运行详情");
  await expect(page.getByText("“修复订单重试语义”仍在运行；你可以先为当前任务准备输入。"))
    .toBeVisible();

  await page.getByRole("button", { name: "“审查 Artifact 分页与运行详情”的任务操作" }).click();
  await expect(page.getByRole("menuitem", { name: /归档任务/u })).not.toHaveAttribute("data-disabled");
  await page.getByRole("menuitem", { name: /归档任务/u }).click();
  await expect.poll(() => intents.length).toBe(1);

  await expect(page.locator("h1")).toHaveText("修复订单重试语义");
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();
  await expect(page.getByText("审查 Artifact 分页边界", { exact: true })).toHaveCount(0);
  await page.getByRole("button", { name: "“修复订单重试语义”的任务操作" }).click();
  await expect(page.getByRole("menuitem", { name: /归档任务/u })).toHaveAttribute("data-disabled");
  await page.getByRole("menuitem", { name: "重命名" }).click();
  rename = page.getByRole("dialog", { name: "重命名任务" });
  await rename.getByRole("textbox", { name: "任务名称" }).fill("修复订单重试与落盘");
  await rename.getByRole("button", { name: "保存名称" }).click();
  await expect(page.locator("h1")).toHaveText("修复订单重试与落盘");
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();
  await expect(page.locator("[data-session-selected='true']"))
    .toContainText("修复订单重试与落盘");
});

test("branches completed work while a local-workspace Run remains active", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] fork-session:")) intents.push(message.text());
  });
  await page.goto("/?fixture=running");

  await page.getByRole("button", { name: "“审查 Artifact 分页边界”的任务操作" }).click();
  const fork = page.getByRole("menuitem", { name: /创建任务分支/u });
  await expect(fork).not.toHaveAttribute("data-disabled");
  await fork.click();
  await expect.poll(() => intents.length).toBe(1);

  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page.locator("[data-session-selected='true']")).not.toContainText("任务分支");
  await expect(page.getByText("“修复订单重试语义”仍在运行；你可以先为当前任务准备输入。"))
    .toBeVisible();
  await expect(page.getByRole("button", { name: "发送" })).toHaveCount(0);

  await page.getByRole("button", { name: "“修复订单重试语义”的任务操作" }).click();
  await expect(page.getByRole("menuitem", { name: /创建任务分支/u })).toHaveAttribute("data-disabled");
  await page.keyboard.press("Escape");
  await page.getByRole("button", {
    name: "修复订单重试语义 · 正在处理 · 8月15日",
    exact: true,
  }).click();
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();
});

test("keeps a background task approval globally reachable while another task is inspected", async ({ page }) => {
  await page.goto("/");
  await page.getByRole("button", {
    name: "审查 Artifact 分页边界 · 可审阅 · 8月15日",
    exact: true,
  }).click();

  await expect(page.locator("h1")).toHaveText("审查 Artifact 分页边界");
  await expect(page.getByText("“修复订单重试语义”正在等待你的批准。"))
    .toBeVisible();
  await expect(page.getByRole("region", { name: "待处理交互" })).toHaveCount(0);
  await page.getByRole("button", { name: "打开该任务" }).click();
  await expect(page.locator("h1")).toHaveText("修复订单重试语义");
  const interaction = page.getByRole("region", { name: "待处理交互" });
  await expect(interaction.getByText("$ rm -rf target/generated", { exact: true })).toBeVisible();
  await expect(interaction.getByRole("button", { name: "仅允许本次" })).toBeVisible();
});

test("keeps a blocking approval reachable while deep Review is open", async ({ page }) => {
  await page.goto("/?fixture=approval");
  await expect(page.locator("main[data-product-state-ready='true']")).toBeVisible();

  await page.keyboard.press("Meta+Shift+R");
  await expect(page.getByRole("region", { name: "变更审查" })).toBeVisible();
  const interaction = page.getByRole("region", { name: "待处理交互" });
  await expect(interaction.getByText("$ rm -rf target/generated", { exact: true })).toBeVisible();
  await expect(interaction.getByRole("button", { name: "仅允许本次" })).toBeVisible();
});

test("settles file approval as ordinary work without leaking its raw call into the Timeline", async ({ page }) => {
  await page.goto("/?fixture=approval-settled");

  const timeline = page.getByRole("log", { name: "助手工作记录" });
  await expect(timeline.getByText("修改文件", { exact: true })).toBeVisible();
  await expect(timeline.getByText("2 个文件", { exact: true })).toBeVisible();
  await expect(timeline.getByText("src/main/java/OrderService.java", { exact: true })).toBeVisible();
  await expect(timeline.getByText("查看授权记录", { exact: true })).toHaveCount(0);
  await expect(timeline.getByText(/apply_patch|SHA-256|SECRET_FULL_FILE_CONTENT/u)).toHaveCount(0);
});

test("keeps a blocking question reachable while deep Review is open", async ({ page }) => {
  await page.goto("/?fixture=question");
  await expect(page.locator("main[data-product-state-ready='true']")).toBeVisible();

  await page.keyboard.press("Meta+Shift+R");
  await expect(page.getByRole("region", { name: "变更审查" })).toBeVisible();
  const interaction = page.getByRole("region", { name: "待回答问题" });
  await expect(interaction.getByText("这次修复应该保持现有重试次数，还是同时调整为最多 5 次？", { exact: true }))
    .toBeVisible();
  await expect(interaction.getByRole("button", { name: "回答并继续" })).toBeVisible();
});

test("preserves a new task draft while the local workspace is busy", async ({ page }) => {
  await page.goto("/?fixture=running");
  await page.getByRole("button", { name: "新建任务" }).click();

  await expect(page.getByRole("region", { name: "新任务" })).toBeVisible();
  await expect(page.getByText("“修复订单重试语义”仍在运行；你可以先为当前任务准备输入。"))
    .toBeVisible();
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill("检查支付服务中的同类重试逻辑");
  await expect(editor).toHaveText("检查支付服务中的同类重试逻辑");
  await expect(page.getByRole("button", { name: "发送" })).toHaveCount(0);

  await page.getByRole("button", { name: "打开该任务" }).click();
  await expect(page.locator("h1")).toHaveText("修复订单重试语义");
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();

  // A task switch is a persistence boundary: the unsent draft must survive
  // even when navigation happens before the normal debounce fires.
  await page.getByRole("button", { name: "新建任务" }).click();
  await expect(page.getByRole("textbox", { name: "任务输入" }))
    .toHaveText("检查支付服务中的同类重试逻辑");
  await expect(page.getByRole("button", { name: "发送" })).toHaveCount(0);
});

test("recovers the latest structured Composer edit across an immediate Renderer reload", async ({ page }) => {
  await page.goto("/?fixture=changes-ready");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill("保住尚未被 Java 异步确认的最后一次编辑");

  // Reload immediately, before the normal 350ms durable Product State writer.
  // The page-lifetime recovery log must bridge only this acknowledgement gap.
  await page.reload();

  await expect(page.getByRole("textbox", { name: "任务输入" }))
    .toContainText("保住尚未被 Java 异步确认的最后一次编辑");
});

test("localizes populated projection states without leaking internal tool names", async ({ page }) => {
  await page.goto("/");
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("dialog", { name: "Longo Code 设置" })
    .getByRole("button", { name: "外观" }).click();
  await page.getByRole("dialog", { name: "Longo Code 设置" })
    .getByRole("group", { name: "语言" }).getByRole("radio", { name: "English" }).click();
  await page.getByRole("dialog", { name: "Longo Code settings" })
    .getByRole("button", { name: "Close dialog" }).click();

  await expect(page.getByText(/OrderService\.java.*2 reads · 1 search$/u)).toBeVisible();
  await page.getByRole("button", { name: /Explored codebase/u }).click();
  await expect(page.getByText("Read OrderService.java", { exact: true })).toBeVisible();
  await expect(page.getByText("lines 118–206", { exact: true })).toBeVisible();
  await expect(page.getByText("Search retry", { exact: true })).toBeVisible();
  await expect(page.getByText("11 matches · 7 files", { exact: true })).toBeVisible();
  const approval = page.getByRole("region", { name: "Pending interaction" });
  await expect(approval.getByText("Agent wants to run a command", { exact: true })).toBeVisible();
  await expect(approval.locator("[data-approval-effect]")).toContainText("Project file change · Local command");
  const rawToolIdentity = approval.getByText("run_command", { exact: true });
  await expect(rawToolIdentity).toBeHidden();
  await approval.getByText("View command and safety details", { exact: true }).click();
  await expect(rawToolIdentity).toBeVisible();
  await approval.getByRole("button", { name: "View reusable access options" }).click();
  await expect(page.getByRole("menuitem", { name: /Remember this command for this app run/u }))
    .toContainText("expires when the app exits");
  await expect(page.getByRole("menuitem", { name: /Remember this command for this project/u }))
    .toContainText("can be revoked in Settings");
  await page.keyboard.press("Escape");

  const review = await openReviewPanel(page, "en");
  await expect(review.locator("[data-review-attention]")).toContainText("Checks cover an older project state");
  await review.getByRole("tab", { name: "Checks · Verification needed" }).click();
  const verification = review.getByRole("tabpanel", { name: "Checks · Verification needed" });
  await expect(verification).toContainText("Prepare to commit");
  await expect(verification).toContainText("Files changed after the last check");
  await expect(verification).toContainText("Check runner · Maven");
  await expect(verification).not.toContainText("Relation");
  await expect(verification).not.toContainText("Scope");
  await expect(verification).not.toContainText("Evidence");
  await expect(verification).toContainText("./mvnw -Dtest=OrderServiceTest test");
  await review.getByRole("tab", { name: "Details", exact: true }).click();
  await expect(review.getByText("Full command output", { exact: true })).toBeVisible();
});

test("localizes structured run and verification facts instead of shipping mixed-language summaries", async ({ page }) => {
  await page.goto("/");

  await expect(page.getByText("17 项通过 · 1 项失败", { exact: true })).toBeVisible();
  await expect(page.getByText("17 passed · 1 failed", { exact: true })).toHaveCount(0);

  await page.getByRole("button", { name: /探索代码库/u }).click();
  await expect(page.getByText("读取 OrderService.java", { exact: true })).toBeVisible();
  await expect(page.getByText("第 118–206 行", { exact: true })).toBeVisible();
  await expect(page.getByText("搜索 retry", { exact: true })).toBeVisible();
  await expect(page.getByText("11 个匹配 · 7 个文件", { exact: true })).toBeVisible();

  const review = await openReviewPanel(page);
  await review.getByRole("tab", { name: "检查 · 待重新验证" }).click();
  const checks = review.getByRole("tabpanel", { name: "检查 · 待重新验证" });
  await expect(checks.getByText("最新改动尚未验证", { exact: true })).toBeVisible();
  await expect(checks.getByText("Maven", { exact: true })).toBeVisible();
  await expect(checks.getByText("文件在上次检查后又发生了变化，之前的结果已过期。", { exact: true }))
    .toBeVisible();
  await expect(checks.getByText("关系", { exact: true })).toHaveCount(0);
  await expect(checks.getByText("范围", { exact: true })).toHaveCount(0);
  await expect(checks.getByText("证据", { exact: true })).toHaveCount(0);
  await expect(checks.getByText("./mvnw -Dtest=OrderServiceTest test", { exact: true })).toBeVisible();
  await expect(checks.getByText("集成测试环境不可用", { exact: true })).toHaveCount(0);
});

test("distinguishes missing trusted verification from an observed verification failure", async ({ page }) => {
  await page.goto("/?fixture=unverified");

  const review = await openReviewPanel(page);
  await expect(review.locator("[data-review-attention]"))
    .toContainText("当前改动还没有检查结果");
  await review.getByRole("tab", { name: "检查" }).click();
  await expect(review.getByText("尚未检查当前变更", { exact: true })).toBeVisible();
  await expect(review.getByText("当前改动还没有检查结果。可以先审查；提交前会提示运行检查。", { exact: true }))
    .toBeVisible();
  await expect(page.getByText("检查未通过，需要处理后再交付", { exact: true })).toHaveCount(0);
});

test("routes running Composer Enter to steer and modified Enter to follow-up", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] composer:")) intents.push(message.text());
  });
  await page.goto("/?fixture=running");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await expect(page.getByRole("complementary", { name: "工作与项目" })
    .getByText("修复订单重试语义", { exact: true })).toBeVisible();
  await expect(page.getByText("正在处理", { exact: true }).last()).toBeVisible();
  await expect(page.locator("[data-pending-input-dock]")).toBeVisible();
  const liveStatus = page.locator("[data-context-status='running']");
  await expect(liveStatus).toContainText("正在读取文件");
  await expect(liveStatus).toContainText("2 个文件已更改 · +24 −7");
  await expect(page.getByText(/Enter 下一步采用 · ⌘\/Ctrl\/Alt\+Enter 排队/u)).toBeVisible();
  await editor.fill("");
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();
  await expect(page.locator("[data-composer-action='follow-up']")).toBeDisabled();
  await expect(page.locator("[data-composer-action='steer']")).toBeDisabled();

  await editor.evaluate((element) => {
    element.dispatchEvent(new CompositionEvent("compositionstart", {
      bubbles: true,
      data: "中",
    }));
    element.dispatchEvent(new KeyboardEvent("keydown", {
      bubbles: true,
      cancelable: true,
      code: "Enter",
      key: "Enter",
    }));
    element.dispatchEvent(new CompositionEvent("compositionend", {
      bubbles: true,
      data: "中",
    }));
    element.dispatchEvent(new KeyboardEvent("keydown", {
      bubbles: true,
      cancelable: true,
      code: "Enter",
      key: "Enter",
    }));
  });
  await page.waitForTimeout(120);
  expect(intents).toEqual([]);

  await editor.fill("排入下一条");
  await expect(page.locator("[data-composer-action='follow-up']")).toBeEnabled();
  await expect(page.locator("[data-composer-action='steer']")).toBeEnabled();
  await editor.press("Meta+Enter");
  await expect.poll(() => intents).toContain("[fixture] composer:queue");
  await expect(editor).toHaveText("");

  await editor.fill("调整当前工作");
  await expect(page.locator("[data-composer-action='steer']")).toBeEnabled();
  await editor.press("Enter");
  await expect.poll(() => intents).toContain("[fixture] composer:steer");
  await expect(editor).toHaveText("");
});

test("keeps approval decisions out of Composer steering and queues its input truthfully", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] composer:")) intents.push(message.text());
  });
  await page.goto("/");

  await expect(page.getByRole("region", { name: "待处理输入" })
    .getByRole("button", { name: "改为下一步采用" })).toHaveCount(0);

  await expect(page.locator("[data-approval-dock]")).toBeVisible();
  await expect(page.locator("[data-question-dock], [data-pending-input-dock]")).toHaveCount(0);
  await expect(page.getByText("$ rm -rf target/generated", { exact: true })).toHaveCount(1);
  const timeline = page.getByRole("log", { name: "助手工作记录" });
  await expect(timeline.getByText("助手请求运行命令", { exact: true })).toHaveCount(0);
  await expect(timeline).not.toContainText("$ rm -rf target/generated");
  await expect(page.getByText("Enter 排队 · Shift+Enter 换行 · 审批请使用上方操作区", { exact: true })).toBeVisible();
  await expect(page.locator("[data-composer-mode]")).toHaveText("等你确认");
  await expect(page.locator("[data-composer-action='steer']")).toHaveCount(0);

  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill("审批结束后改用只读检查");
  await editor.press("Enter");
  await expect.poll(() => intents).toContain("[fixture] composer:queue");
  expect(intents).not.toContain("[fixture] composer:steer");
  await expect(page.locator("[data-approval-dock]")).toBeVisible();
});

test("keeps question answers exact and ordinary Composer input queued", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture]")) intents.push(message.text());
  });
  await page.goto("/?fixture=question");

  const dock = page.getByRole("region", { name: "待回答问题" });
  await expect(dock).toBeVisible();
  await expect(page.getByRole("button", { name: "回到最新" })).toHaveCount(0);
  await expect(page.getByText("这次修复应该保持现有重试次数，还是同时调整为最多 5 次？", { exact: true })).toHaveCount(1);
  await expect(dock).toContainText("回答只用于这个问题，不会授权工具操作");
  await expect(page.locator("[data-approval-dock], [data-context-status]")).toHaveCount(0);
  await expect(page.locator("[data-pending-input-dock]")).toBeVisible();
  await expect(page.locator("[data-composer-mode]")).toHaveText("等待回答");

  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill("回答后再补一个边界测试");
  await editor.press("Enter");
  await expect.poll(() => intents).toContain("[fixture] composer:queue");
  expect(intents.some((value) => value.startsWith("[fixture] answer-question:"))).toBe(false);

  await dock.getByRole("radio", { name: "保持现有重试次数" }).click();
  await dock.getByRole("button", { name: "回答并继续" }).click();
  await expect.poll(() => intents).toContain(
    "[fixture] answer-question:question:question-call-1",
  );
  await expect(dock).toBeHidden();
  await expect(page.getByText("保持现有重试次数", { exact: true }).last()).toBeVisible();

  const accessibility = await new AxeBuilder({ page }).analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);
});

test("recalls only Java-projected accepted prompts and restores the current draft", async ({ page }) => {
  await page.goto("/?fixture=running");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill("尚未发送的约束");
  await editor.press("Home");
  await editor.press("ArrowUp");
  await expect(editor).toHaveText("修复 OrderService 的重试语义，并运行有针对性的验证。");
  await editor.press("ArrowDown");
  await expect(editor).toHaveText("尚未发送的约束");
});

test("edits, promotes, and discards an authoritative retained input without creating new work", async ({ page }) => {
  const productIntents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture]")) productIntents.push(message.text());
  });
  await page.goto("/?fixture=running");

  const dock = page.getByRole("region", { name: "待处理输入" });
  await expect(dock).toContainText("完成当前修复后，再检查同类重试逻辑是否存在相同问题。");
  await dock.getByRole("button", { name: "编辑待处理输入" }).click();

  const editor = page.getByRole("textbox", { name: "任务输入" });
  await expect(page.getByText("正在编辑待处理输入", { exact: true })).toBeVisible();
  await expect(editor).toHaveText("完成当前修复后，再检查同类重试逻辑是否存在相同问题。");
  await editor.fill("先检查同类重试逻辑，再运行有针对性的验证。");
  await page.getByRole("button", { name: "保存修改" }).click();

  await expect(page.getByText("正在编辑待处理输入", { exact: true })).toHaveCount(0);
  await expect(dock).toContainText("先检查同类重试逻辑，再运行有针对性的验证。");
  expect(productIntents.filter((intent) => intent.startsWith("[fixture] composer:"))).toEqual([]);

  await dock.getByRole("button", { name: "改为下一步采用" }).click();
  await expect(dock.getByText("本轮引导", { exact: true })).toBeVisible();
  await expect(dock.getByRole("button", { name: "改为下一步采用" })).toHaveCount(0);

  await dock.getByRole("button", { name: "丢弃" }).click();
  const dialog = page.getByRole("dialog", { name: "丢弃这条待处理输入？" });
  await expect(dialog).toContainText("此操作只影响这条尚未处理的输入");
  await dialog.getByRole("button", { name: "丢弃" }).click();
  await expect(dock).toHaveCount(0);
});

test("navigates Review files through arrows and the Files list", async ({ page }) => {
  await page.goto("/");
  const overview = await openReviewPanel(page);
  await overview.getByRole("button", { name: "src/main/java/OrderService.java" }).click();
  const review = page.getByRole("region", { name: "变更审查" });
  await expect(review.getByText("src/main/java/OrderService.java", { exact: true }).first()).toBeVisible();
  await expect(review.getByRole("button", { name: /在文件管理器中定位/u })).toHaveCount(0);
  await expect(review.getByRole("button", { name: "上一个文件" })).toBeDisabled();
  await review.getByRole("button", { name: "下一个文件" }).click();
  await expect(review.getByText("src/test/java/OrderServiceTest.java", { exact: true }).first()).toBeVisible();
  await expect(review.getByRole("button", { name: "下一个文件" })).toBeDisabled();

  await review.getByRole("button", { name: "返回审查总览" }).click();
  const returned = page.getByRole("region", { name: "审查与交付" });
  await returned.getByRole("tab", { name: "文件" }).click();
  await returned.getByRole("button", { name: "src/main/java/OrderService.java" }).click();
  const reopened = page.getByRole("region", { name: "变更审查" });
  await expect(reopened.getByRole("complementary", { name: "变更文件" })
    .getByRole("button", { name: "src/main/java/OrderService.java" }))
    .toHaveAttribute("aria-current", "true");
});

test("keeps the rich Diff synchronized with the explicit product theme", async ({ page }) => {
  await page.goto("/");
  const review = await openFocusedReview(page);
  const diff = review.locator("[data-longo-diff-theme]");
  await expect(diff).toBeVisible();
  await expect(diff).toHaveAttribute("data-longo-diff-settled", "enhanced");
  await expect(review.getByText("正在载入差异视图…", { exact: true })).toHaveCount(0);

  await page.getByRole("button", { name: "设置", exact: true }).click();
  let dialog = page.getByRole("dialog", { name: "Longo Code 设置" });
  await dialog.getByRole("button", { name: "外观" }).click();
  await dialog.getByRole("group", { name: "主题" }).getByRole("radio", { name: "浅色" }).click();
  await dialog.getByRole("button", { name: "关闭对话框" }).click();
  await expect(diff).toHaveAttribute("data-longo-diff-theme", "light");

  await page.getByRole("button", { name: "设置", exact: true }).click();
  dialog = page.getByRole("dialog", { name: "Longo Code 设置" });
  await dialog.getByRole("button", { name: "外观" }).click();
  await dialog.getByRole("group", { name: "主题" }).getByRole("radio", { name: "深色" }).click();
  await dialog.getByRole("button", { name: "关闭对话框" }).click();
  await expect(diff).toHaveAttribute("data-longo-diff-theme", "dark");
});

test("turns an exact selected Diff line into written Composer review context", async ({ page }) => {
  await page.goto("/");
  const review = await openFocusedReview(page);
  await review.locator("[data-column-number='129']").click();

  const comment = review.getByRole("textbox", {
    name: "对新文件第 129 行的审查意见",
  });
  await expect(comment).toBeFocused();
  await comment.fill("保留同一条结算路径，避免重复重试。");
  await comment.press("Meta+Enter");
  await page.getByRole("button", { name: "编辑反馈（1）" }).click();

  const composer = page.getByRole("textbox", { name: "任务输入" });
  const context = composer.locator("[data-reference-type='review-comment']");
  await expect(context).toHaveText("@src/main/java/OrderService.java:新文件第 129 行");
  await expect(context).toHaveAttribute(
    "aria-label",
    "src/main/java/OrderService.java:新文件第 129 行: 保留同一条结算路径，避免重复重试。",
  );
  await expect(page.getByRole("region", { name: "审查与交付" })).toHaveCount(0);
});

test("searches, previews, and attaches Java-issued workspace files from Review", async ({ page }) => {
  await page.goto("/");
  const review = await openReviewPanel(page);
  await review.getByRole("tab", { name: "文件" }).click();
  await review.getByRole("textbox", { name: "搜索项目文件" }).fill("OrderService");
  const result = review.getByRole("option", { name: /OrderService\.java/u });
  await expect(result).toBeVisible();
  await result.click();
  await expect(review.getByText(/final class OrderService/u)).toBeVisible();
  await review.getByRole("button", { name: "加入上下文" }).click();
  await expect(page.getByRole("region", { name: "审查与交付" })).toHaveCount(0);
  await expect(page.getByText("@OrderService.java")).toBeVisible();
});

test("inserts a Java-issued workspace reference into the structured Composer", async ({ page }) => {
  await page.goto("/");
  await page.getByRole("button", { name: "插入上下文引用" }).click();
  const dialog = page.getByRole("dialog", { name: "添加上下文引用" });
  await expect(dialog).toBeVisible();
  await page.getByPlaceholder("OrderService.java、src/main 或 java-review").fill("OrderService");
  await expect(dialog.getByText("src/main/java/OrderService.java")).toBeVisible();
  await dialog.getByRole("option", { name: /OrderService\.java/u }).click();
  await expect(dialog.getByText(/final class OrderService/u)).toBeVisible();
  await dialog.getByRole("button", { name: /加入上下文/u }).click();
  await expect(page.getByText("@OrderService.java")).toBeVisible();
});

test("selects a Java-issued Agent Skill into the structured Composer", async ({ page }) => {
  await page.goto("/");
  await page.getByRole("button", { name: "插入上下文引用" }).click();
  const dialog = page.getByRole("dialog", { name: "添加上下文引用" });
  await page.getByPlaceholder("OrderService.java、src/main 或 java-review").fill("java-review");
  await dialog.getByRole("option", { name: /java-review/u }).click();
  await expect(dialog.getByText(
    "Review Java changes with repository-aware checks.",
    { exact: true },
  )).toBeVisible();
  await dialog.getByRole("button", { name: /加入上下文/u }).click();
  await expect(page.getByText("$java-review")).toBeVisible();
});

test("offers cursor-anchored Java-issued references for @ paths and $ skills", async ({ page }) => {
  await page.goto("/?fixture=empty");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await expect(page.getByRole("listbox", { name: "引用文件或目录" })).toHaveCount(0);
  await expect(page.getByRole("listbox", { name: "使用技能" })).toHaveCount(0);

  await editor.fill("@Ord");
  const workspaceMenu = page.getByRole("listbox", { name: "引用文件或目录" });
  await expect(page.locator(".longo-reference-typeahead-workspace"))
    .toHaveAttribute("aria-hidden", "false");
  await expect(workspaceMenu.getByRole("option", { name: /OrderService\.java/u })).toBeVisible();
  const [menuBox, editorBox] = await Promise.all([
    workspaceMenu.locator("[data-reference-typeahead=workspace]").boundingBox(),
    editor.boundingBox(),
  ]);
  expect(menuBox).not.toBeNull();
  expect(editorBox).not.toBeNull();
  expect(menuBox!.y + menuBox!.height).toBeLessThanOrEqual(editorBox!.y + 2);
  await editor.press("Enter");
  await expect(page.getByText("@OrderService.java")).toBeVisible();
  await expect(page.getByRole("button", { name: "发送" })).toBeEnabled();
  await expect(page.locator('[aria-label="Typeahead menu"]')).toHaveCount(0);

  await editor.fill("$java");
  const skillMenu = page.getByRole("listbox", { name: "使用技能" });
  await expect(page.locator(".longo-reference-typeahead-skill"))
    .toHaveAttribute("aria-hidden", "false");
  await expect(skillMenu.getByRole("option", { name: /java-review/u })).toBeVisible();
  await editor.press("Enter");
  await expect(page.getByText("$java-review")).toBeVisible();
  await expect(page.locator('[aria-label="Typeahead menu"]')).toHaveCount(0);
});

test("releases the Composer on the Host receipt while Product State persistence is still pending", async ({ page }) => {
  await page.goto("/?fixture=submit-latency");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  const send = page.getByRole("button", { name: "发送" });
  await editor.fill("发送反馈不应等待后台草稿清理");

  // The Host receipt follows the durable admission write. Cleanup starts after that receipt.
  const receipt = page.waitForEvent("console", (message) => message.text() === "[fixture] composer:send")
    .then(() => performance.now());
  await send.click();
  const receivedAt = await receipt;
  await expect(editor).toHaveText("");
  expect(performance.now() - receivedAt).toBeLessThan(900);
  await expect(page.getByRole("button", { name: "正在确认…" })).toHaveCount(0);
  await expect(send).toBeVisible();

  await editor.fill("发送后的新输入不能被旧草稿清理覆盖");
  await page.waitForTimeout(1_400);
  await expect(editor).toHaveText("发送后的新输入不能被旧草稿清理覆盖");
});

test("restores rejected input immediately while Product State rollback is still pending", async ({ page }) => {
  await page.goto("/?fixture=submit-rejection-latency");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  const send = page.getByRole("button", { name: "发送" });
  const draft = "Host 拒绝后输入应立即恢复";
  await editor.fill(draft);

  const receipt = page.waitForEvent("console", (message) => message.text() === "[fixture] composer-rejected:send")
    .then(() => performance.now());
  await send.click();
  const rejectedAt = await receipt;
  await expect(editor).toHaveText(draft);
  await expect(send).toBeEnabled();
  expect(performance.now() - rejectedAt).toBeLessThan(900);
});

test("stages a large paste as a bounded attachment instead of editor text", async ({ page }) => {
  await page.goto("/");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.focus();
  await editor.evaluate((element, text) => {
    const transfer = new DataTransfer();
    transfer.setData("text/plain", text);
    element.dispatchEvent(new ClipboardEvent("paste", {
      bubbles: true,
      cancelable: true,
      clipboardData: transfer,
    }));
  }, "x".repeat(16_384));

  await expect(page.getByText(/粘贴的文本 · 16.*384 字节/u)).toBeVisible();
  await expect(editor).toHaveText("");
  await page.getByRole("button", { name: "查看", exact: true }).click();
  await expect(page.locator("pre")).toContainText("x".repeat(32));
  await page.getByRole("button", { name: /移除 粘贴的文本/u }).click();
  await expect(page.getByText(/粘贴的文本 · 16.*384 字节/u)).toHaveCount(0);
});

test("stages a selected UTF-8 report through the attachment seam", async ({ page }) => {
  await page.goto("/");
  const chooser = page.locator("input[data-attachment-input]");
  await chooser.setInputFiles({
    name: "verification.log",
    mimeType: "text/plain",
    buffer: Buffer.from("17 passed\n1 failed\n", "utf8"),
  });

  await expect(page.getByText(/verification\.log · 19 bytes/u)).toBeVisible();
  await page.getByRole("button", { name: "查看", exact: true }).click();
  await expect(page.locator("pre")).toContainText("17 passed");
});

test("keeps an attachment read from following the user into another task", async ({ page }) => {
  await page.addInitScript(() => {
    const read = File.prototype.arrayBuffer;
    File.prototype.arrayBuffer = async function () {
      if (this.name === "late-attachment.txt") {
        await new Promise<void>((resolve) => Reflect.set(globalThis, "releaseAttachmentRead", resolve));
      }
      return read.call(this);
    };
  });
  await page.goto("/?fixture=changes-ready");
  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill("Original draft");
  await page.locator("input[data-attachment-input]").setInputFiles({
    name: "late-attachment.txt", mimeType: "text/plain", buffer: Buffer.from("original task only"),
  });
  await expect.poll(() => page.evaluate(() => typeof Reflect.get(globalThis, "releaseAttachmentRead"))).toBe("function");
  await expect(page.getByRole("button", { name: "发送", exact: true })).toBeDisabled();
  await page.getByRole("button", { name: "审查 Artifact 分页边界 · 可审阅 · 8月15日", exact: true }).click();
  await expect(page).toHaveURL(/session=session-previous/u);
  await editor.fill("Keep this task independent");
  await expect(page.getByRole("button", { name: "发送", exact: true })).toBeEnabled();
  await page.evaluate(async () => {
    Reflect.get(globalThis, "releaseAttachmentRead")();
    await new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
  });
  await expect(editor).toHaveText("Keep this task independent");
  await expect(page.getByText(/late-attachment\.txt/u)).toHaveCount(0);
  await page.getByRole("button", { name: "修复订单重试语义 · 检查未通过 · 8月15日", exact: true }).click();
  await expect(page).toHaveURL(/session=session-current/u);
  await expect(editor).toHaveText("Original draft");
  await expect(page.getByText(/late-attachment\.txt/u)).toHaveCount(0);
});

test("drops a UTF-8 report onto Composer through the Host attachment seam", async ({ page }) => {
  await page.goto("/");
  const composer = page.locator("section[aria-label='任务输入']");
  await composer.evaluate((element) => {
    const transfer = new DataTransfer();
    transfer.items.add(new File(["drop: verified\n"], "drop-evidence.log", { type: "text/plain" }));
    element.dispatchEvent(new DragEvent("dragenter", {
      bubbles: true,
      cancelable: true,
      dataTransfer: transfer,
    }));
  });
  await expect(page.getByText("松开以添加文本或报告")).toBeVisible();
  await composer.evaluate((element) => {
    const transfer = new DataTransfer();
    transfer.items.add(new File(["drop: verified\n"], "drop-evidence.log", { type: "text/plain" }));
    element.dispatchEvent(new DragEvent("drop", {
      bubbles: true,
      cancelable: true,
      dataTransfer: transfer,
    }));
  });

  await expect(page.getByText(/drop-evidence\.log · 15 bytes/u)).toBeVisible();
  await expect(page.getByText("松开以添加文本或报告")).toHaveCount(0);
  await page.getByRole("button", { name: "查看", exact: true }).click();
  await expect(page.locator("pre")).toContainText("drop: verified");
});

test("keeps an external file dropped outside Composer from navigating the shared Renderer", async ({ page }) => {
  await page.goto("/");
  await expect(page).toHaveURL(/session=session-current/u);
  const originalUrl = page.url();
  const outcome = await page.locator("header").first().evaluate((element) => {
    const transfer = new DataTransfer();
    transfer.items.add(new File(["outside"], "outside.log", { type: "text/plain" }));
    const dragoverAccepted = !element.dispatchEvent(new DragEvent("dragover", {
      bubbles: true,
      cancelable: true,
      dataTransfer: transfer,
    }));
    const dropAccepted = !element.dispatchEvent(new DragEvent("drop", {
      bubbles: true,
      cancelable: true,
      dataTransfer: transfer,
    }));
    return { dragoverAccepted, dropAccepted, dropEffect: transfer.dropEffect };
  });

  expect(outcome).toEqual({ dragoverAccepted: true, dropAccepted: true, dropEffect: "none" });
  await expect(page).toHaveURL(originalUrl);
  await expect(page.getByText(/outside\.log/u)).toHaveCount(0);
});

test("loads syntax highlighting only when a fenced code block appears", async ({ page }) => {
  const codeRequests: string[] = [];
  page.on("request", (request) => {
    if (/shiki|java-|chunk-|engine-/u.test(request.url())) codeRequests.push(request.url());
  });
  await page.goto("/?fixture=markdown-code");

  const code = page.getByText("record Receipt(String id) {}", { exact: true });
  await expect(code).toBeVisible();
  await expect.poll(async () => code.evaluate((element) =>
    element.querySelectorAll("span[style]").length)).toBeGreaterThan(0);
  expect(codeRequests.length).toBeGreaterThan(0);
});

test("keeps untrusted Markdown inert and routes safe external links through the browser host", async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(window, "__openedExternalUrls", {
      configurable: true,
      value: [] as string[],
      writable: false,
    });
    window.open = ((url?: string | URL) => {
      (window as typeof window & { __openedExternalUrls: string[] }).__openedExternalUrls.push(String(url));
      return null;
    }) as typeof window.open;
  });
  await page.goto("/?fixture=markdown-code");

  const external = page.getByRole("button", { name: "外部文档" });
  const markdownRow = external.locator("xpath=ancestor::article[1]");
  await expect(external).toBeVisible();
  await expect(markdownRow.locator('a[href], img, script, iframe')).toHaveCount(0);
  await expect(markdownRow.getByText(/^危险链接/u)).toBeVisible();
  await expect(markdownRow.getByText(/^本地文件/u)).toBeVisible();
  await external.click();
  await expect.poll(() => page.evaluate(() => (
    window as typeof window & { __openedExternalUrls: string[] }
  ).__openedExternalUrls)).toEqual(["https://example.com/review"]);
});

test("keeps long approval evidence bounded while every decision stays reachable", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 640 });
  await page.goto("/?fixture=approval-long");

  const dock = page.locator("[data-approval-dock]");
  await expect(dock).toBeVisible();
  await expect(dock.getByText("项目根目录", { exact: true })).toBeVisible();
  await expect(dock.getByText("cwd: .", { exact: true })).toHaveCount(0);
  const summary = dock.getByText(/^\$ printf/u);
  await expect(summary).toHaveAttribute("data-approval-summary-truncated", "true");
  await expect(summary).not.toContainText("segment-077");
  await expect(dock.locator("details code")).toHaveCount(0);

  await dock.getByText("查看命令与安全详情").click();
  const command = dock.locator("code").filter({ hasText: "segment-000" });
  expect(await command.evaluate((element) => element.scrollHeight > element.clientHeight)).toBe(true);

  for (const name of ["拒绝", "仅允许本次", "查看可复用授权选项"]) {
    const button = dock.getByRole("button", { name });
    await expect(button).toBeVisible();
    const box = await button.boundingBox();
    expect(box).not.toBeNull();
    expect(box!.y + box!.height).toBeLessThanOrEqual(640);
  }
  await dock.getByRole("button", { name: "查看可复用授权选项" }).click();
  for (const name of [/本次运行记住此命令/u, /当前项目记住此命令/u]) {
    await expect(page.getByRole("menuitem", { name })).toBeVisible();
  }
});

test("settles every blocking next action above Composer at the exact Desktop minimum", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 640 });
  const cases = [
    { fixture: "approval-long", owner: "[data-approval-dock]", action: "仅允许本次" },
    { fixture: "question", owner: "[data-question-dock]", action: "回答并继续" },
    { fixture: "unknown-diagnostic", owner: "[data-context-status='unknown']", action: "继续任务" },
    { fixture: "changes-ready", owner: "[data-context-status]", action: "继续处理失败项" },
  ] as const;

  for (const state of cases) {
    await test.step(state.fixture, async () => {
      await page.goto(`/?fixture=${state.fixture}`);
      await expect(page.locator("main[data-product-state-ready='true']")).toBeVisible();

      const owner = page.locator(state.owner);
      const composer = page.locator("[data-composer-surface]");
      const action = owner.getByRole("button", { name: state.action, exact: true });
      await expect(owner).toBeVisible();
      await expect(composer).toBeVisible();
      await expect(action).toBeVisible();

      // Product readiness is not the same thing as settled geometry: fonts and
      // the sticky interaction owner can finish in later render frames. Wait on
      // those concrete browser conditions instead of guessing with a timer.
      await page.evaluate(async () => {
        await document.fonts.ready;
        await new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
      });

      const [ownerBox, composerBox, actionBox] = await Promise.all([
        owner.boundingBox(),
        composer.boundingBox(),
        action.boundingBox(),
      ]);
      expect(ownerBox).not.toBeNull();
      expect(composerBox).not.toBeNull();
      expect(actionBox).not.toBeNull();
      expect(ownerBox!.y + ownerBox!.height).toBeLessThanOrEqual(composerBox!.y);
      expect(actionBox!.y).toBeGreaterThanOrEqual(ownerBox!.y);
      expect(actionBox!.y + actionBox!.height).toBeLessThanOrEqual(ownerBox!.y + ownerBox!.height);
      expect(actionBox!.y + actionBox!.height).toBeLessThanOrEqual(640);
      await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBe(960);
    });
  }
});

test("keeps the sticky dock as the single pending approval surface", async ({ page }) => {
  await page.goto("/?fixture=approval");

  const timeline = page.getByRole("log", { name: "助手工作记录" });
  await expect(timeline.getByText("助手请求运行命令", { exact: true })).toHaveCount(0);

  const dock = page.locator("[data-approval-dock]");
  await expect(dock).toBeVisible();
  await expect(dock.getByText("助手请求运行命令", { exact: true })).toBeVisible();
  await expect(dock).toContainText("$ rm -rf target/generated");
  await expect(dock.getByRole("button", { name: "拒绝" })).toBeVisible();
  await expect(dock.getByRole("button", { name: "仅允许本次" })).toBeVisible();
});

test("keeps every pending approval inspectable and binds the decision to the selected action", async ({ page }) => {
  const decisions: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] approve:")) decisions.push(message.text());
  });
  await page.goto("/?fixture=approval-multi");

  const dock = page.locator("[data-approval-dock]");
  await expect(dock.locator("[data-approval-position]")).toHaveText("1 / 2");
  await dock.getByRole("button", { name: "下一个待审批操作" }).click();
  await expect(dock.locator("[data-approval-position]")).toHaveText("2 / 2");
  await expect(dock.getByText("助手请求修改文件", { exact: true })).toBeVisible();
  await expect(dock.getByText("src/test/java/OrderServiceTest.java", { exact: true })).toBeVisible();
  await dock.getByRole("button", { name: "仅允许本次" }).click();
  await expect.poll(() => decisions).toContain("[fixture] approve:approval-2");
});

test("collects denial feedback in a focused dialog and waits for authoritative settlement", async ({ page }) => {
  const decisions: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] deny:")) decisions.push(message.text());
  });
  await page.goto("/");

  const dock = page.locator("[data-approval-dock]");
  await dock.getByRole("button", { name: "拒绝" }).click();
  const dialog = page.getByRole("dialog", { name: "拒绝并说明原因" });
  await expect(dialog).toBeVisible();
  const feedback = dialog.getByRole("textbox", { name: "反馈（可选）" });
  await expect(feedback).toBeFocused();
  const accessibility = await new AxeBuilder({ page }).include("[role=dialog]").analyze();
  expect(accessibility.violations.filter((violation) => violation.impact === "critical"
    || violation.impact === "serious")).toEqual([]);
  await feedback.fill("不要删除整个目录，只清理当前任务生成的文件");
  await dialog.getByRole("button", { name: "确认拒绝" }).click();

  await expect(dialog).toBeHidden();
  await expect.poll(() => decisions).toEqual(["[fixture] deny:approval-1"]);
  await expect(dock.getByRole("button", { name: "正在提交…" })).toBeVisible();
});

test("explains UNKNOWN in product language while retaining exact provider evidence", async ({ page }) => {
  const recoveryIntents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] reconcile:")) recoveryIntents.push(message.text());
  });
  await page.goto("/?fixture=unknown-diagnostic");

  await expect(page.locator("[data-pending-input-dock]")).toHaveCount(0);
  await expect(page.getByText("这项操作的结果暂时无法确认；为避免重复执行，系统不会自动重试。", { exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "复制诊断信息", exact: true })).toHaveCount(0);
  await expect(page.getByText("DEEPSEEK_INVALID_STREAM_RESPONSE", { exact: false })).toHaveCount(0);
  await expect(page.getByText("DeepSeek stream ended before a valid terminal response", { exact: true })).toHaveCount(0);
  await expect(page.locator("[data-timeline-recovery-action]")).toHaveCount(0);
  const usage = page.locator("[data-run-usage]");
  await expect(usage).toBeVisible();
  await expect(usage).toHaveAttribute("data-usage-tone", "warning");
  await usage.hover();
  const usageTooltip = page.getByRole("tooltip");
  await expect(usageTooltip).toContainText("输入 未报告 · 输出 未报告");
  await expect(usageTooltip).toContainText("1 次模型调用的用量无法确认");
  await expect(usageTooltip).not.toContainText("0 tokens");
  await usage.click();
  const usageEvidence = page.getByRole("region", { name: "模型使用" });
  await expect(usageEvidence).toContainText("1 次调用的用量尚无法确认");
  await expect(usageEvidence).toContainText("服务商与目录均未提供");
  await expect(usageEvidence).not.toContainText("0 tokens");
  await page.getByRole("button", { name: "返回任务", exact: true }).click();
  const recoveryRail = page.locator('[data-context-status="unknown"]');
  await expect(recoveryRail.getByRole("button", { name: "继续任务", exact: true })).toBeVisible();
  await expect(recoveryRail.getByRole("button", { name: "查看详情", exact: true })).toBeVisible();
  const recoveryAccessibility = await new AxeBuilder({ page })
    .include('[data-context-status="unknown"]')
    .analyze();
  expect(recoveryAccessibility.violations.filter((violation) =>
    violation.impact === "critical" || violation.impact === "serious")).toEqual([]);
  await recoveryRail.getByRole("button", { name: "查看详情", exact: true }).click();
  const details = page.locator("[data-review-surface]");
  await expect(details.getByRole("button", { name: "复制诊断信息", exact: true })).toBeVisible();
  await expect(details.getByText("DeepSeek stream ended before a valid terminal response", { exact: true })).toHaveCount(0);
  await page.getByRole("button", { name: "返回任务", exact: true }).click();
  await recoveryRail.getByRole("button", { name: "继续任务", exact: true }).click();
  await expect.poll(() => recoveryIntents).toEqual([
    "[fixture] reconcile:recovery-required:session-unknown",
  ]);
  await expect(recoveryRail).toBeHidden();
  await expect(page.locator('[data-session-selected="true"] [data-session-phase="running"]'))
    .toBeVisible();
  // The selected recovery is active, while the globally blocking approval in
  // another task remains the single sticky interaction owner.
  await expect(page.getByRole("button", { name: "打开该任务", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "继续任务", exact: true })).toHaveCount(0);
  await expect(page.getByText("已批准 · 等待执行", { exact: true })).toHaveCount(0);
});

test("keeps interrupted changes reviewable while safe recovery remains the only continuation", async ({ page }) => {
  const recoveryIntents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] reconcile:")) recoveryIntents.push(message.text());
  });
  await page.setViewportSize({ width: 1_600, height: 1_000 });
  await page.goto("/?fixture=interrupted-with-changes");

  const recoveryRail = page.locator('[data-context-status="warning"]');
  await expect(recoveryRail).toContainText("任务未完成");
  await expect(page.getByRole("button", { name: "继续任务", exact: true })).toHaveCount(1);
  await expect(page.locator("[data-timeline-recovery-action]")).toHaveCount(0);
  await expect(page.getByRole("button", { name: "查看变更", exact: true })).toBeVisible();
  const railAccessibility = await new AxeBuilder({ page })
    .include('[data-context-status="warning"]')
    .analyze();
  expect(railAccessibility.violations.filter((violation) =>
    violation.impact === "critical" || violation.impact === "serious")).toEqual([]);

  const review = await openReviewPanel(page);
  const result = review.getByRole("region", { name: "任务结果" });
  await expect(result).toHaveAttribute("data-task-completion", "incomplete");
  await expect(result).toHaveAttribute("data-completion-readiness", "interrupted");
  await expect(result).toContainText("任务中断，已保留变更");
  await expect(result).toContainText("2 个文件 · +24 −7");
  await expect(result).toContainText("检查：待重新验证");
  await expect(result.getByRole("button", { name: "继续任务", exact: true })).toBeVisible();
  await expect(result.getByRole("button", { name: "提交变更", exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "继续任务", exact: true })).toHaveCount(1);

  await review.getByRole("button", { name: "src/main/java/OrderService.java" }).click();
  const focusedReview = page.getByRole("region", { name: "变更审查" });
  await expect(focusedReview).toContainText("RetryContext.forOrder(orderId)");
  await focusedReview.getByRole("button", { name: "返回审查总览" }).click();
  await page.getByRole("tab", { name: /^检查/u }).click();
  const checks = page.getByRole("tabpanel", { name: /检查/u });
  await expect(checks).toContainText("最新改动尚未验证");
  await expect(checks).toContainText("已过期");
  await expect(checks).toContainText("./mvnw -Dtest=OrderServiceTest test");

  await page.setViewportSize({ width: 900, height: 900 });
  await expect(result).toBeVisible();
  await expect(result.getByRole("button", { name: "审查变更", exact: true })).toBeVisible();
  await expect(result.getByRole("button", { name: "继续任务", exact: true })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  const narrowAccessibility = await new AxeBuilder({ page })
    .include('[data-review-surface]')
    .analyze();
  expect(narrowAccessibility.violations.filter((violation) =>
    violation.impact === "critical" || violation.impact === "serious")).toEqual([]);

  await result.getByRole("button", { name: "继续任务", exact: true }).click();
  await expect.poll(() => recoveryIntents).toEqual([
    "[fixture] reconcile:recovery-required:session-current",
  ]);
  await expect(result).toBeHidden();
  await expect(page.getByRole("button", { name: "继续任务", exact: true })).toHaveCount(0);
});

test("presents Host-owned safe recovery without injecting an editable safety prompt", async ({ page }) => {
  const intents: string[] = [];
  page.on("console", (message) => {
    if (message.text().startsWith("[fixture] composer:")) intents.push(message.text());
  });
  await page.goto("/?fixture=recovery-prepared");

  const composer = page.getByRole("region", { name: "任务输入" });
  await expect(composer.locator("[data-recovery-boundary]")).toContainText("上次运行未完成，可以继续");
  await expect(composer).toContainText("对话、文件和已有结果都已保留");
  await expect(composer).toContainText("继续时会先核对当前项目");
  await expect(page.getByRole("textbox", { name: "任务输入" })).toHaveText("");
  await expect(page.getByRole("button", { name: "继续任务", exact: true })).toBeEnabled();
  await expect(page.locator('[aria-label="Typeahead menu"]')).toHaveCount(0);
  await expect(page).toHaveURL(/session=session-current/u);

  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("dialog", { name: "Longo Code 设置" })
    .getByRole("button", { name: "外观" }).click();
  await page.getByRole("dialog", { name: "Longo Code 设置" })
    .getByRole("group", { name: "语言" }).getByRole("radio", { name: "English" }).click();
  await page.getByRole("dialog", { name: "Longo Code settings" })
    .getByRole("button", { name: "Close dialog" }).click();
  const englishComposer = page.getByRole("region", { name: "Task composer" });
  await expect(englishComposer.locator("[data-recovery-boundary]")).toContainText("The previous run did not finish");
  await expect(englishComposer).toContainText("The conversation, files, and existing results are retained");
  await expect(englishComposer).toContainText("Continuing first checks the current project");

  await page.getByRole("button", { name: "Continue task", exact: true }).click();
  await expect.poll(() => intents).toContain("[fixture] composer:recover");
});

test("lets an active recovery Run own the surface without a second recovery action", async ({ page }) => {
  await page.goto("/?fixture=recovery-active");

  const composer = page.getByRole("region", { name: "任务输入" });
  await expect(page.locator("[data-context-status='running']")).toContainText("模型正在推理");
  const timelineActivity = page.locator("[data-empty-state]");
  await expect(timelineActivity).toContainText("模型正在推理");
  await expect(timelineActivity).toContainText("任务已经开始");
  await expect(timelineActivity).not.toContainText("想在 longo 中完成什么");
  await expect(composer.locator("[data-recovery-boundary]")).toHaveCount(0);
  await expect(page.getByRole("button", { name: "继续任务", exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "下一步采用", exact: true })).toBeDisabled();

  const editor = page.getByRole("textbox", { name: "任务输入" });
  await editor.fill("改成纯 HTML，并保留当前象棋目标");
  await expect(page.getByRole("button", { name: "停止并发送", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "下一步采用", exact: true })).toBeEnabled();
});

test("keeps browser-only header and narrow composer controls truthful and readable", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 640 });
  await page.goto("/?fixture=approval-long");

  await expect(page.locator("[data-composer-mode]")).toContainText("等你确认");
  await expect(page.getByRole("button", { name: "项目", exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "打开位置" })).toHaveCount(0);

  for (const selector of ["[data-composer-mode]", "[data-composer-shortcuts]"]) {
    const element = page.locator(selector);
    await expect(element).toBeVisible();
    expect(await element.evaluate((node) => node.scrollHeight)).toBe(
      await element.evaluate((node) => node.clientHeight),
    );
  }

  for (const button of await page.locator("[data-composer-actions] button").all()) {
    expect(await button.evaluate((node) => getComputedStyle(node).whiteSpace)).toBe("nowrap");
  }
});

test("hides auxiliary Composer shortcuts before primary controls compress", async ({ page }) => {
  await page.setViewportSize({ width: 1_024, height: 768 });
  await page.goto("/?fixture=approval-long");

  await expect(page.locator("[data-composer-shortcuts]")).toBeHidden();
  await expect(page.locator("[data-composer-mode]")).toBeHidden();
  await expect(page.locator("[data-composer-environment]"))
    .toContainText("本地");
  await expect(page.locator("[data-composer-model]")).toBeVisible();
  await expect(page.getByRole("button", { name: "停止", exact: true })).toBeVisible();
  await expect(page.locator("[data-composer-action='follow-up']")).toBeVisible();
  const surface = page.locator("[data-composer-surface]");
  const actions = page.locator("[data-composer-actions]");
  const [surfaceBox, actionsBox] = await Promise.all([surface.boundingBox(), actions.boundingBox()]);
  expect(surfaceBox).not.toBeNull();
  expect(actionsBox).not.toBeNull();
  expect(actionsBox!.x + actionsBox!.width).toBeLessThanOrEqual(surfaceBox!.x + surfaceBox!.width);

  await page.setViewportSize({ width: 1_440, height: 900 });
  await expect(page.locator("[data-composer-mode]")).toBeVisible();
  await expect(page.locator("[data-composer-shortcuts]")).toBeVisible();
});

test("opens one lazy task terminal and preserves it while the work surface is hidden", async ({ page }) => {
  const terminalChunks: string[] = [];
  page.on("request", (request) => {
    if (/terminal-panel/u.test(request.url())) terminalChunks.push(request.url());
  });
  await page.setViewportSize({ width: 960, height: 640 });
  await page.goto("/?fixture=terminal");

  expect(terminalChunks).toEqual([]);
  await page.getByRole("button", { name: "打开任务终端" }).click();
  const panel = page.getByRole("region", { name: "终端" });
  await expect(panel).toBeVisible();
  await expect.poll(() => terminalChunks.length).toBeGreaterThan(0);
  await panel.getByRole("button", { name: "打开任务终端" }).click();
  await expect(panel.getByRole("tab", { name: "zsh" })).toHaveAttribute("aria-selected", "true");
  await expect(panel.locator(".xterm-rows")).toContainText("fixture$");
  const layout = await page.evaluate(() => {
    const composer = document.querySelector<HTMLElement>('section[aria-label="任务输入"]');
    const terminal = document.querySelector<HTMLElement>("[data-terminal-panel]");
    const composerRect = composer?.getBoundingClientRect();
    const terminalRect = terminal?.getBoundingClientRect();
    return {
      composerBottom: composerRect?.bottom ?? Number.POSITIVE_INFINITY,
      terminalTop: terminalRect?.top ?? Number.NEGATIVE_INFINITY,
      horizontalOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    };
  });
  expect(layout.composerBottom).toBeLessThanOrEqual(layout.terminalTop + 1);
  expect(layout.horizontalOverflow).toBe(0);

  await panel.locator(".xterm-helper-textarea").focus();
  await page.keyboard.type("pwd");
  await page.keyboard.press("Enter");
  await expect(panel.locator(".xterm-rows")).toContainText("pwd");

  await panel.getByRole("button", { name: "隐藏终端" }).click();
  await expect(panel).toBeHidden();
  await page.getByRole("button", { name: "打开任务终端" }).click();
  await expect(page.getByRole("region", { name: "终端" }).getByRole("tab", { name: "zsh" }))
    .toBeVisible();

  await page.getByRole("region", { name: "终端" })
    .getByRole("button", { name: "结束当前终端" }).click();
  await expect(page.getByRole("region", { name: "终端" })
    .getByRole("button", { name: "打开任务终端" })).toBeVisible();
});

test("keeps the current run controls and Composer attached to Review", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.goto("/?fixture=running");

  await page.getByRole("button", { name: "查看变更" }).click();
  const review = page.getByRole("region", { name: "审查与交付" });
  await expect(review).toBeVisible();
  await expect(review.locator('[data-context-status="running"]')).toContainText("正在读取文件");
  await expect(review.locator("[data-context-status='running']")
    .getByRole("button", { name: "停止当前运行" })).toHaveCount(0);
  await expect(review.locator("[data-composer-action='stop']")).toBeVisible();
  await expect(review.getByRole("textbox", { name: "任务输入" })).toBeVisible();
  await expect(review.getByRole("combobox", { name: "选择任务权限" })).toBeVisible();
  await expect(review.locator("[data-composer-model]")).toBeVisible();
});

test("keeps the task terminal discoverable inside Review", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.goto("/?fixture=terminal");

  await page.getByRole("button", { name: "查看变更" }).click();
  const review = page.getByRole("region", { name: "审查与交付" });
  await review.getByRole("button", { name: "打开任务终端" }).click();
  const terminal = page.getByRole("region", { name: "终端" });
  await expect(terminal).toBeVisible();
  await expect(review.getByRole("button", { name: "隐藏终端" })).toHaveAttribute("aria-expanded", "true");
  await expect(review.getByRole("textbox", { name: "任务输入" })).toBeVisible();
});

test("routes Review to a full workspace in the medium-width inline-panel dead zone", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 720 });
  await page.goto("/?fixture=changes-ready");

  await expect(page.getByRole("complementary", { name: "工作与项目" })).toBeVisible();
  await page.getByRole("button", { name: "查看变更" }).click();

  const review = page.getByRole("region", { name: "审查与交付" });
  await expect(review).toBeVisible();
  await expect(review.getByRole("tab", { name: "变更" })).toBeVisible();
  await expect(review.getByRole("button", { name: "src/main/java/OrderService.java" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "工作与项目" })).toBeVisible();
  await review.getByRole("button", { name: "返回任务" }).click();
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeVisible();
});

test("moves an open inline Review pane into the full workspace when the window narrows", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 800 });
  await page.goto("/?fixture=changes-ready");
  await page.getByRole("button", { name: "查看变更" }).click();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toBeVisible();

  await page.setViewportSize({ width: 1280, height: 720 });

  const review = page.getByRole("region", { name: "审查与交付" });
  await expect(review).toBeVisible();
  await expect(page.locator("[data-task-workspace]")).toHaveCount(0);
  await expect(review.locator("[data-review-surface]")).toBeVisible();
  await expect(review.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  await expect(review.getByRole("tab", { name: "变更" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "工作与项目" })).toBeVisible();
});

test("keeps tasks and review reachable in a compact Desktop window", async ({ page }) => {
  await page.setViewportSize({ width: 616, height: 674 });
  await page.goto("/?fixture=changes-ready");

  const tasksTrigger = page.getByRole("button", { name: /^打开任务/ });
  const reviewTrigger = page.getByRole("button", { name: "查看变更" });
  await expect(tasksTrigger).toBeVisible();
  await expect(reviewTrigger).toBeVisible();
  await expect(reviewTrigger.getByLabel("2 个变更文件")).toHaveText("2");

  await tasksTrigger.click();
  const tasks = page.getByRole("dialog", { name: "任务" });
  await expect(tasks.getByRole("complementary", { name: "工作与项目" })).toBeVisible();
  await expect(tasks.getByText("修复订单重试语义", { exact: true })).toBeVisible();
  await expect(tasks.getByText("核对远端发布结果", { exact: true })).toBeVisible();
  await tasks.getByRole("button", { name: "关闭" }).click();

  await reviewTrigger.click();
  const review = page.getByRole("region", { name: "审查与交付" });
  await expect(review.getByRole("tab", { name: "变更" })).toBeVisible();
  await expect(review.getByRole("button", { name: "src/main/java/OrderService.java" })).toBeVisible();
  await review.getByRole("button", { name: "返回任务" }).click();
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeVisible();
});

test("uses the compact task sheet at the exact Desktop minimum width", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 640 });
  await page.goto("/?fixture=changes-ready");

  await expect(page.getByRole("complementary", { name: "工作与项目" })).toHaveCount(0);
  const tasksTrigger = page.getByRole("button", { name: /^打开任务/ });
  await expect(tasksTrigger).toBeVisible();
  await tasksTrigger.click();

  const tasks = page.getByRole("dialog", { name: "任务" });
  await expect(tasks.getByRole("complementary", { name: "工作与项目" })).toBeVisible();
  await expect(tasks.getByText("修复订单重试语义", { exact: true })).toBeVisible();
  await tasks.getByRole("button", { name: "关闭" }).click();
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeVisible();
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBe(960);
});

test("collapses the task rail at medium Desktop widths and keeps Review available on demand", async ({ page }) => {
  await page.setViewportSize({ width: 1248, height: 760 });
  await page.goto("/?fixture=changes-ready");

  const tasks = page.getByRole("complementary", { name: "工作与项目" });
  const timeline = page.getByRole("log", { name: "助手工作记录" });
  const collapse = page.getByRole("button", { name: "收起任务栏，2 个任务需要处理" });
  const before = await timeline.boundingBox();

  await expect(tasks).toBeVisible();
  await expect(page.getByRole("complementary", { name: "审查与交付" })).toHaveCount(0);
  await collapse.click();

  await expect(tasks).toHaveCount(0);
  await expect(page.getByRole("textbox", { name: "任务输入" })).toBeVisible();
  await expect(page.getByRole("button", { name: "打开任务，2 个任务需要处理" })).toBeVisible();
  await expect.poll(async () => (await timeline.boundingBox())?.width ?? 0)
    .toBeGreaterThan(before?.width ?? 0);

  await page.getByRole("button", { name: "打开任务，2 个任务需要处理" }).click();
  await expect(page.getByRole("complementary", { name: "工作与项目" })).toBeVisible();
  await page.getByRole("button", { name: "查看变更" }).click();
  await expect(page.getByRole("region", { name: "审查与交付" })).toBeVisible();
  await expect(page.locator("[data-review-surface]")).toBeVisible();

  await page.setViewportSize({ width: 616, height: 674 });
  const compactReview = page.getByRole("region", { name: "审查与交付" });
  await expect(compactReview).toBeVisible();
  await compactReview.getByRole("button", { name: "返回任务" }).click();
  await expect(page.getByRole("button", { name: "查看变更" })).toBeVisible();
});

test("keeps timeline scrolling on one axis and dialogs usable in a short window", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 640 });
  await page.goto("/?fixture=long");

  const timeline = page.locator("[data-timeline-scroll]");
  await expect(timeline).toBeVisible();
  expect(await timeline.evaluate((element) => getComputedStyle(element).overflowX)).toBe("hidden");
  const timelineBox = await timeline.boundingBox();
  expect(timelineBox).not.toBeNull();
  await page.mouse.move(timelineBox!.x + timelineBox!.width / 2, timelineBox!.y + 40);
  await page.mouse.wheel(240, 0);
  expect(await timeline.evaluate((element) => element.scrollLeft)).toBe(0);

  await page.getByRole("button", { name: /^打开任务/ }).click();
  const tasks = page.getByRole("dialog", { name: "任务" });
  await tasks.getByRole("button", { name: "设置", exact: true }).click();
  await expect(tasks).toHaveCount(0);
  const dialog = page.getByRole("dialog", { name: "Longo Code 设置" });
  const settingsScroll = dialog.locator("[data-settings-scroll]");
  await expect(settingsScroll).toBeVisible();
  expect(await settingsScroll.evaluate((element) => element.scrollHeight > element.clientHeight)).toBe(true);
  await expect(dialog.getByText(/密钥由本机管理，不会回传到浏览器/u)).toBeVisible();
  const close = dialog.getByRole("button", { name: "关闭对话框" });
  await expect(close).toBeVisible();
  await settingsScroll.evaluate((element) => {
    element.scrollTop = element.scrollHeight;
  });
  await expect(close).toBeVisible();
});

test("resizes the persistent task rail and the on-demand Review pane", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto("/");

  const sessions = page.getByRole("complementary", { name: "工作与项目" });
  const sessionResize = page.getByRole("separator", { name: "调整任务栏宽度" });
  await expect(sessions).toBeVisible();
  await expect(sessionResize).toBeVisible();
  const beforeSession = await sessions.boundingBox();
  const beforeValue = Number(await sessionResize.getAttribute("aria-valuenow"));
  await expect(sessionResize).toHaveAttribute("aria-valuemin", "280");
  expect(beforeSession?.width).toBeGreaterThanOrEqual(280);

  await sessionResize.focus();
  await page.keyboard.press("ArrowRight");

  await expect.poll(async () => (await sessions.boundingBox())?.width).toBe((beforeSession?.width ?? 0) + 16);
  await expect(sessionResize).toHaveAttribute("aria-valuenow", String(beforeValue + 16));

  await page.getByRole("button", { name: "查看变更" }).click();
  const review = page.getByRole("complementary", { name: "审查与交付" });
  const reviewResize = page.getByRole("separator", { name: "调整审查栏宽度" });
  await expect(reviewResize).toBeVisible();
  const beforeReviewValue = Number(await reviewResize.getAttribute("aria-valuenow"));
  expect(beforeReviewValue).toBeGreaterThan(0);
  await expect.poll(async () => (await review.boundingBox())?.width).toBe(beforeReviewValue);
  await reviewResize.focus();
  await page.keyboard.press("ArrowLeft");
  await expect.poll(async () => (await review.boundingBox())?.width).toBe(beforeReviewValue + 16);
  await expect(reviewResize).toHaveAttribute("aria-valuenow", String(beforeReviewValue + 16));
  await expect(page.getByRole("button", { name: "关闭审查面板" })).toBeVisible();
});
