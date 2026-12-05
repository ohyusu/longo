export type NativeLocale = "zh-CN" | "en-US";

const messages = {
  setupTitle: {
    zh: "设置 Longo Code",
    en: "Set up Longo Code",
  },
  selectProjectTitle: {
    zh: "选择 Longo 项目",
    en: "Choose a Longo project",
  },
  openProject: {
    zh: "打开项目",
    en: "Open project",
  },
  openProjectFailed: {
    zh: "无法打开项目",
    en: "Could not open project",
  },
  openProjectFailedMessage: {
    zh: "所选项目没有打开。请检查路径和本机服务后重试。",
    en: "The selected project was not opened. Check the path and local service, then try again.",
  },
  workspaceSwitchBusy: {
    zh: "当前项目仍有任务或终端运行。请先结束它们，再切换项目。",
    en: "The current project still has an active task or terminal. Finish them before switching projects.",
  },
  workspaceSwitchUnavailable: {
    zh: "无法确认当前项目可以安全关闭，请稍后重试。",
    en: "The current project could not confirm a safe shutdown. Try again shortly.",
  },
  reconnectModelFailed: {
    zh: "无法重新连接模型",
    en: "Could not reconnect to the model",
  },
  reconnectModelFailedMessage: {
    zh: "模型配置已更新，但本机服务没有重新连接。请重试设置。",
    en: "The model configuration was updated, but the local service did not reconnect. Try setup again.",
  },
  startupFailed: {
    zh: "Longo Code 无法启动",
    en: "Longo Code could not start",
  },
  startupFailedMessage: {
    zh: "本机服务没有完成启动。请完全退出应用后重新打开；任务记录仍保存在本机。",
    en: "The local service did not finish starting. Quit the app completely and reopen it; your task history remains on this device.",
  },
  credentialRecoveryTitle: {
    zh: "需要重新设置 API 密钥",
    en: "Your API key needs attention",
  },
  credentialRecoveryMessage: {
    zh: "Longo 无法读取已保存的 API 密钥。请重新授权系统密钥存储，或在设置中重新输入密钥。",
    en: "Longo could not open the saved API key. Restore access to your system credential store or enter the key again in setup.",
  },
  credentialRecoveryDetail: {
    zh: "项目配置和本地任务记录会保留。只有你保存新密钥后，现有加密凭据才会被替换。",
    en: "Your project configuration and local task history are retained. The existing encrypted credential is replaced only when you save a new key.",
  },
  credentialRecoverySetup: {
    zh: "打开设置",
    en: "Open setup",
  },
  credentialRecoveryFailedMessage: {
    zh: "仍然无法读取已保存的密钥，本次启动已结束。请检查系统密钥存储的访问权限，再重新打开应用进行设置；本地任务记录会保留。",
    en: "The saved key is still unavailable, so this launch has stopped. Check access to your system credential store, then reopen the app to set up the key. Your local task history is retained.",
  },
  hostRecoveryFailed: {
    zh: "本机服务反复退出",
    en: "The local service keeps stopping",
  },
  hostRecoveryFailedMessage: {
    zh: "Longo 已停止自动重启，以免进入崩溃循环。任务记录仍保存在本机；重试后将从最近确认状态恢复。",
    en: "Longo stopped automatic restarts to avoid a crash loop. Your task history remains local and will resume from the latest confirmed state after retrying.",
  },
  retryHost: {
    zh: "重试",
    en: "Retry",
  },
  quitApplication: {
    zh: "退出",
    en: "Quit",
  },
  rendererLoadFailed: {
    zh: "界面没有载入",
    en: "The interface did not load",
  },
  rendererTerminated: {
    zh: "界面进程意外退出",
    en: "The interface process stopped",
  },
  rendererUnresponsive: {
    zh: "界面暂时没有响应",
    en: "The interface is not responding",
  },
  rendererRecoveryMessage: {
    zh: "任务记录仍安全保存在本机。重新载入界面后将从最近确认状态继续。",
    en: "Your task history remains safely on this device. Reload the interface to continue from the latest confirmed state.",
  },
  reloadInterface: { zh: "重新载入", en: "Reload" },
  keepWaiting: { zh: "继续等待", en: "Keep waiting" },
  menuFile: { zh: "文件", en: "File" },
  menuNewTask: { zh: "新建任务", en: "New Task" },
  menuOpenProject: { zh: "打开项目…", en: "Open Project…" },
  menuRevealProject: { zh: "打开项目位置", en: "Open Project Location" },
  menuCloseWindow: { zh: "关闭窗口", en: "Close Window" },
  menuEdit: { zh: "编辑", en: "Edit" },
  menuUndo: { zh: "撤销", en: "Undo" },
  menuRedo: { zh: "重做", en: "Redo" },
  menuCut: { zh: "剪切", en: "Cut" },
  menuCopy: { zh: "复制", en: "Copy" },
  menuPaste: { zh: "粘贴", en: "Paste" },
  menuSelectAll: { zh: "全选", en: "Select All" },
  menuNavigate: { zh: "导航", en: "Navigate" },
  menuCommandCenter: { zh: "命令中心…", en: "Command Center…" },
  menuPreviousTask: { zh: "上一个任务", en: "Previous Task" },
  menuNextTask: { zh: "下一个任务", en: "Next Task" },
  menuView: { zh: "显示", en: "View" },
  menuActualSize: { zh: "实际大小", en: "Actual Size" },
  menuZoomIn: { zh: "放大", en: "Zoom In" },
  menuZoomOut: { zh: "缩小", en: "Zoom Out" },
  menuFullScreen: { zh: "进入全屏幕", en: "Toggle Full Screen" },
  menuWindow: { zh: "窗口", en: "Window" },
  menuHelp: { zh: "帮助", en: "Help" },
  menuCheckUpdates: { zh: "检查更新…", en: "Check for Updates…" },
  menuMinimize: { zh: "最小化", en: "Minimize" },
  menuZoom: { zh: "缩放", en: "Zoom" },
  menuBringAllToFront: { zh: "前置全部窗口", en: "Bring All to Front" },
  menuAbout: { zh: "关于 Longo Code", en: "About Longo Code" },
  menuSettings: { zh: "设置…", en: "Settings…" },
  menuServices: { zh: "服务", en: "Services" },
  menuHide: { zh: "隐藏 Longo Code", en: "Hide Longo Code" },
  menuHideOthers: { zh: "隐藏其他", en: "Hide Others" },
  menuShowAll: { zh: "全部显示", en: "Show All" },
  menuQuit: { zh: "退出 Longo Code", en: "Quit Longo Code" },
} as const;

export type NativeCopyKey = keyof typeof messages;

export function resolveNativeLocale(systemLocale: string): NativeLocale {
  return systemLocale.toLowerCase().startsWith("zh") ? "zh-CN" : "en-US";
}

export function nativeCopy(locale: NativeLocale, key: NativeCopyKey): string {
  const message = messages[key];
  return locale === "zh-CN" ? message.zh : message.en;
}

export function nativeCopyCatalog(locale: NativeLocale): readonly string[] {
  return Object.values(messages).map((message) => (
    locale === "zh-CN" ? message.zh : message.en
  ));
}
