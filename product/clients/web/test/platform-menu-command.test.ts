import { describe, expect, test } from "vitest";
import { modalCommandSurfaceOpen } from "@/foundation/commands/command-surface";
import {
  platformMenuCommandAdmitted,
  platformMenuCommandId,
} from "@/product/shell/platform-menu-command";

describe("Desktop Product command routing", () => {
  test("routes native Product language intents through the shared command registry", () => {
    expect(platformMenuCommandId("new-task")).toBe("session.new");
    expect(platformMenuCommandId("select-project")).toBe("project.switch");
    expect(platformMenuCommandId("reveal-project")).toBe("project.reveal");
    expect(platformMenuCommandId("open-command-center")).toBe("app.commandPalette");
    expect(platformMenuCommandId("previous-task")).toBe("session.previous");
    expect(platformMenuCommandId("next-task")).toBe("session.next");
    expect(platformMenuCommandId("open-settings")).toBe("app.settings");
    expect(platformMenuCommandId("open-updates")).toBe("app.updates");
  });

  test("treats both dialog roles as exclusive command surfaces", () => {
    const root = document.createElement("div");
    expect(modalCommandSurfaceOpen(root)).toBe(false);
    root.innerHTML = '<section role="dialog"></section>';
    expect(modalCommandSurfaceOpen(root)).toBe(true);
    root.innerHTML = '<section role="alertdialog"></section>';
    expect(modalCommandSurfaceOpen(root)).toBe(true);
  });

  test("only admits update navigation through an already-open Settings surface", () => {
    expect(platformMenuCommandAdmitted("open-updates", false, false)).toBe(true);
    expect(platformMenuCommandAdmitted("open-updates", true, true)).toBe(true);
    expect(platformMenuCommandAdmitted("open-updates", true, false)).toBe(false);
    expect(platformMenuCommandAdmitted("open-settings", true, true)).toBe(false);
    expect(platformMenuCommandAdmitted("new-task", true, true)).toBe(false);
  });
});
