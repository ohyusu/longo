import type {
  PlatformBridge,
  PlatformLocale,
  ProductConfigurationView,
  ProductModelCatalogView,
  ProductProviderConnectionView,
  ProductProviderStatusResult,
  RecentWorkspaceView,
} from "@ohyusu/longo-app-client/platform";
import { supported, unsupported } from "@ohyusu/longo-app-client/platform";

declare global {
  interface Window {
    readonly longoDesktop?: PlatformBridge;
  }
}

export function resolvePlatformBridge(): PlatformBridge {
  return window.longoDesktop ?? browserBridge;
}

const browserNotificationActivationListeners = new Set<(sessionId: string) => void>();

const browserBridge: PlatformBridge = Object.freeze({
  host: "browser",
  selectWorkspace: () => Promise.resolve(unsupported<string | null>("browserNativePicker")),
  listRecentWorkspaces: () => Promise.resolve(unsupported<readonly RecentWorkspaceView[]>("desktopOnly")),
  openWorkspace: () => Promise.resolve(unsupported<string | null>("desktopOnly")),
  revealWorkspace: () => Promise.resolve(unsupported<void>("browserRevealWorkspace")),
  revealFile: () => Promise.resolve(unsupported<void>("browserReveal")),
  openInExternalEditor: () => Promise.resolve(unsupported<void>("browserExternalEditor")),
  async openExternalUrl(url: string) {
    const parsed = new URL(url);
    if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
      return unsupported<void>("httpOnly");
    }
    window.open(parsed.href, "_blank", "noopener,noreferrer");
    return supported<void>(undefined);
  },
  async showNotification(title: string, body: string, sessionId?: string) {
    if (!("Notification" in window)) return unsupported<void>("notificationUnsupported");
    if (Notification.permission === "default") await Notification.requestPermission();
    if (Notification.permission !== "granted") return unsupported<void>("notificationDenied");
    const notification = new Notification(title, { body });
    if (sessionId !== undefined) {
      notification.onclick = () => {
        window.focus();
        for (const listener of browserNotificationActivationListeners) listener(sessionId);
      };
    }
    return supported<void>(undefined);
  },
  async setWindowTitle(title: string) {
    document.title = title;
    return supported<void>(undefined);
  },
  async setProductLocale(locale: PlatformLocale) {
    document.documentElement.lang = locale;
    return supported<void>(undefined);
  },
  onMenuCommand: () => () => undefined,
  onNotificationActivated: (listener: (sessionId: string) => void) => {
    browserNotificationActivationListeners.add(listener);
    return () => browserNotificationActivationListeners.delete(listener);
  },
  onWorkspaceTransition: () => () => undefined,
  setBadge: () => Promise.resolve(unsupported<void>("browserBadge")),
  getPlatform: () => Promise.resolve(supported(navigator.platform)),
  getAppVersion: () => Promise.resolve(unsupported<string>("desktopOnly")),
  checkUpdate: () => Promise.resolve(unsupported<{ readonly available: boolean; readonly version: string }>("desktopOnly")),
  restartProduct: () => Promise.resolve(unsupported<void>("desktopOnly")),
  restartToUpdate: () => Promise.resolve(unsupported<void>("desktopOnly")),
  getProductConfiguration: () => Promise.resolve(
    unsupported<ProductConfigurationView | null>("browserCredentials"),
  ),
  listProductProviderConnections: () => Promise.resolve(
    unsupported<readonly ProductProviderConnectionView[]>("browserCredentials"),
  ),
  listProductProviderModels: () => Promise.resolve(
    unsupported<ProductModelCatalogView>("browserCredentials"),
  ),
  checkProductConfiguration: () => Promise.resolve(
    unsupported<ProductProviderStatusResult>("browserCredentials"),
  ),
  saveProductConfiguration: () => Promise.resolve(
    unsupported<ProductConfigurationView>("browserCredentials"),
  ),
  removeProductCredential: () => Promise.resolve(unsupported<void>("browserCredentials")),
});
