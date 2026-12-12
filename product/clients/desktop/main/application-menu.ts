import type {
  PlatformLocale,
  PlatformMenuCommand,
} from "@ohyusu/longo-app-client/platform";
import type { MenuItemConstructorOptions } from "electron";
import { nativeCopy } from "./native-copy.js";

export function applicationMenuTemplate(
  locale: PlatformLocale,
  platform: NodeJS.Platform,
  dispatch: (command: PlatformMenuCommand) => void,
  managed = false,
): MenuItemConstructorOptions[] {
  const copy = (key: Parameters<typeof nativeCopy>[1]) => nativeCopy(locale, key);
  const template: MenuItemConstructorOptions[] = [];
  if (platform === "darwin") {
    template.push({
      label: "Longo Code",
      submenu: [
        { label: copy("menuAbout"), role: "about" },
        { type: "separator" },
        {
          label: copy("menuSettings"),
          accelerator: "CommandOrControl+,",
          click: () => dispatch("open-settings"),
        },
        { type: "separator" },
        { label: copy("menuServices"), role: "services" },
        { type: "separator" },
        { label: copy("menuHide"), role: "hide" },
        { label: copy("menuHideOthers"), role: "hideOthers" },
        { label: copy("menuShowAll"), role: "unhide" },
        { type: "separator" },
        { label: copy("menuQuit"), role: "quit" },
      ],
    });
  }
  const fileItems: MenuItemConstructorOptions[] = [
    {
      label: copy("menuNewTask"),
      accelerator: "CommandOrControl+N",
      click: () => dispatch("new-task"),
    },
    {
      label: copy("menuOpenProject"),
      accelerator: "CommandOrControl+O",
      click: () => dispatch("select-project"),
    },
    {
      label: copy("menuRevealProject"),
      click: () => dispatch("reveal-project"),
    },
    { type: "separator" },
    { label: copy("menuCloseWindow"), role: "close" },
  ];
  if (platform !== "darwin") {
    fileItems.push(
      { type: "separator" },
      { label: copy("menuQuit"), role: "quit" },
    );
  }
  template.push(
    { label: copy("menuFile"), submenu: fileItems },
    {
      label: copy("menuEdit"),
      submenu: [
        { label: copy("menuUndo"), role: "undo" },
        { label: copy("menuRedo"), role: "redo" },
        { type: "separator" },
        { label: copy("menuCut"), role: "cut" },
        { label: copy("menuCopy"), role: "copy" },
        { label: copy("menuPaste"), role: "paste" },
        { label: copy("menuSelectAll"), role: "selectAll" },
      ],
    },
    {
      label: copy("menuNavigate"),
      submenu: [
        {
          label: copy("menuCommandCenter"),
          accelerator: "CommandOrControl+K",
          click: () => dispatch("open-command-center"),
        },
        { type: "separator" },
        {
          label: copy("menuPreviousTask"),
          accelerator: "CommandOrControl+[",
          click: () => dispatch("previous-task"),
        },
        {
          label: copy("menuNextTask"),
          accelerator: "CommandOrControl+]",
          click: () => dispatch("next-task"),
        },
      ],
    },
    {
      label: copy("menuView"),
      submenu: [
        { label: copy("menuActualSize"), role: "resetZoom" },
        { label: copy("menuZoomIn"), role: "zoomIn" },
        { label: copy("menuZoomOut"), role: "zoomOut" },
        { type: "separator" },
        { label: copy("menuFullScreen"), role: "togglefullscreen" },
      ],
    },
    {
      label: copy("menuWindow"),
      submenu: [
        { label: copy("menuMinimize"), role: "minimize" },
        { label: copy("menuZoom"), role: "zoom" },
        ...(platform === "darwin"
          ? [
              { type: "separator" as const },
              { label: copy("menuBringAllToFront"), role: "front" as const },
            ]
          : []),
      ],
    },
    {
      label: copy("menuHelp"),
      role: "help",
      submenu: [
        {
          label: copy("menuCheckUpdates"),
          click: () => dispatch("open-updates"),
        },
      ],
    },
  );
  if (managed) {
    // Managed sessions have no local profile editor or task switcher.
    // Project navigation, task creation and updates are shared.
    return template.filter((item) => item.label !== copy("menuNavigate")).map((item) => {
      if (item.label !== "Longo Code" || !Array.isArray(item.submenu)) return item;
      return { ...item, submenu: item.submenu.filter((entry, index, all) =>
        entry.label !== copy("menuSettings") && !(entry.type === "separator" && all[index - 1]?.label === copy("menuSettings"))) };
    });
  }
  return template;
}
