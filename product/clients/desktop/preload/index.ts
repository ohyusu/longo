import type {
  PlatformBridge,
  PlatformLocale,
  PlatformLocalePreference,
  PlatformMenuCommand,
  ProductConfigurationInput,
  ProductModelCatalogInput,
  ProductProvider,
  WorkspaceFileContext,
  WorkspaceTransitionEvent,
} from "@ohyusu/longo-app-client/platform";
import { isSessionNavigationId } from "@ohyusu/longo-app-client/platform";
import { contextBridge, ipcRenderer } from "electron";
import { DESKTOP_CHANNELS } from "../bridge/channels.js";

const bridge: PlatformBridge = Object.freeze({
  host: "desktop",
  sessionJournal(key: string, value?: string): string | null {
    const result: unknown = ipcRenderer.sendSync(DESKTOP_CHANNELS.sessionJournal, key, value);
    if (typeof result !== "string" && result !== null) throw new Error("Session recovery storage unavailable");
    return result;
  },
  selectWorkspace: () => ipcRenderer.invoke(DESKTOP_CHANNELS.selectWorkspace),
  listRecentWorkspaces: () => ipcRenderer.invoke(DESKTOP_CHANNELS.listRecentWorkspaces),
  openWorkspace: (path: string, sessionId?: string) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.openWorkspace, path, sessionId),
  revealWorkspace: () => ipcRenderer.invoke(DESKTOP_CHANNELS.revealWorkspace),
  revealFile: (path: string, context: WorkspaceFileContext) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.revealFile, path, context),
  openInExternalEditor: (path: string, context: WorkspaceFileContext) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.openInExternalEditor, path, context),
  openExternalUrl: (url: string) => ipcRenderer.invoke(DESKTOP_CHANNELS.openExternalUrl, url),
  showNotification: (title: string, body: string, sessionId?: string) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.showNotification, title, body, sessionId),
  setWindowTitle: (title: string) => ipcRenderer.invoke(DESKTOP_CHANNELS.setWindowTitle, title),
  setProductLocale: (locale: PlatformLocale, preference?: PlatformLocalePreference) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.setProductLocale, locale, preference ?? locale),
  onMenuCommand: (listener: (command: PlatformMenuCommand) => void) => {
    const receive = (_event: Electron.IpcRendererEvent, command: PlatformMenuCommand) => {
      listener(command);
    };
    ipcRenderer.on(DESKTOP_CHANNELS.menuCommand, receive);
    return () => ipcRenderer.removeListener(DESKTOP_CHANNELS.menuCommand, receive);
  },
  onNotificationActivated: (listener: (sessionId: string) => void) => {
    const receive = (_event: Electron.IpcRendererEvent, sessionId: unknown) => {
      if (isSessionNavigationId(sessionId)) listener(sessionId);
    };
    ipcRenderer.on(DESKTOP_CHANNELS.notificationActivated, receive);
    return () => ipcRenderer.removeListener(DESKTOP_CHANNELS.notificationActivated, receive);
  },
  onWorkspaceTransition: (listener: (event: WorkspaceTransitionEvent) => void) => {
    const receive = (_event: Electron.IpcRendererEvent, transition: WorkspaceTransitionEvent) => {
      listener(transition);
    };
    ipcRenderer.on(DESKTOP_CHANNELS.workspaceTransition, receive);
    return () => ipcRenderer.removeListener(DESKTOP_CHANNELS.workspaceTransition, receive);
  },
  setBadge: (count: number) => ipcRenderer.invoke(DESKTOP_CHANNELS.setBadge, count),
  getPlatform: () => ipcRenderer.invoke(DESKTOP_CHANNELS.getPlatform),
  getAppVersion: () => ipcRenderer.invoke(DESKTOP_CHANNELS.getAppVersion),
  checkUpdate: () => ipcRenderer.invoke(DESKTOP_CHANNELS.checkUpdate),
  restartProduct: () => ipcRenderer.invoke(DESKTOP_CHANNELS.restartProduct),
  restartToUpdate: () => ipcRenderer.invoke(DESKTOP_CHANNELS.restartToUpdate),
  getProductConfiguration: () => ipcRenderer.invoke(DESKTOP_CHANNELS.getProductConfiguration),
  listProductProviderConnections: () => ipcRenderer.invoke(DESKTOP_CHANNELS.listProductProviderConnections),
  listProductProviderModels: (input: ProductModelCatalogInput) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.listProductProviderModels, input),
  checkProductConfiguration: (input: ProductConfigurationInput) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.checkProductConfiguration, input),
  saveProductConfiguration: (input: ProductConfigurationInput) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.saveProductConfiguration, input),
  removeProductCredential: (provider: ProductProvider) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.removeProductCredential, provider),
});

contextBridge.exposeInMainWorld("longoDesktop", bridge);
