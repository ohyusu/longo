import assert from "node:assert/strict";
import { describe, test } from "node:test";
import type { MenuItemConstructorOptions } from "electron";
import { applicationMenuTemplate } from "../main/application-menu.js";

describe("Desktop application menu", () => {
  test("localizes the complete top-level menu and routes product commands", () => {
    const commands: string[] = [];
    const menu = applicationMenuTemplate("zh-CN", "darwin", (command) => {
      commands.push(command);
    });

    assert.deepEqual(menu.map((item) => item.label), [
      "Longo Code",
      "文件",
      "编辑",
      "导航",
      "显示",
      "窗口",
      "帮助",
    ]);
    invoke(required(menu, 0), "设置…");
    invoke(required(menu, 1), "新建任务");
    invoke(required(menu, 1), "打开项目…");
    invoke(required(menu, 1), "打开项目位置");
    invoke(required(menu, 3), "命令中心…");
    invoke(required(menu, 3), "上一个任务");
    invoke(required(menu, 3), "下一个任务");
    invoke(required(menu, 6), "检查更新…");
    assert.deepEqual(commands, [
      "open-settings",
      "new-task",
      "select-project",
      "reveal-project",
      "open-command-center",
      "previous-task",
      "next-task",
      "open-updates",
    ]);
  });

  test("Managed exposes only commands with Session recipients", () => {
    const commands: string[] = [];
    const menu = applicationMenuTemplate("en-US", "darwin", (command) => commands.push(command), true);
    assert.ok(!menu.some((entry) => entry.label === "Navigate"));
    for (const entry of menu) {
      for (const item of submenu(entry)) if (item.click) (item.click as () => void)();
    }
    assert.deepEqual(commands, ["new-task", "select-project", "reveal-project", "open-updates"]);
  });

  test("keeps non-mac lifecycle commands inside the File menu", () => {
    const menu = applicationMenuTemplate("en-US", "win32", () => undefined);
    assert.deepEqual(menu.map((item) => item.label), ["File", "Edit", "Navigate", "View", "Window", "Help"]);
    assert.equal(submenu(required(menu, 0)).at(-1)?.label, "Quit Longo Code");
    invoke(required(menu, 5), "Check for Updates…");
  });
});

function invoke(item: MenuItemConstructorOptions, label: string): void {
  const command = submenu(item).find((candidate) => candidate.label === label)?.click;
  assert.equal(typeof command, "function");
  (command as () => void)();
}

function submenu(item: MenuItemConstructorOptions): MenuItemConstructorOptions[] {
  assert.ok(Array.isArray(item.submenu));
  return item.submenu;
}

function required(
  items: readonly MenuItemConstructorOptions[],
  index: number,
): MenuItemConstructorOptions {
  const item = items[index];
  assert.ok(item !== undefined);
  return item;
}
