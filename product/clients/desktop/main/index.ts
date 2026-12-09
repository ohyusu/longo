import type {
  DeepSeekReasoningEffort,
  PlatformLocale,
  PlatformLocalePreference,
  PlatformMenuCommand,
  PlatformResult,
  ProductConfigurationView,
  ProductModelCatalogView,
  ProductProvider,
  ProductProviderConnectionView,
  ProductProviderStatusResult,
  RecentWorkspaceView,
  WorkspaceTransitionEvent,
} from "@ohyusu/longo-app-client/platform";
import {
  PRODUCT_PROVIDERS,
  isSessionNavigationId,
  supported,
  unsupported,
} from "@ohyusu/longo-app-client/platform";
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { accessSync, constants } from "node:fs";
import { createRequire } from "node:module";
import { basename, dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import {
  app,
  BrowserWindow,
  dialog,
  ipcMain,
  Menu,
  Notification,
  nativeTheme,
  protocol,
  safeStorage,
  screen,
  shell,
} from "electron";
import type { OpenDialogOptions } from "electron";
import type { AppUpdater } from "electron-updater";
import { DESKTOP_CHANNELS } from "../bridge/channels.js";
import { bundledProductHostArguments } from "./product-execution-mode.js";
import { runBoundedCommand } from "./bounded-command.js";
import { configureDesktopApplicationIdentity } from "./application-identity.js";
import { applicationMenuTemplate } from "./application-menu.js";
import { isTrustedIpcSender } from "./ipc-security.js";
import {
  nativeCopy,
  resolveNativeLocale,
  type NativeCopyKey,
} from "./native-copy.js";
import { activateNotification } from "./notification-activation.js";
import {
  isPlatformLocalePreference,
  readNativeLocalePreference,
  writeNativeLocalePreference,
} from "./native-locale-state.js";
import {
  JavaHostDiagnostics,
  type JavaHostStartupFrame,
  waitForStartupFrame,
} from "./startup-frame.js";
import { planHostRestart } from "./host-restart-policy.js";
import { runHostConfigurationTransition, stopHostOwner } from "./host-configuration-transition.js";
import { requestIdleHostShutdown } from "./idle-host-shutdown.js";
import { enterSmokeComposerText, readSmokeComposerInput, sendSmokeComposerEnter } from "./smoke-composer-input.js";
import { RendererReadinessDeadline } from "./renderer-readiness-deadline.js";
import { requireNativeWindowsSmokeFixture, WINDOWS_REFUSAL_MODE } from "./smoke-native-windows.js";
import { smokeProjectTaskRestorationExpression, smokeSessionSelectionExpression } from "./smoke-session-selection.js";
import {
  boundedDiagnostic,
  reportNativeDiagnostic,
  smokeReadinessExpression,
  smokeRenderedTextExpression,
  smokeStartupReadyExpression,
} from "./smoke-diagnostics.js";
import { javaHostPidAlive, runWindowsTreeKill } from "./host-process-tree.js";
import {
  admitWorkspaceOpen,
  canonicalWorkspaceDirectory,
  readRecentWorkspaces,
  resolveRecentWorkspaceLaunch,
  writeRecentWorkspace,
} from "./workspace-state.js";
import {
  openWorkspaceEntry,
  resolveWorkspaceEntryForReveal,
  resolveWorkspaceForFileAction,
} from "./workspace-file-action.js";
import {
  DesktopCredentialStoreAccessError,
  DesktopCredentialStoreTimeoutError,
  OwnerPrivateDesktopCredentialStore,
  SecureDesktopCredentialStore,
} from "./secure-credential-store.js";
import {
  credentialEnvironmentName, credentialFileName, environmentCredential,
} from "./product-credential-scope.js";
import { launchWithCredentialRecovery } from "./credential-recovery.js";
import {
  createCredentialMutationQueue,
  publishCredentialAndConfiguration,
} from "./credential-mutations.js";
import {
  productHostEnvironment,
  productManagedWorktreeDirectory,
} from "./product-host-environment.js";
import {
  discoverProductModels,
  productModelCatalogFile,
} from "./provider-model-catalog.js";

declare const LONGO_LOCAL_DIRECTORY_BUILD: boolean;
import {
  ONBOARDING_SCHEME,
  ONBOARDING_URL,
  onboardingProtocolResponse,
} from "./onboarding-protocol.js";
import { onboardingWindowBounds } from "./onboarding-window.js";
import { desktopWindowChrome } from "./window-chrome.js";
import {
  desktopWindowCloseAction,
  desktopWindowReadyAction,
  shouldQuitAfterAllWindowsClosed,
} from "./window-lifecycle.js";
import {
  resolveDevelopmentRenderer,
  type DevelopmentRenderer,
} from "./development-renderer.js";
import {
  isActionableRendererLoadFailure,
  RENDERER_AUTO_RECOVERY_DELAY_MS,
  RendererAutoRecoveryPolicy,
  rendererRecoveryPlan,
  type RendererFailureKind,
  type RendererRecoveryAction,
} from "./renderer-recovery.js";
import { configureRendererSessionSecurity } from "./renderer-session-security.js";
import {
  defaultDesktopWindowBounds,
  readDesktopWindowState,
  writeDesktopWindowState,
} from "./window-state.js";
import { desktopStartupSurfaceUrl } from "./startup-surface.js";
import { allowPrereleaseUpdates } from "./update-policy.js";
import {
  isOwnedJavaRendererUrl,
  javaRendererLocation,
  javaRendererLoadFailure,
  ownedJavaRendererSessionId,
} from "./java-renderer.js";
import {
  decodeProviderStatusResult,
  providerStatusFailureReason,
} from "./provider-status.js";
import {
  isCompatibleBaseUrl,
  isDeepSeekModel,
  isDeepSeekReasoningEffort,
  isOpenAiModel,
  isProductConfigurationInput,
  isProductModelCatalogInput,
  isProductProvider,
  isRecord,
  isZhipuModel,
  productEnvironmentConfiguration,
} from "./product-configuration.js";

const moduleDirectory = dirname(fileURLToPath(import.meta.url));
const BUNDLED_PRODUCT_PROVIDERS = PRODUCT_PROVIDERS.join(",");
const PRODUCT_CONFIGURATION_MAIN =
  "io.github.ohyusu.longo.producthost.configuration.ProductConfigurationMain";
const PRODUCT_WEB_MAIN = "io.github.ohyusu.longo.web.LongoWebMain";
const smokeProcessStartedAt = performance.now();
const UNSENT_DRAFT_SMOKE_TEXT = "Before the next run, inspect whether Main.value should remain package-private.";
const STEERING_INPUT_SMOKE_TEXT = "Keep the change minimal and touch only Main.java.";
const FOLLOW_UP_INPUT_SMOKE_TEXT = "After the current fix, summarize why the matching check is sufficient.";
configureDesktopApplicationIdentity(app);
const DESKTOP_SMOKE_MODE = process.env.LONGO_DESKTOP_SMOKE?.trim() ?? "";
const DESKTOP_SMOKE = DESKTOP_SMOKE_MODE === "1"
  || DESKTOP_SMOKE_MODE === "onboarding"
  || DESKTOP_SMOKE_MODE === "onboarding-provider-ready"
  || DESKTOP_SMOKE_MODE === "onboarding-provider-rejected"
  || DESKTOP_SMOKE_MODE === "onboarding-provider-offline"
  || DESKTOP_SMOKE_MODE === "daily-workflow"
  || DESKTOP_SMOKE_MODE === "session-resume"
  || DESKTOP_SMOKE_MODE === "host-restart"
  || DESKTOP_SMOKE_MODE === "idle-restart"
  || DESKTOP_SMOKE_MODE === "active-host-crash"
  || DESKTOP_SMOKE_MODE === "provider-unknown-recovery"
  || DESKTOP_SMOKE_MODE === "renderer-crash"
  || DESKTOP_SMOKE_MODE === "active-run-crash"
  || DESKTOP_SMOKE_MODE === WINDOWS_REFUSAL_MODE
  || DESKTOP_SMOKE_MODE === "project-task-switch"
  || DESKTOP_SMOKE_MODE === "owner-exit"
  || DESKTOP_SMOKE_MODE === "window-geometry"
  || DESKTOP_SMOKE_MODE === "window-close";
if (DESKTOP_SMOKE && process.platform === "darwin") {
  // Ad-hoc bundles change identity on every system test build. Chromium's mock
  // keychain is confined to that disposable profile and prevents macOS from
  // prompting the developer for a login-keychain password during automation.
  app.commandLine.appendSwitch("use-mock-keychain");
}
let javaHost: ChildProcessWithoutNullStreams | undefined;
const javaHostRuntimePids = new WeakMap<ChildProcessWithoutNullStreams, number>();
const javaHostEndpoints = new WeakMap<ChildProcessWithoutNullStreams, Pick<JavaHostStartupFrame, "port" | "epoch" | "capability">>();
let mainWindow: BrowserWindow | undefined;
let onboardingWindow: BrowserWindow | undefined;
let finishOnboarding: ((accepted: boolean) => void) | undefined;
let onboardingOfflineContinuationAllowed = false;
let initialOnboardingConfiguration: PlatformResult<ProductConfigurationView | null> | undefined;
let onboardingSmokeHydrationGate: SmokeGate | undefined;
let onboardingSmokeHydrationReadAttempts = 0;
let activeWorkspace: string | undefined;
let updateAvailable = false;
let updateOperationInFlight = false;
let switchingWorkspace = false;
let hostTransitioning = false;
let desktopQuitting = false;
let hostRestartTimer: ReturnType<typeof setTimeout> | undefined;
let hostRestartInFlight = false;
let hostRestartFailureTimes: readonly number[] = [];
let hostLifecycleGeneration = 0;
let hostRecoveryDialogOpen = false;
let hostShutdownPrepared = false;
let nativeProductLocale = resolveNativeLocale("en-US");
let developmentRenderer: DevelopmentRenderer | undefined;
let rendererRecoveryDialogOpen = false;
let smokeRendererReadyCount = 0;
let smokeHostRestartComplete = false;
let smokeRendererCrashObserved = false;
let smokeRendererGeneration = 0;
const smokeRendererDeadline = new RendererReadinessDeadline();
let smokeProjectSessionId = "";
let smokeProjectSourceWorkspace = "";
const smokeRendererReadyIdentities = new Set<string>();
let activeRendererOrigin: string | undefined;
const runCredentialMutation = createCredentialMutationQueue();
const rendererAutoRecovery = new RendererAutoRecoveryPolicy();

function desktopCopy(key: NativeCopyKey): string {
  return nativeCopy(nativeProductLocale, key);
}

function configureApplicationMenu(): void {
  Menu.setApplicationMenu(Menu.buildFromTemplate(applicationMenuTemplate(
    nativeProductLocale,
    process.platform,
    sendMenuCommand,
  )));
}

function sendMenuCommand(command: PlatformMenuCommand): void {
  if (mainWindow === undefined || mainWindow.isDestroyed()) return;
  mainWindow.webContents.send(DESKTOP_CHANNELS.menuCommand, command);
}

function sendWorkspaceTransition(transition: WorkspaceTransitionEvent): void {
  if (mainWindow === undefined || mainWindow.isDestroyed()) return;
  mainWindow.webContents.send(DESKTOP_CHANNELS.workspaceTransition, transition);
}

const loadDesktopModule = createRequire(import.meta.url);
let configuredUpdater: AppUpdater | undefined;
protocol.registerSchemesAsPrivileged([{
  scheme: ONBOARDING_SCHEME,
  privileges: {
    standard: true,
    secure: true,
  },
}]);
smokeTrace("main-loaded");

if (!app.requestSingleInstanceLock()) {
  smokeTrace("single-instance-rejected");
  app.quit();
} else {
  smokeTrace("single-instance-acquired");
  // Do not top-level-await app.whenReady(): Electron waits for ESM module
  // evaluation before completing its ready lifecycle, which would deadlock.
  void startDesktop();
}

async function startDesktop(): Promise<void> {
  await app.whenReady();
  smokeMetric("startup-app-ready-ms", performance.now() - smokeProcessStartedAt);
  protocol.handle(ONBOARDING_SCHEME, (request) => onboardingProtocolResponse(
    request,
    app.isPackaged
      ? join(app.getAppPath(), "onboarding")
      : resolve(moduleDirectory, "../onboarding"),
  ));
  smokeTrace("app-ready");
  nativeProductLocale = readNativeLocalePreference(
    nativeLocaleStateFile(),
    app.getLocale(),
  );
  developmentRenderer = resolveDevelopmentRenderer(
    process.env.LONGO_DESKTOP_RENDERER_URL,
    app.isPackaged,
  );
  configureApplicationMenu();
  activeRendererOrigin = developmentRenderer?.origin;
  registerDesktopBridge();
  app.on("second-instance", () => {
    if (mainWindow === undefined) return;
    if (mainWindow.isMinimized()) mainWindow.restore();
    if (!mainWindow.isVisible()) mainWindow.show();
    mainWindow.focus();
  });
  app.on("activate", () => {
    if (mainWindow === undefined || mainWindow.isDestroyed()) return;
    if (mainWindow.isMinimized()) mainWindow.restore();
    mainWindow.show();
    mainWindow.focus();
  });
  app.on("window-all-closed", () => {
    if (shouldQuitAfterAllWindowsClosed(process.platform)) app.quit();
  });
  app.on("before-quit", (event) => {
    desktopQuitting = true;
    cancelHostRestart();
    rememberCurrentRendererNavigation();
    if (hostShutdownPrepared || javaHost === undefined) return;
    event.preventDefault();
    void terminateJavaHost().then(() => {
      hostShutdownPrepared = true;
      app.quit();
    }, (cause) => {
      desktopQuitting = false;
      reportJavaHostStopFailure(cause);
    });
  });

  try {
    const workspaceSelection = await selectInitialWorkspace();
    smokeMetric("startup-workspace-ready-ms", performance.now() - smokeProcessStartedAt);
    if (workspaceSelection === undefined) {
      app.quit();
      return;
    }
    const workspace = workspaceSelection.path;
    activeWorkspace = workspace;
    const product = await prepareProductStartup();
    if (product.onboardingRequired) {
      const onboardingAccepted = await showOnboarding();
      if (DESKTOP_SMOKE_MODE === "onboarding") {
        app.quit();
        return;
      }
      if (!onboardingAccepted) {
        app.quit();
        return;
      }
    }
    mainWindow = createWindow();
    if (DESKTOP_SMOKE_MODE === "window-geometry") {
      const expected = defaultDesktopWindowBounds(
        screen.getDisplayNearestPoint(screen.getCursorScreenPoint()).workArea,
      );
      const actual = mainWindow.getNormalBounds();
      if (actual.x !== expected.x || actual.y !== expected.y
        || actual.width !== expected.width || actual.height !== expected.height) {
        throw new Error(
          `Desktop window geometry drifted: expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`,
        );
      }
      smokeTrace("window-geometry-ready");
      app.quit();
      return;
    }
    if (workspaceSelection.remember) rememberRecentWorkspace(workspace);
    if (developmentRenderer !== undefined) {
      await mainWindow.loadURL(developmentRenderer.url);
    } else {
      await mainWindow.loadURL(desktopStartupSurfaceUrl(
        nativeProductLocale,
        nativeTheme.shouldUseDarkColors,
        basename(workspace),
      ));
      smokeTrace("startup-surface-loaded");
      smokeMetric("startup-surface-ready-ms", performance.now() - smokeProcessStartedAt);
      const host = await launchWithCredentialRecovery(
        () => launchJavaHost(workspace, product.configuration),
        recoverDesktopCredential,
        () => launchJavaHost(workspace),
      );
      if (host === undefined) {
        app.quit();
        return;
      }
      smokeMetric("startup-java-host-ready-ms", performance.now() - smokeProcessStartedAt);
      await loadJavaRenderer(mainWindow, host, workspaceSelection.sessionId);
      smokeMetric("startup-renderer-loaded-ms", performance.now() - smokeProcessStartedAt);
    }
    smokeTrace("renderer-loaded");
  } catch (cause) {
    const detail = cause instanceof Error ? cause.message : "Desktop startup failed";
    reportNativeDiagnostic("startup", detail);
    process.exitCode = 1;
    if (!DESKTOP_SMOKE) {
      await dialog.showMessageBox({
        type: "error",
        title: desktopCopy(cause instanceof DesktopCredentialStoreAccessError
          ? "credentialRecoveryTitle" : "startupFailed"),
        message: desktopCopy(cause instanceof DesktopCredentialStoreAccessError
          ? "credentialRecoveryFailedMessage" : "startupFailedMessage"),
      });
    } else {
      process.stderr.write(`${detail}\n`);
    }
    app.quit();
  }
}

function createWindow(): BrowserWindow {
  const displays = screen.getAllDisplays();
  const restored = readDesktopWindowState(
    desktopWindowStateFile(),
    displays.map((display) => display.workArea),
  );
  const initial = restored ?? defaultDesktopWindowBounds(
    screen.getDisplayNearestPoint(screen.getCursorScreenPoint()).workArea,
  );
  const window = new BrowserWindow({
    x: initial.x,
    y: initial.y,
    width: initial.width,
    height: initial.height,
    minWidth: 960,
    minHeight: 640,
    title: "Longo Code",
    show: false,
    ...desktopWindowChrome(process.platform, nativeTheme.shouldUseDarkColors),
    webPreferences: {
      preload: join(moduleDirectory, "preload.cjs"),
      // Java issues a per-process session cookie on a random loopback port.
      // Keeping it in a non-persistent Electron partition matches that lifetime
      // and prevents product authentication material entering browser storage.
      partition: "longo-product",
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });
  if (restored?.maximized === true) window.maximize();
  configureRendererSessionSecurity(
    window.webContents.session,
    window.webContents,
    () => activeRendererOrigin,
  );
  window.on("close", (event) => {
    persistDesktopWindowState(window);
    if (desktopWindowCloseAction(process.platform, desktopQuitting) === "hide") {
      event.preventDefault();
      window.hide();
    }
  });
  const readyAction = desktopWindowReadyAction(DESKTOP_SMOKE, DESKTOP_SMOKE_MODE);
  if (readyAction !== "keep-hidden") {
    window.once("ready-to-show", () => {
      window.show();
    });
  }
  if (DESKTOP_SMOKE) {
    window.webContents.on("console-message", (event) => {
      smokeTrace(`renderer-console:${event.level}:${boundedDiagnostic(event.message)}`);
    });
  }
  window.webContents.setWindowOpenHandler(({ url }) => {
    if (isHttpUrl(url)) void shell.openExternal(url);
    return { action: "deny" };
  });
  window.webContents.on("will-navigate", (event, url) => {
    if (!isOwnedRendererUrl(url)) event.preventDefault();
  });
  window.webContents.on("will-attach-webview", (event) => event.preventDefault());
  window.webContents.on("did-navigate-in-page", (_event, url, isMainFrame) => {
    if (isMainFrame) rememberRendererNavigation(url);
  });
  window.webContents.on("did-fail-load", (_event, errorCode, errorDescription, _url, isMainFrame) => {
    if (DESKTOP_SMOKE) {
      smokeTrace(`renderer-load-failed:${String(errorCode)}:${boundedDiagnostic(errorDescription)}`);
      return;
    }
    if (isActionableRendererLoadFailure(errorCode, isMainFrame)) {
      void showRendererRecovery(window, "load", `${String(errorCode)} · ${errorDescription}`)
        .catch(() => smokeTrace("renderer-recovery-dialog-failed"));
    }
  });
  window.webContents.on("render-process-gone", (_event, details) => {
    if (DESKTOP_SMOKE) {
      smokeTrace("renderer-gone");
      if (DESKTOP_SMOKE_MODE === "renderer-crash" || DESKTOP_SMOKE_MODE === "active-run-crash") {
        if (!scheduleRendererAutoRecovery(window, details.reason)) {
          smokeTrace(`renderer-auto-recovery-denied:${details.reason}`);
          process.exitCode = 1;
          app.quit();
          return;
        }
        smokeRendererCrashObserved = true;
        smokeRendererGeneration += 1;
      }
      return;
    }
    if (scheduleRendererAutoRecovery(window, details.reason)) return;
    void showRendererRecovery(window, "terminated", `${details.reason} · ${String(details.exitCode)}`)
      .catch(() => smokeTrace("renderer-recovery-dialog-failed"));
  });
  window.on("unresponsive", () => {
    if (!DESKTOP_SMOKE) {
      void showRendererRecovery(window, "unresponsive", "Chromium did not respond")
        .catch(() => smokeTrace("renderer-recovery-dialog-failed"));
    }
  });
  return window;
}

function scheduleRendererAutoRecovery(window: BrowserWindow, reason: string): boolean {
  if (!rendererAutoRecovery.admit(reason, Date.now())) return false;
  setTimeout(() => {
    if (!window.isDestroyed() && !desktopQuitting) window.webContents.reload();
  }, RENDERER_AUTO_RECOVERY_DELAY_MS).unref();
  return true;
}

function desktopWindowStateFile(): string {
  return join(app.getPath("userData"), "window-state.json");
}

function persistDesktopWindowState(window: BrowserWindow): void {
  if (window.isDestroyed()) return;
  try {
    const bounds = window.getNormalBounds();
    writeDesktopWindowState(desktopWindowStateFile(), {
      ...bounds,
      maximized: window.isMaximized(),
    });
  } catch {
    smokeTrace("window-state-write-failed");
  }
}

async function showRendererRecovery(
  window: BrowserWindow,
  kind: RendererFailureKind,
  detail: string,
): Promise<void> {
  if (rendererRecoveryDialogOpen || desktopQuitting || window.isDestroyed()) return;
  rendererRecoveryDialogOpen = true;
  try {
    reportNativeDiagnostic(`renderer-${kind}`, detail);
    const plan = rendererRecoveryPlan(kind);
    const labels: Record<RendererRecoveryAction, string> = {
      reload: desktopCopy("reloadInterface"),
      wait: desktopCopy("keepWaiting"),
      quit: desktopCopy("quitApplication"),
    };
    const title = kind === "load"
      ? desktopCopy("rendererLoadFailed")
      : kind === "terminated"
        ? desktopCopy("rendererTerminated")
        : desktopCopy("rendererUnresponsive");
    const result = await dialog.showMessageBox(window, {
      type: plan.severity,
      title,
      message: title,
      detail: desktopCopy("rendererRecoveryMessage"),
      buttons: plan.actions.map((action) => labels[action]),
      defaultId: plan.actions.indexOf(plan.defaultAction),
      cancelId: plan.actions.indexOf(plan.cancelAction),
      noLink: true,
    });
    const action = plan.actions[result.response] ?? plan.cancelAction;
    if (action === "reload" && !window.isDestroyed()) window.webContents.reload();
    if (action === "quit") app.quit();
  } finally {
    rendererRecoveryDialogOpen = false;
  }
}

function armSmokeRendererDeadline(
  window: BrowserWindow,
  javaDiagnostics: JavaHostDiagnostics,
): void {
  if (!DESKTOP_SMOKE) return;
  const deadlineMs = DESKTOP_SMOKE_MODE === "daily-workflow"
    ? 75_000
    : DESKTOP_SMOKE_MODE === "active-host-crash" || DESKTOP_SMOKE_MODE === "provider-unknown-recovery"
      ? 40_000 : 20_000;
  smokeRendererDeadline.arm(deadlineMs, (generation) => {
    if (!smokeRendererDeadline.isCurrent(generation) || window.isDestroyed()) return;
    void window.webContents.executeJavaScript(`({
      lang: document.documentElement.lang,
      fatal: document.querySelector(".fatal")?.textContent ?? "",
      rootChildren: document.querySelector("#root")?.childElementCount ?? -1,
      readyState: document.readyState,
      startupShell: document.querySelector('.startup-shell') !== null,
      requests: ['/_bootstrap', '/_session', '/bootstrap.js'].map((path) => {
        const entry = performance.getEntriesByName(location.origin + path).at(-1);
        return { path, completed: entry !== undefined, duration: entry ? Math.round(entry.duration) : null,
          status: entry?.responseStatus };
      }),
      origin: location.origin,
      selected: document.querySelector('[data-session-selected="true"]')?.textContent?.trim().slice(0, 240) ?? "",
      phases: [...document.querySelectorAll('[data-session-phase]')].map((node) => ({
        phase: node.getAttribute('data-session-phase'),
        attention: node.getAttribute('data-session-attention')
      })),
      recoveryActions: [...document.querySelectorAll('button')]
        .map((button) => button.textContent?.trim() ?? '')
        .filter((text) => /恢复|Recovery|resume/u.test(text))
        .slice(0, 12)
    })`).then((diagnostic: unknown) => {
      smokeTrace(`renderer-timeout:${boundedDiagnostic(JSON.stringify(diagnostic))}`);
      const hostDiagnostic = javaDiagnostics.render();
      if (hostDiagnostic.length > 0) {
        smokeTrace(`java-diagnostics:${boundedDiagnostic(hostDiagnostic)}`);
      }
    }).catch((cause: unknown) => {
      smokeTrace(`renderer-timeout-diagnostic:${boundedDiagnostic(
        cause instanceof Error ? cause.message : String(cause),
      )}`);
    }).finally(() => {
      if (!smokeRendererDeadline.settle(generation)) return;
      process.exitCode = 1;
      app.quit();
    });
  });
}

function clearSmokeRendererDeadline(): void {
  smokeRendererDeadline.settle();
}

async function loadJavaRenderer(
  window: BrowserWindow,
  host: JavaHostInstance,
  initialSessionId?: string,
): Promise<void> {
  const location = javaRendererLocation(host.startup, initialSessionId);
  // Rotate the IPC/navigation fence before navigating. The old Renderer loses
  // native authority as soon as a replacement Java Host becomes authoritative.
  activeRendererOrigin = location.origin;
  clearSmokeRendererDeadline();
  armSmokeRendererDeadline(window, host.diagnostics);
  try {
    await window.loadURL(location.url);
  } catch (cause) {
    clearSmokeRendererDeadline();
    throw javaRendererLoadFailure(cause);
  }
}

function isOwnedRendererUrl(url: string): boolean {
  const origin = activeRendererOrigin;
  return origin !== undefined && isOwnedJavaRendererUrl(url, origin);
}

interface RendererNavigationHint {
  readonly sessionId?: string;
}

function rendererNavigationHint(url: string): RendererNavigationHint | undefined {
  const origin = activeRendererOrigin;
  if (origin === undefined || !isOwnedJavaRendererUrl(url, origin)) return undefined;
  const sessionId = ownedJavaRendererSessionId(url, origin);
  return sessionId === undefined ? Object.freeze({}) : Object.freeze({ sessionId });
}

function currentRendererNavigationHint(): RendererNavigationHint | undefined {
  const window = mainWindow;
  if (window === undefined || window.isDestroyed() || window.webContents.isDestroyed()) return undefined;
  try {
    return rendererNavigationHint(window.webContents.getURL());
  } catch {
    return undefined;
  }
}

function rememberRendererNavigation(url: string): void {
  const workspace = activeWorkspace;
  const hint = rendererNavigationHint(url);
  if (workspace !== undefined && hint !== undefined) {
    rememberRecentWorkspace(workspace, hint.sessionId);
  }
}

function rememberCurrentRendererNavigation(): void {
  const workspace = activeWorkspace;
  const hint = currentRendererNavigationHint();
  if (workspace !== undefined && hint !== undefined) {
    rememberRecentWorkspace(workspace, hint.sessionId);
  }
}

interface JavaHostLaunch {
  readonly executable: string;
  readonly arguments: readonly string[];
}

interface JavaHostInstance {
  readonly child: ChildProcessWithoutNullStreams;
  readonly startup: JavaHostStartupFrame;
  readonly diagnostics: JavaHostDiagnostics;
}

async function spawnJavaHost(
  launch: JavaHostLaunch,
  workspace: string,
  configuration?: ProductConfigurationView,
): Promise<ChildProcessWithoutNullStreams> {
  const environment = await javaHostProcessEnvironment(workspace, configuration);
  return spawn(launch.executable, launch.arguments, {
    cwd: workspace,
    // Give the POSIX Product Host tree its own group so Electron can reap Java
    // after the Bun standalone supervisor exits.
    detached: process.platform !== "win32",
    shell: false,
    windowsHide: true,
    stdio: ["pipe", "pipe", "pipe"],
    env: environment,
  });
}

function withHostCleanupFailure(cause: unknown, cleanupFailure: unknown): AggregateError {
  const primaryDetail = cause instanceof Error ? cause.message : "Java Host operation failed";
  const cleanupDetail = cleanupFailure instanceof Error
    ? cleanupFailure.message : "The previous Java Host has not stopped";
  return new AggregateError(
    [cause, cleanupFailure],
    `${primaryDetail}\nJava Host cleanup could not be confirmed: ${cleanupDetail}`,
    { cause },
  );
}

async function launchJavaHost(
  workspace: string,
  configuration?: ProductConfigurationView,
): Promise<JavaHostInstance> {
  const child = await spawnJavaHost(resolveJavaHostLaunch(), workspace, configuration);
  javaHost = child;
  smokeTrace("product-launched");
  const diagnostics = new JavaHostDiagnostics();
  try {
    const startup = await waitForStartupFrame(child, diagnostics);
    javaHostRuntimePids.set(child, startup.pid);
    javaHostEndpoints.set(child, { port: startup.port, epoch: startup.epoch, capability: startup.capability });
    if (DESKTOP_SMOKE_MODE === "owner-exit") {
      process.stdout.write(`[desktop-owner-pid] ${String(startup.pid)}\n`);
    }
    if (javaHost !== child) {
      throw new Error("Java Host launch was superseded");
    }
    observeJavaHost(child, diagnostics);
    smokeTrace("java-startup-frame");
    return Object.freeze({ child, startup, diagnostics });
  } catch (cause) {
    try {
      await terminateOwnedJavaHost(child);
    } catch (stopFailure) {
      throw withHostCleanupFailure(cause, stopFailure);
    }
    throw cause;
  }
}

function observeJavaHost(
  child: ChildProcessWithoutNullStreams,
  diagnostics: JavaHostDiagnostics,
): void {
  let observed = false;
  const onExit = (code: number | null, signal: NodeJS.Signals | null) => {
    if (observed) return;
    observed = true;
    if (javaHost !== child) return;
    const retained = diagnostics.render();
    const reason = `Java Host exited unexpectedly (${code === null ? "no exit code" : `code ${String(code)}`}${signal === null ? "" : `, signal ${signal}`})`
      + (retained.length === 0 ? "" : `: ${retained}`);
    // Wait for the Java grandchild to release its Run lease before replacing its exited launcher.
    void terminateOwnedJavaHost(child).then(() => {
      if (!hostTransitioning) scheduleJavaHostRestart(reason);
    }, reportJavaHostStopFailure);
  };
  child.once("exit", onExit);
  if (child.exitCode !== null || child.signalCode !== null) {
    child.off("exit", onExit);
    onExit(child.exitCode, child.signalCode);
  }
}

async function recoverDesktopCredential(
  failure: DesktopCredentialStoreAccessError,
): Promise<boolean> {
  if (DESKTOP_SMOKE) throw failure;
  const choice = await dialog.showMessageBox({
    type: "warning",
    title: desktopCopy("credentialRecoveryTitle"),
    message: desktopCopy("credentialRecoveryMessage"),
    detail: desktopCopy("credentialRecoveryDetail"),
    buttons: [desktopCopy("credentialRecoverySetup"), desktopCopy("quitApplication")],
    defaultId: 0,
    cancelId: 1,
  });
  if (choice.response !== 0) return false;
  const configuration = await getProductConfiguration();
  if (!configuration.supported || configuration.value === null) {
    throw new Error("Saved Product configuration is unavailable during credential recovery");
  }
  // Keep the saved Provider/model/endpoint, but require an explicit replacement key.
  initialOnboardingConfiguration = supported({ ...configuration.value, credentialConfigured: false });
  return showOnboarding();
}

async function showOnboarding(): Promise<boolean> {
  if (onboardingWindow !== undefined || finishOnboarding !== undefined) {
    throw new Error("Longo onboarding is already active");
  }
  onboardingOfflineContinuationAllowed = false;
  const display = screen.getDisplayNearestPoint(screen.getCursorScreenPoint());
  const bounds = onboardingWindowBounds(display.workArea);
  const window = new BrowserWindow({
    x: bounds.x,
    y: bounds.y,
    width: bounds.width,
    height: bounds.height,
    minWidth: bounds.minWidth,
    minHeight: bounds.minHeight,
    resizable: true,
    maximizable: false,
    fullscreenable: false,
    title: desktopCopy("setupTitle"),
    backgroundColor: nativeTheme.shouldUseDarkColors ? "#0c0f0d" : "#f3f4f1",
    show: false,
    webPreferences: {
      preload: join(moduleDirectory, "onboarding-preload.cjs"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });
  onboardingWindow = window;
  window.webContents.setWindowOpenHandler(() => ({ action: "deny" }));
  window.webContents.on("will-navigate", (event, url) => {
    if (url !== onboardingUrl()) event.preventDefault();
  });
  window.once("ready-to-show", () => window.show());
  const accepted = new Promise<boolean>((resolvePromise) => {
    let settled = false;
    finishOnboarding = (value) => {
      if (settled) return;
      settled = true;
      finishOnboarding = undefined;
      resolvePromise(value);
    };
    window.once("closed", () => {
      onboardingWindow = undefined;
      onboardingOfflineContinuationAllowed = false;
      initialOnboardingConfiguration = undefined;
      finishOnboarding?.(false);
    });
  });
  if (isProviderOnboardingSmoke()) {
    onboardingSmokeHydrationReadAttempts = 0;
    onboardingSmokeHydrationGate = createSmokeGate();
  }
  await window.loadURL(onboardingUrl());
  if (DESKTOP_SMOKE) {
    window.setSize(bounds.minWidth, bounds.minHeight);
    const compactLayout: unknown = await window.webContents.executeJavaScript(`new Promise((resolve) => {
      requestAnimationFrame(() => requestAnimationFrame(() => {
        const action = document.querySelector('#save');
        if (!(action instanceof HTMLButtonElement)) {
          return resolve({
            ready: false,
            reason: 'save action missing',
            location: window.location.href,
            title: document.title,
            body: (document.body?.innerText ?? '').slice(0, 512),
            html: document.documentElement?.outerHTML.slice(0, 512) ?? '',
          });
        }
        action.scrollIntoView({ block: 'end' });
        requestAnimationFrame(() => {
          const rect = action.getBoundingClientRect();
          resolve({
            ready:
            document.documentElement.scrollWidth <= window.innerWidth
            && document.body.scrollWidth <= window.innerWidth
            && rect.top >= 0 && rect.bottom <= window.innerHeight
            && rect.left >= 0 && rect.right <= window.innerWidth,
            viewport: { width: window.innerWidth, height: window.innerHeight },
            document: {
              clientWidth: document.documentElement.clientWidth,
              scrollWidth: document.documentElement.scrollWidth,
              scrollHeight: document.documentElement.scrollHeight,
            },
            body: { scrollWidth: document.body.scrollWidth, scrollHeight: document.body.scrollHeight },
            action: { top: rect.top, right: rect.right, bottom: rect.bottom, left: rect.left },
          });
        });
      }));
    })`, true);
    if (compactLayout === null || typeof compactLayout !== "object"
      || !("ready" in compactLayout) || compactLayout.ready !== true) {
      throw new Error(
        `Compact onboarding actions are not reachable without horizontal overflow: ${JSON.stringify(compactLayout)}`,
      );
    }
  }
  if (DESKTOP_SMOKE_MODE === "onboarding") {
    const expectedIntro = process.platform === "win32" ? "introWindows" : "intro";
    const ready = await window.webContents.executeJavaScript(`Boolean(
      window.longoOnboarding
      && document.querySelector('#setup-form')
      && document.querySelector('#setup-intro')?.dataset.i18n === ${JSON.stringify(expectedIntro)}
      && document.querySelector('#api-key')?.getAttribute('aria-describedby')?.split(' ').includes('setup-intro')
        === ${process.platform === "win32"}
      && document.querySelector('input[value="deepseek-flash"]')
      && document.querySelector('input[value="deepseek-v4-flash"]')
      && document.querySelector('input[value="deepseek-v4-pro"]')
    )`, true);
    if (ready !== true) throw new Error("Packaged onboarding surface is incomplete");
    smokeTrace("onboarding-ready");
    window.close();
  } else if (DESKTOP_SMOKE_MODE === "onboarding-provider-ready"
    || DESKTOP_SMOKE_MODE === "onboarding-provider-rejected"
    || DESKTOP_SMOKE_MODE === "onboarding-provider-offline") {
    const hydrationGate = onboardingSmokeHydrationGate;
    const hydrationLocked = await window.webContents.executeJavaScript(`(() => {
      const form = document.querySelector('#setup-form');
      const input = document.querySelector('#api-key');
      const save = document.querySelector('#save');
      const provider = document.querySelector('input[name="provider"]');
      const status = document.querySelector('#status');
      return form instanceof HTMLFormElement && form.getAttribute('aria-busy') === 'true'
        && input instanceof HTMLInputElement && input.disabled
        && save instanceof HTMLButtonElement && save.disabled
        && provider instanceof HTMLInputElement && provider.disabled
        && status instanceof HTMLElement && status.dataset.tone === 'progress';
    })()`, true);
    hydrationGate?.release();
    onboardingSmokeHydrationGate = undefined;
    if (hydrationLocked !== true) {
      throw new Error("Provider onboarding accepted configuration input before secure hydration settled");
    }
    smokeTrace("onboarding-provider-hydration-locked");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const form = document.querySelector('#setup-form');
      const input = document.querySelector('#api-key');
      const save = document.querySelector('#save');
      const retry = document.querySelector('#retry-load');
      const status = document.querySelector('#status');
      return form instanceof HTMLFormElement && form.getAttribute('aria-busy') === 'false'
        && input instanceof HTMLInputElement && input.disabled
        && save instanceof HTMLButtonElement && save.disabled
        && retry instanceof HTMLButtonElement && !retry.hidden && !retry.disabled
        && (!document.hasFocus() || document.activeElement === retry)
        && status instanceof HTMLElement && status.dataset.tone === 'error';
    })()`, true), "recoverable onboarding hydration failure", 5_000);
    smokeTrace("onboarding-provider-hydration-retry-ready");
    await window.webContents.executeJavaScript(`(() => {
      const retry = document.querySelector('#retry-load');
      if (!(retry instanceof HTMLButtonElement) || retry.hidden || retry.disabled) return false;
      retry.click();
      return true;
    })()`, true).then((clicked: unknown) => {
      if (clicked !== true) throw new Error("Provider onboarding hydration could not be retried");
    });
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const form = document.querySelector('#setup-form');
      const input = document.querySelector('#api-key');
      const save = document.querySelector('#save');
      const provider = document.querySelector('input[name="provider"]');
      return form instanceof HTMLFormElement && form.getAttribute('aria-busy') === 'false'
        && input instanceof HTMLInputElement && !input.disabled
        && save instanceof HTMLButtonElement && !save.disabled
        && provider instanceof HTMLInputElement && !provider.disabled
        && (!document.hasFocus() || document.activeElement === input);
    })()`, true), "secure onboarding hydration", 5_000);
    smokeTrace("onboarding-provider-hydrated");
    const credential = process.env.LONGO_DESKTOP_SMOKE_API_KEY;
    if (credential === undefined || credential.length === 0 || credential.length > 16_384) {
      throw new Error("Provider onboarding smoke requires one bounded credential canary");
    }
    await window.webContents.executeJavaScript(`(() => {
      const input = document.querySelector('#api-key');
      const form = document.querySelector('#setup-form');
      if (!(input instanceof HTMLInputElement) || !(form instanceof HTMLFormElement)) return false;
      input.value = ${JSON.stringify(credential)};
      form.requestSubmit();
      return true;
    })()`, true).then((submitted: unknown) => {
      if (submitted !== true) throw new Error("Provider onboarding smoke could not submit setup");
      smokeTrace("onboarding-provider-submitted");
    });
  }
  return accepted;
}

interface ProductStartup {
  readonly onboardingRequired: boolean;
  readonly configuration?: ProductConfigurationView;
}

async function prepareProductStartup(): Promise<ProductStartup> {
  // Provider smoke owns a deterministic hydration barrier and deliberately
  // performs its configuration read from the Onboarding Renderer.
  if (isProviderOnboardingSmoke()) return { onboardingRequired: true };
  if (productEnvironmentConfiguration() !== undefined) return { onboardingRequired: false };
  // The direct Java Host development fallback cannot persist Product
  // configuration. Keep that explicit environment-driven path usable.
  if (resolveConfigurationLaunch("show", []) === undefined) return { onboardingRequired: false };
  const configuration = await getProductConfiguration();
  if (configuration.supported && configuration.value !== null
    && configuration.value.credentialConfigured) {
    // Java has already selected this launch's Provider and model. Read the key
    // at spawn time, but avoid a second configuration JVM before the Host starts.
    return { onboardingRequired: false, configuration: configuration.value };
  }
  // Reuse the startup decision as the first Renderer hydration result. This
  // avoids launching a second short-lived Java configuration process while
  // keeping the Onboarding Renderer free of Product authority.
  initialOnboardingConfiguration = configuration;
  return { onboardingRequired: true };
}

function onboardingUrl(): string {
  return ONBOARDING_URL;
}

interface InitialWorkspaceSelection {
  readonly path: string;
  readonly remember: boolean;
  readonly sessionId?: string;
}

async function selectInitialWorkspace(): Promise<InitialWorkspaceSelection | undefined> {
  const configured = process.env.LONGO_WORKSPACE?.trim();
  if (configured !== undefined && configured.length > 0) {
    const canonical = canonicalWorkspaceDirectory(configured);
    if (canonical === undefined) throw new Error(
      "LONGO_WORKSPACE must name an existing bounded absolute directory",
    );
    const recent = resolveRecentWorkspaceLaunch(recentWorkspaceStateFile(), canonical);
    return Object.freeze({
      path: canonical,
      remember: false,
      ...(recent?.sessionId == null ? {} : { sessionId: recent.sessionId }),
    });
  }
  if (DESKTOP_SMOKE) {
    throw new Error("Desktop smoke requires an explicit isolated LONGO_WORKSPACE");
  }
  const recent = readRecentWorkspaces(recentWorkspaceStateFile())[0];
  if (recent !== undefined) return Object.freeze({
    path: recent.path,
    remember: false,
    ...(recent.sessionId === null ? {} : { sessionId: recent.sessionId }),
  });
  const selected = await showWorkspacePicker();
  return selected === undefined
    ? undefined
    : Object.freeze({ path: selected, remember: true });
}

async function showWorkspacePicker(
  owner?: BrowserWindow,
  defaultPath?: string,
): Promise<string | undefined> {
  const options: OpenDialogOptions = {
    title: desktopCopy("selectProjectTitle"),
    buttonLabel: desktopCopy("openProject"),
    properties: ["openDirectory", "createDirectory"],
    ...(defaultPath === undefined ? {} : { defaultPath }),
  };
  while (true) {
    const result = owner === undefined
      ? await dialog.showOpenDialog(options)
      : await dialog.showOpenDialog(owner, options);
    if (result.canceled) return undefined;
    const selected = canonicalWorkspaceDirectory(result.filePaths[0]);
    if (selected !== undefined) return selected;
    const message: Electron.MessageBoxOptions = {
      type: "warning",
      title: desktopCopy("openProjectFailed"),
      message: desktopCopy("openProjectFailedMessage"),
      buttons: [desktopCopy("openProject")],
      defaultId: 0,
      noLink: true,
    };
    if (owner === undefined) await dialog.showMessageBox(message);
    else await dialog.showMessageBox(owner, message);
  }
}

async function switchWorkspace(workspace: string, initialSessionId?: string): Promise<boolean> {
  if (developmentRenderer !== undefined) return false;
  if (switchingWorkspace || hostTransitioning || hostRestartInFlight || desktopQuitting) return false;
  const canonical = canonicalWorkspaceDirectory(workspace);
  if (canonical !== undefined && canonical === activeWorkspace) return true;
  switchingWorkspace = true;
  hostTransitioning = true;
  sendWorkspaceTransition({ status: "started" });
  cancelHostRestart();
  hostRestartFailureTimes = [];
  let recoveryReason = "Workspace transition did not leave a running Java Host";
  let switched = false;
  const previousWorkspace = activeWorkspace;
  const previousNavigation = currentRendererNavigationHint();
  try {
    if (canonical === undefined) throw new Error("Selected workspace is no longer available");
    const ownedHost = javaHost;
    if (ownedHost !== undefined) {
      const endpoint = javaHostEndpoints.get(ownedHost);
      if (endpoint === undefined || mainWindow === undefined) throw new Error(desktopCopy("workspaceSwitchUnavailable"));
      const permit = await requestIdleHostShutdown(endpoint, mainWindow.webContents.session.fetch.bind(mainWindow.webContents.session));
      if (!permit.supported) throw new Error(desktopCopy(permit.reason === "desktop.productRestartBusy"
        ? "workspaceSwitchBusy" : "workspaceSwitchUnavailable"));
      if (javaHost !== ownedHost) throw new Error(desktopCopy("workspaceSwitchUnavailable"));
    }
    await terminateJavaHost();
    const host = await launchJavaHost(canonical);
    activeWorkspace = canonical;
    // A workspace that was authoritative in this process is already trusted,
    // even when startup selected it through an explicit environment override.
    // Retain it only after the replacement Host starts successfully so Java's
    // cross-project catalog never exposes a visible task that the thin shell
    // then refuses to reopen.
    if (previousWorkspace !== undefined && previousWorkspace !== canonical) {
      rememberRecentWorkspace(previousWorkspace, previousNavigation?.sessionId);
    }
    rememberRecentWorkspace(canonical, initialSessionId);
    if (mainWindow !== undefined) await loadJavaRenderer(mainWindow, host, initialSessionId);
    switched = true;
  } catch (cause) {
    const detail = cause instanceof Error ? cause.message : "Workspace switch failed";
    recoveryReason = detail;
    sendWorkspaceTransition({ status: "failed" });
    await dialog.showMessageBox({
      type: "error",
      title: desktopCopy("openProjectFailed"),
      message: desktopCopy("openProjectFailedMessage"),
      detail,
    });
  } finally {
    switchingWorkspace = false;
    hostTransitioning = false;
  }
  if (javaHost === undefined) scheduleJavaHostRestart(recoveryReason);
  return switched;
}

async function restartProduct(
  changeConfiguration?: () => Promise<PlatformResult<void>>,
): Promise<PlatformResult<void>> {
  const workspace = activeWorkspace;
  const window = mainWindow;
  if (workspace === undefined || window === undefined) return unsupported("desktop.productRestartUnavailable");
  if (hostTransitioning || switchingWorkspace || hostRestartInFlight || desktopQuitting) return unsupported("desktop.productRestartBusy");
  hostTransitioning = true;
  cancelHostRestart();
  hostRestartFailureTimes = [];
  const navigation = currentRendererNavigationHint();
  let recoveryReason = "Product restart did not leave a running Java Host";
  try {
    return await runHostConfigurationTransition({
      stop: async () => {
        const ownedHost = javaHost;
        if (ownedHost !== undefined) {
          const endpoint = javaHostEndpoints.get(ownedHost);
          if (endpoint === undefined) return unsupported("desktop.productRestartUnavailable");
          const permit = await requestIdleHostShutdown(endpoint, window.webContents.session.fetch.bind(window.webContents.session));
          if (!permit.supported) return permit;
          if (javaHost !== ownedHost) return unsupported("desktop.productRestartBusy");
        }
        await terminateJavaHost();
        await mainWindow?.loadURL(desktopStartupSurfaceUrl(
          nativeProductLocale,
          nativeTheme.shouldUseDarkColors,
          basename(workspace),
        ));
        return supported(undefined);
      },
      change: changeConfiguration ?? (async () => supported(undefined)),
      restart: async () => {
        const product = changeConfiguration === undefined ? undefined : await prepareProductStartup();
        if (product?.onboardingRequired) {
          mainWindow?.hide();
          if (!await showOnboarding()) {
            app.quit();
            return supported(undefined);
          }
        }
        const host = await launchJavaHost(workspace, product?.configuration);
        if (mainWindow !== undefined) await loadJavaRenderer(mainWindow, host, navigation?.sessionId);
        if (changeConfiguration !== undefined) mainWindow?.show();
        return supported(undefined);
      },
    });
  } catch (cause) {
    const detail = cause instanceof Error ? cause.message : "Product restart failed";
    recoveryReason = detail;
    reportNativeDiagnostic("product-restart", detail);
    await dialog.showMessageBox({
      type: "error",
      title: desktopCopy("startupFailed"),
      message: desktopCopy("startupFailedMessage"),
    });
    return unsupported("desktop.productRestartUnavailable");
  } finally {
    hostTransitioning = false;
    if (javaHost === undefined && !desktopQuitting) scheduleJavaHostRestart(recoveryReason);
  }
}

/** Downloads without stopping work, then closes the exact Java admission owner before installer handoff. */
async function installAvailableUpdate(): Promise<PlatformResult<void>> {
  if (updateOperationInFlight || hostTransitioning || switchingWorkspace
    || hostRestartInFlight || desktopQuitting) return unsupported("desktop.productRestartBusy");
  updateOperationInFlight = true;
  let ownsTransition = false;
  let handedOff = false;
  let installerFailed = false;
  const release = () => {
    const owned = ownsTransition;
    if (owned) {
      ownsTransition = false;
      hostTransitioning = false;
    }
    updateOperationInFlight = false;
    if (owned && javaHost === undefined && !desktopQuitting) {
      scheduleJavaHostRestart("Desktop update installation did not complete");
    }
  };
  const installationFailed = () => {
    installerFailed = true;
    release();
  };
  try {
    // Let the updater validate its cached candidate for the selected release.
    const autoUpdater = getDesktopUpdater();
    await autoUpdater.downloadUpdate();
    // A task or another lifecycle operation may have started during download.
    // Only Java can atomically test idleness and close subsequent admission.
    if (hostTransitioning || switchingWorkspace || hostRestartInFlight || desktopQuitting) {
      return unsupported("desktop.productRestartBusy");
    }
    const ownedHost = javaHost;
    const window = mainWindow;
    if (ownedHost === undefined || window === undefined) return unsupported("desktop.productRestartUnavailable");
    const endpoint = javaHostEndpoints.get(ownedHost);
    if (endpoint === undefined) return unsupported("desktop.productRestartUnavailable");
    hostTransitioning = true;
    ownsTransition = true;
    cancelHostRestart();
    const permit = await requestIdleHostShutdown(endpoint, window.webContents.session.fetch.bind(window.webContents.session));
    if (!permit.supported) return permit;
    if (javaHost !== ownedHost) return unsupported("desktop.productRestartBusy");
    await terminateOwnedJavaHost(ownedHost);
    // macOS may finish a second native download after quitAndInstall returns.
    // Keep the stopped Host owned until quit or the updater reports failure.
    autoUpdater.once("error", installationFailed);
    autoUpdater.quitAndInstall(false, true);
    if (installerFailed) return unsupported("desktop.updateInstallFailed");
    handedOff = true;
    return supported(undefined);
  } catch {
    return unsupported("desktop.updateInstallFailed");
  } finally {
    if (!handedOff) {
      configuredUpdater?.removeListener("error", installationFailed);
      release();
    }
  }
}

function recentWorkspaceStateFile(): string {
  return join(app.getPath("userData"), "workspace-state.json");
}

function nativeLocaleStateFile(): string {
  return join(app.getPath("userData"), "native-locale.json");
}

function rememberNativeLocalePreference(preference: PlatformLocalePreference): void {
  try {
    writeNativeLocalePreference(nativeLocaleStateFile(), preference);
  } catch {
    // Native copy is a best-effort cold-start mirror. Java Product State stays
    // authoritative and will resynchronize the shell after Renderer hydration.
    smokeTrace("native-locale-preference-write-failed");
  }
}

function rememberRecentWorkspace(workspace: string, sessionId?: string): void {
  try {
    writeRecentWorkspace(recentWorkspaceStateFile(), workspace,
      sessionId === undefined ? {} : { sessionId });
  } catch {
    // A launch preference must never take down a healthy Java Host. The next
    // cold start safely falls back to the native picker if this write failed.
    smokeTrace("workspace-preference-write-failed");
  }
}

async function getProductConfiguration(): Promise<PlatformResult<ProductConfigurationView | null>> {
  try {
    const launch = resolveConfigurationLaunch("show", []);
    if (launch === undefined) {
      return unsupported("desktop.productLauncherMissing");
    }
    const shown = await runBoundedCommand(
      launch.executable,
      launch.arguments,
      undefined,
      productCommandEnvironment(),
    );
    if (shown.exitCode !== 0) {
      return unsupported("desktop.productConfigReadFailed");
    }
    if (shown.stdout.trim() === "Longo product is not configured.") {
      return supported(null);
    }
    const decoded = JSON.parse(shown.stdout) as unknown;
    if (!isRecord(decoded) || decoded.schemaVersion !== 1 || !isProductProvider(decoded.provider)) {
      return unsupported("desktop.productConfigUnsupported");
    }
    const provider = decoded.provider;
    if (provider === "deepseek" && (!isDeepSeekModel(decoded.model)
      || !isDeepSeekReasoningEffort(decoded.deepseekReasoningEffort))) {
      return unsupported("desktop.productConfigUnsupported");
    }
    if ((provider === "openai" || provider === "openai-compatible") && !isOpenAiModel(decoded.model)) {
      return unsupported("desktop.productConfigUnsupported");
    }
    if (provider === "zhipu" && !isZhipuModel(decoded.model)) {
      return unsupported("desktop.productConfigUnsupported");
    }
    const baseUrl = provider === "openai-compatible" && typeof decoded.baseUrl === "string"
      && isCompatibleBaseUrl(decoded.baseUrl) ? decoded.baseUrl : "";
    if (provider === "openai-compatible" && baseUrl.length === 0) {
      return unsupported("desktop.productConfigUnsupported");
    }
    const reasoningEffort: ProductConfigurationView["reasoningEffort"] = provider === "deepseek"
      ? decoded.deepseekReasoningEffort as DeepSeekReasoningEffort
      : "";
    return supported({
      provider,
      model: decoded.model as ProductConfigurationView["model"],
      reasoningEffort,
      baseUrl,
      credentialConfigured: await hasProductCredential(provider, baseUrl),
    });
  } catch {
    return unsupported("desktop.productConfigSecureReadFailed");
  }
}

async function listProductProviderConnections(): Promise<PlatformResult<readonly ProductProviderConnectionView[]>> {
  try {
    const connections = await Promise.all(PRODUCT_PROVIDERS.map(async (provider) => {
      const baseUrl = await configuredCredentialEndpoint(provider);
      const environment = environmentCredentialConfigured(provider, baseUrl);
      const available = provider !== "openai-compatible" || baseUrl !== undefined;
      const system = !environment && available && await desktopCredentialStore(provider, baseUrl).has(provider);
      return {
        provider,
        credentialConfigured: environment || system,
        credentialSource: environment ? "environment" as const : system ? "system" as const : "none" as const,
      };
    }));
    return supported(connections);
  } catch (cause) {
    if (cause instanceof DesktopCredentialStoreTimeoutError) {
      return unsupported("desktop.credentialStoreTimedOut");
    }
    return unsupported("desktop.credentialAccessFailed");
  }
}

async function listProductProviderModels(
  input: unknown,
): Promise<PlatformResult<ProductModelCatalogView>> {
  if (!isProductModelCatalogInput(input)) return unsupported("desktop.productModelCatalogInvalid");
  try {
    return supported(await discoverProductModels({
      provider: input.provider,
      ...(input.apiKey.length > 0
        ? { apiKey: input.apiKey }
        : { resolveApiKey: () => productProviderCredential(input.provider, input.baseUrl) }),
      forceRefresh: input.forceRefresh,
      ...(input.baseUrl !== undefined && input.baseUrl.length > 0 ? { baseUrl: input.baseUrl } : {}),
      cacheFile: productModelCatalogFile(app.getPath("userData")),
    }));
  } catch (cause) {
    if (cause instanceof DesktopCredentialStoreTimeoutError) {
      return unsupported("desktop.credentialStoreTimedOut");
    }
    return unsupported("desktop.productModelCatalogFailed");
  }
}

async function productProviderCredential(provider: ProductProvider, baseUrl?: string): Promise<string | undefined> {
  return environmentCredential(process.env, provider, baseUrl) ?? await desktopCredentialStore(provider, baseUrl).read(provider);
}

function environmentCredentialConfigured(provider: ProductProvider, baseUrl?: string): boolean {
  return environmentCredential(process.env, provider, baseUrl) !== undefined;
}

async function hasProductCredential(provider: ProductProvider, baseUrl?: string): Promise<boolean> {
  return environmentCredentialConfigured(provider, baseUrl)
    || await desktopCredentialStore(provider, baseUrl).has(provider);
}

async function configuredCredentialEndpoint(provider: ProductProvider): Promise<string | undefined> {
  if (provider !== "openai-compatible") return undefined;
  const environment = productEnvironmentConfiguration();
  if (environment?.provider === provider) return environment.baseUrl;
  const selected = await getProductConfiguration();
  return selected.supported && selected.value?.provider === provider ? selected.value.baseUrl : undefined;
}

async function saveProductConfiguration(
  input: unknown,
): Promise<PlatformResult<ProductConfigurationView>> {
  if (!isProductConfigurationInput(input)) {
    return unsupported("desktop.productConfigInvalid");
  }
  const baseUrl = input.provider === "openai-compatible" ? input.baseUrl : undefined;
  const credentials = desktopCredentialStore(input.provider, baseUrl);
  try {
    const credentialConfigured = environmentCredentialConfigured(input.provider, baseUrl)
      || await credentials.has(input.provider);
    if (input.apiKey.length === 0 && !credentialConfigured) {
      return unsupported("desktop.credentialMissing");
    }
    if (input.apiKey.length > 0 && !await credentials.available()) {
      return unsupported("desktop.credentialStoreUnavailable");
    }
    const arguments_ = [
      "--provider",
      input.provider,
      "--model",
      input.model,
    ];
    if (input.provider === "deepseek") {
      arguments_.push("--reasoning-effort", input.reasoningEffort);
    }
    if (input.provider === "openai-compatible") {
      arguments_.push("--base-url", input.baseUrl, "--wire-api", "responses");
    }
    const launch = resolveConfigurationLaunch("write", arguments_);
    if (launch === undefined) return unsupported("desktop.productLauncherMissing");
    const expected: ProductConfigurationView = {
      provider: input.provider,
      model: input.model,
      reasoningEffort: input.reasoningEffort,
      // Java ProductConfigurationStore removes trailing endpoint slashes.
      baseUrl: input.provider === "openai-compatible" ? input.baseUrl.replace(/\/+$/u, "") : "",
      credentialConfigured: true,
    };
    return await publishCredentialAndConfiguration({
      ...(input.apiKey.length > 0 ? { replacement: input.apiKey } : {}),
      write: (credential) => credentials.write(input.provider, credential),
      commit: async () => {
        try {
          const configured = await runBoundedCommand(
            launch.executable,
            launch.arguments,
            undefined,
            productCommandEnvironment(),
          );
          if (configured.exitCode === 0) return supported(expected);
        } catch {
          // Publication can precede a lost acknowledgement; observe Java's fact.
        }
        const observed = await getProductConfiguration();
        if (observed.supported && observed.value !== null
          && observed.value.provider === expected.provider
          && observed.value.model === expected.model
          && observed.value.reasoningEffort === expected.reasoningEffort
          && observed.value.baseUrl === expected.baseUrl) {
          return supported(observed.value);
        }
        // A different snapshot cannot prove that an unsettled writer will not publish.
        return unsupported("desktop.productConfigSaveUnknown");
      },
    });
  } catch (cause) {
    if (cause instanceof DesktopCredentialStoreTimeoutError) {
      return unsupported("desktop.credentialStoreTimedOut");
    }
    return unsupported("desktop.productConfigSaveFailed");
  }
}

async function checkProductConfiguration(
  input: unknown,
): Promise<PlatformResult<ProductProviderStatusResult>> {
  if (!isProductConfigurationInput(input)) return unsupported("desktop.productConfigInvalid");
  try {
    const baseUrl = input.provider === "openai-compatible" ? input.baseUrl : undefined;
    const credential = input.apiKey || await productProviderCredential(input.provider, baseUrl);
    if (credential === undefined) return unsupported("desktop.credentialMissing");
    const candidate: ProductConfigurationView = {
      provider: input.provider,
      model: input.model,
      reasoningEffort: input.reasoningEffort,
      baseUrl: input.provider === "openai-compatible" ? input.baseUrl : "",
      credentialConfigured: true,
    };
    const environment = productHostEnvironment(
      process.env,
      candidate,
      { [credentialEnvironmentName(input.provider)]: credential },
      app.getPath("userData"),
      activeWorkspace ?? process.cwd(),
      BUNDLED_PRODUCT_PROVIDERS,
    );
    const launch = resolveProviderStatusLaunch();
    if (launch === undefined) return unsupported("desktop.productLauncherMissing");
    const checked = await runBoundedCommand(
      launch.executable,
      launch.arguments,
      undefined,
      environment,
      LONGO_LOCAL_DIRECTORY_BUILD ? 60_000 : 20_000,
    );
    if (checked.exitCode !== 0) return unsupported("desktop.providerCheckFailed");
    const decoded = decodeProviderStatusResult(checked.stdout);
    if (decoded === undefined || decoded.provider !== input.provider || decoded.model !== input.model) {
      return unsupported("desktop.providerCheckInvalid");
    }
    return supported(decoded);
  } catch (cause) {
    if (cause instanceof DesktopCredentialStoreTimeoutError) {
      return unsupported("desktop.credentialStoreTimedOut");
    }
    return unsupported("desktop.providerCheckFailed");
  }
}

async function removeProductCredential(
  provider: ProductProvider, baseUrl?: string,
): Promise<PlatformResult<void>> {
  if (environmentCredentialConfigured(provider, baseUrl)) {
    return unsupported("desktop.environmentCredentialReadOnly");
  }
  const credentials = desktopCredentialStore(provider, baseUrl);
  try {
    await credentials.remove(provider);
    return supported(undefined);
  } catch {
    return unsupported("desktop.credentialAccessFailed");
  }
}

type DesktopCredentialStore = SecureDesktopCredentialStore | OwnerPrivateDesktopCredentialStore;

function desktopCredentialStore(provider: ProductProvider, baseUrl?: string): DesktopCredentialStore {
  const file = join(app.getPath("userData"), credentialFileName(provider, baseUrl, LONGO_LOCAL_DIRECTORY_BUILD));
  return LONGO_LOCAL_DIRECTORY_BUILD ? new OwnerPrivateDesktopCredentialStore(file)
    : new SecureDesktopCredentialStore(file, safeStorage, process.platform);
}

async function javaHostCredentialEnvironment(
  configuration: ProductConfigurationView,
): Promise<Record<string, string>> {
  const credentialEnvironment: Record<string, string> = {};
  for (const provider of PRODUCT_PROVIDERS) {
    // A compatible Provider also needs its endpoint metadata. That metadata is
    // intentionally scoped to the active configuration, so an inactive custom
    // key alone cannot publish a usable model profile.
    if (provider === "openai-compatible" && configuration.provider !== provider) continue;
    try {
      const credential = await productProviderCredential(provider, configuration.baseUrl);
      if (credential !== undefined) {
        credentialEnvironment[credentialEnvironmentName(provider)] = credential;
      }
    } catch (cause) {
      // A damaged inactive credential must not prevent the configured Provider
      // from starting. Its connection remains absent until the user replaces it.
      if (provider === configuration.provider) throw cause;
    }
  }
  return credentialEnvironment;
}

async function javaHostProcessEnvironment(
  workspace: string,
  selected?: ProductConfigurationView,
): Promise<NodeJS.ProcessEnv> {
  let configuration = productEnvironmentConfiguration() ?? selected;
  if (configuration === undefined) {
    const configured = await getProductConfiguration();
    if (!configured.supported) throw new Error(configured.reason);
    configuration = configured.value ?? {
      provider: "deepseek",
      model: "deepseek-flash",
      reasoningEffort: "auto",
      credentialConfigured: false,
      baseUrl: "",
    };
  }
  const credentials = await javaHostCredentialEnvironment(configuration);
  return productHostEnvironment(
    process.env,
    // A login or logout can finish after onboarding inspected the secure store.
    { ...configuration, credentialConfigured: credentials[credentialEnvironmentName(configuration.provider)] !== undefined },
    credentials,
    app.getPath("userData"),
    workspace,
    BUNDLED_PRODUCT_PROVIDERS,
  );
}

async function terminateJavaHost(): Promise<void> {
  const child = javaHost;
  if (child !== undefined) await terminateOwnedJavaHost(child);
}

async function terminateOwnedJavaHost(child: ChildProcessWithoutNullStreams): Promise<void> {
  await stopHostOwner({
    owner: child,
    currentOwner: () => javaHost,
    stop: terminateJavaHostChild,
    releaseOwner: () => { javaHost = undefined; },
  });
}

function reportJavaHostStopFailure(cause: unknown): void {
  const detail = cause instanceof Error ? cause.message : "The previous Java Host has not stopped";
  reportNativeDiagnostic("host-stop", detail);
  if (!desktopQuitting) dialog.showErrorBox(desktopCopy("startupFailed"), detail);
}

async function terminateJavaHostChild(
  child: ChildProcessWithoutNullStreams,
): Promise<void> {
  child.stdin.destroy();
  if (process.platform === "win32") {
    await terminateWindowsJavaHostTree(child);
    const runtimePid = javaHostRuntimePids.get(child) ?? child.pid;
    if (runtimePid !== undefined && javaHostPidAlive(runtimePid)) {
      throw new Error("The previous Java Host has not stopped");
    }
    return;
  }
  signalJavaHostProcessTree(child, "SIGTERM");
  const startedAt = Date.now();
  let forced = false;
  while (javaHostProcessTreeAlive(child) && Date.now() - startedAt < 7_000) {
    if (!forced && Date.now() - startedAt >= 5_000) {
      forced = true;
      signalJavaHostProcessTree(child, "SIGKILL");
    }
    await new Promise<void>((resolvePromise) => setTimeout(resolvePromise, 50));
  }
  if (javaHostProcessTreeAlive(child)) {
    throw new Error("The previous Java Host process tree has not stopped");
  }
}

async function terminateWindowsJavaHostTree(
  child: ChildProcessWithoutNullStreams,
): Promise<void> {
  const runtimePid = javaHostRuntimePids.get(child);
  const targetPid = runtimePid ?? child.pid;
  if (targetPid !== undefined) {
    const treeKilled = await runWindowsTreeKill(targetPid);
    if (!treeKilled && javaHostPidAlive(targetPid)) {
      try {
        process.kill(targetPid, "SIGKILL");
      } catch {
        // The exact Host process settled between the liveness check and kill.
      }
    }
  }
  if (child.exitCode === null && child.signalCode === null) child.kill("SIGTERM");
  const startedAt = Date.now();
  while ((runtimePid === undefined
    ? child.exitCode === null && child.signalCode === null
    : javaHostPidAlive(runtimePid)) && Date.now() - startedAt < 2_000) {
    await new Promise<void>((resolvePromise) => setTimeout(resolvePromise, 50));
  }
}

function signalJavaHostProcessTree(
  child: ChildProcessWithoutNullStreams,
  signal: NodeJS.Signals,
): boolean {
  const pid = child.pid;
  if (pid === undefined) return false;
  try {
    process.kill(-pid, signal);
    return true;
  } catch (cause) {
    return (cause as NodeJS.ErrnoException).code !== "ESRCH";
  }
}

function javaHostProcessTreeAlive(child: ChildProcessWithoutNullStreams): boolean {
  const pid = child.pid;
  if (pid === undefined) return false;
  try {
    process.kill(-pid, 0);
    return true;
  } catch (cause) {
    return (cause as NodeJS.ErrnoException).code !== "ESRCH";
  }
}

function cancelHostRestart(): void {
  hostLifecycleGeneration += 1;
  if (hostRestartTimer !== undefined) {
    clearTimeout(hostRestartTimer);
    hostRestartTimer = undefined;
  }
}

function scheduleJavaHostRestart(reason: string): void {
  if (desktopQuitting || hostTransitioning || activeWorkspace === undefined
    || hostRestartTimer !== undefined || hostRestartInFlight || javaHost !== undefined) return;
  const decision = planHostRestart(hostRestartFailureTimes, Date.now());
  hostRestartFailureTimes = decision.failureTimes;
  if (decision.kind === "halt") {
    void showHostRecoveryFailure(reason);
    return;
  }
  const generation = hostLifecycleGeneration;
  const workspace = activeWorkspace;
  smokeTrace(`java-restart-scheduled:${String(decision.attempt)}:${String(decision.delayMs)}`);
  hostRestartTimer = setTimeout(() => {
    hostRestartTimer = undefined;
    void restartJavaHost(generation, workspace);
  }, decision.delayMs);
}

async function restartJavaHost(generation: number, workspace: string): Promise<void> {
  if (desktopQuitting || hostTransitioning || hostRestartInFlight
    || generation !== hostLifecycleGeneration || workspace !== activeWorkspace
    || javaHost !== undefined) return;
  const window = mainWindow;
  if (window === undefined || window.isDestroyed()) {
    app.quit();
    return;
  }
  hostRestartInFlight = true;
  const navigation = currentRendererNavigationHint();
  let failure: Error | undefined;
  let launched: JavaHostInstance | undefined;
  try {
    launched = await launchJavaHost(workspace);
    if (desktopQuitting || hostTransitioning || generation !== hostLifecycleGeneration
      || workspace !== activeWorkspace) {
      await terminateOwnedJavaHost(launched.child);
      return;
    }
    await loadJavaRenderer(window, launched, navigation?.sessionId);
    if (DESKTOP_SMOKE_MODE === "host-restart") {
      smokeHostRestartComplete = true;
      finishHostRestartSmokeWhenReady();
    }
  } catch (cause) {
    failure = cause instanceof Error ? cause : new Error("Java Host restart failed", { cause });
    if (launched !== undefined) {
      try {
        await terminateOwnedJavaHost(launched.child);
      } catch (stopFailure) {
        failure = withHostCleanupFailure(failure, stopFailure);
      }
    }
  } finally {
    hostRestartInFlight = false;
  }
  if (failure !== undefined) {
    if (javaHost === undefined) scheduleJavaHostRestart(failure.message);
    else reportJavaHostStopFailure(failure);
  } else if (javaHost === undefined) {
    scheduleJavaHostRestart("Java Host exited while the Renderer was resuming");
  }
}

async function showHostRecoveryFailure(detail: string): Promise<void> {
  if (hostRecoveryDialogOpen || desktopQuitting) return;
  hostRecoveryDialogOpen = true;
  if (DESKTOP_SMOKE) {
    process.stderr.write(`${boundedDiagnostic(detail)}\n`);
    process.exitCode = 1;
    app.quit();
    return;
  }
  try {
    reportNativeDiagnostic("host-recovery", detail);
    const options: Electron.MessageBoxOptions = {
      type: "error",
      title: desktopCopy("hostRecoveryFailed"),
      message: desktopCopy("hostRecoveryFailedMessage"),
      buttons: [desktopCopy("retryHost"), desktopCopy("quitApplication")],
      defaultId: 0,
      cancelId: 1,
      noLink: true,
    };
    const window = mainWindow;
    const result = window === undefined || window.isDestroyed()
      ? await dialog.showMessageBox(options)
      : await dialog.showMessageBox(window, options);
    if (result.response === 0) {
      hostRestartFailureTimes = [];
      scheduleJavaHostRestart("User requested Java Host recovery");
    } else {
      app.quit();
    }
  } finally {
    hostRecoveryDialogOpen = false;
  }
}

function resolveJavaHostLaunch(): JavaHostLaunch {
  const parentPidArgument = `--parent-pid=${String(process.pid)}`;
  const productLauncher = resolveDevelopmentProductLauncher();
  if (productLauncher !== undefined) {
    return Object.freeze({
      executable: productLauncher,
      arguments: Object.freeze([
        "code",
        "--web",
        "--no-open",
        "--runtime-arg",
        "--startup-frame=json",
        "--runtime-arg",
        parentPidArgument,
      ]),
    });
  }

  const bundled = resolveBundledJavaLaunch(
    PRODUCT_WEB_MAIN,
    ["--no-open", "--startup-frame=json", parentPidArgument],
  );
  if (bundled !== undefined) return bundled;
  if (app.isPackaged) {
    throw new Error("Packaged Longo Code is missing its bundled Java Product Host");
  }

  const hostOverride = process.env.LONGO_HOST_LAUNCHER;
  const hostExecutable = process.platform === "win32"
    ? "longo-web.cmd"
    : "longo-web";
  const hostCandidates = [
    hostOverride,
    resolve(moduleDirectory, "../../../packaging/runtime/bin", hostExecutable),
  ].filter((candidate): candidate is string => candidate !== undefined && candidate.length > 0);
  for (const candidate of hostCandidates) {
    try {
      accessSync(candidate, constants.X_OK);
      return Object.freeze({
        executable: candidate,
        arguments: Object.freeze(["--no-open", "--startup-frame=json", parentPidArgument]),
      });
    } catch {
      // Development fallback only; signed products use the product launcher.
    }
  }
  throw new Error("Longo product launcher and Java Host launcher were not found");
}

function resolveDevelopmentProductLauncher(): string | undefined {
  if (app.isPackaged) return undefined;
  const override = process.env.LONGO_PRODUCT_LAUNCHER;
  if (!override) return undefined;
  try {
    accessSync(override, constants.X_OK);
    return override;
  } catch {
    return undefined;
  }
}

function resolveConfigurationLaunch(
  action: "show" | "write",
  arguments_: readonly string[],
): JavaHostLaunch | undefined {
  const productLauncher = resolveDevelopmentProductLauncher();
  if (productLauncher !== undefined) {
    return Object.freeze({
      executable: productLauncher,
      arguments: Object.freeze(action === "show"
        ? ["config", "show"]
        : ["configure", ...arguments_]),
    });
  }
  return resolveBundledJavaLaunch(PRODUCT_CONFIGURATION_MAIN, [action, ...arguments_]);
}

function resolveProviderStatusLaunch(): JavaHostLaunch | undefined {
  const productLauncher = resolveDevelopmentProductLauncher();
  if (productLauncher !== undefined) {
    return Object.freeze({
      executable: productLauncher,
      arguments: Object.freeze(["code", "--web", "--runtime-arg", "--provider-status=json"]),
    });
  }
  return resolveBundledJavaLaunch(PRODUCT_WEB_MAIN, ["--provider-status=json"]);
}

function resolveBundledJavaLaunch(
  mainClass: string,
  arguments_: readonly string[],
): JavaHostLaunch | undefined {
  if (!app.isPackaged) return undefined;
  const hostArguments = bundledProductHostArguments(process.resourcesPath, process.env);
  const executable = join(
    process.resourcesPath,
    "product/runtime/jre/bin",
    process.platform === "win32" ? "java.exe" : "java",
  );
  try {
    accessSync(executable, constants.X_OK);
    return Object.freeze({
      executable,
      arguments: Object.freeze([
        "-Xms16m",
        "-Xmx4g",
        "-Xshare:on",
        "-XX:+UseSerialGC",
        "-XX:TieredStopAtLevel=1",
        "-Dfile.encoding=UTF-8",
        "-Djava.awt.headless=true",
        ...hostArguments,
        "-cp",
        join(process.resourcesPath, "product/runtime/lib/*"),
        mainClass,
        ...arguments_,
      ]),
    });
  } catch {
    return undefined;
  }
}

function productCommandEnvironment(): NodeJS.ProcessEnv {
  return {
    ...process.env,
    LONGO_AVAILABLE_PROVIDERS: BUNDLED_PRODUCT_PROVIDERS,
  };
}

function registerDesktopBridge(): void {
  ipcMain.handle(DESKTOP_CHANNELS.selectWorkspace, async (event) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (developmentRenderer !== undefined) {
      return unsupported("desktop.developmentRendererReadOnly");
    }
    const selected = await showWorkspacePicker(mainWindow);
    if (selected !== undefined) setImmediate(() => void switchWorkspace(selected));
    return supported(selected ?? null);
  });
  ipcMain.handle(DESKTOP_CHANNELS.listRecentWorkspaces, (event) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    const workspaces: readonly RecentWorkspaceView[] = readRecentWorkspaces(recentWorkspaceStateFile())
      .map((entry) => Object.freeze({
        path: entry.path,
        name: basename(entry.path) || entry.path,
        lastOpenedAt: entry.lastOpenedAt,
      }));
    return supported(workspaces);
  });
  ipcMain.handle(DESKTOP_CHANNELS.openWorkspace, async (event, path: unknown, sessionId: unknown) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (developmentRenderer !== undefined) {
      return unsupported("desktop.developmentRendererReadOnly");
    }
    if (switchingWorkspace || hostTransitioning || desktopQuitting) {
      return unsupported("desktop.workspaceTransitionBusy");
    }
    if (typeof path !== "string") return unsupported("desktop.invalidWorkspacePath");
    if (sessionId !== undefined && !isSessionNavigationId(sessionId)) {
      return unsupported("desktop.invalidSessionId");
    }
    let admission = admitWorkspaceOpen(recentWorkspaceStateFile(), path);
    if (admission.status === "unavailable") {
      return unsupported("desktop.workspaceUnavailable");
    }
    if (admission.status === "confirmation-required") {
      // A Java-projected project may be older than the bounded Desktop MRU.
      // Do not turn untrusted Renderer path text into filesystem authority:
      // require an exact native directory confirmation before launching a
      // replacement Java Host for that workspace and Session.
      const selected = await showWorkspacePicker(mainWindow, admission.path);
      if (selected === undefined) return supported(null);
      admission = admitWorkspaceOpen(recentWorkspaceStateFile(), path, selected);
      if (admission.status !== "authorized") {
        return unsupported("desktop.workspaceConfirmationMismatch");
      }
    }
    if (admission.status !== "authorized") return unsupported("desktop.workspaceConfirmationMismatch");
    const confirmed = admission.path;
    if (confirmed === activeWorkspace) return supported(confirmed);
    return await switchWorkspace(confirmed, sessionId)
      ? supported(confirmed)
      : unsupported("desktop.workspaceSwitchFailed");
  });
  ipcMain.handle(DESKTOP_CHANNELS.revealFile, (event, path: unknown, context: unknown) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (activeWorkspace === undefined) return unsupported("desktop.workspaceUnavailable");
    const executionWorkspace = resolveWorkspaceForFileAction(activeWorkspace,
      productManagedWorktreeDirectory(process.env, app.getPath("userData")), context);
    if (executionWorkspace === undefined) return unsupported("desktop.invalidSessionWorkspace");
    const entry = resolveWorkspaceEntryForReveal(executionWorkspace, path);
    if (entry === undefined) return unsupported("desktop.invalidFilePath");
    shell.showItemInFolder(entry);
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.revealWorkspace, (event) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (activeWorkspace === undefined) return unsupported("desktop.workspaceUnavailable");
    // The Renderer supplies no path. Electron reveals the exact canonical
    // workspace already admitted for the active Java Product Host.
    shell.showItemInFolder(activeWorkspace);
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.openInExternalEditor, async (event, path: unknown, context: unknown) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (activeWorkspace === undefined) return unsupported("desktop.workspaceUnavailable");
    const executionWorkspace = resolveWorkspaceForFileAction(activeWorkspace,
      productManagedWorktreeDirectory(process.env, app.getPath("userData")), context);
    if (executionWorkspace === undefined) return unsupported("desktop.invalidSessionWorkspace");
    const outcome = await openWorkspaceEntry(executionWorkspace, path, (entry) => shell.openPath(entry));
    if (outcome === "invalid") return unsupported("desktop.invalidFilePath");
    return outcome === "opened"
      ? supported(undefined)
      : unsupported("desktop.externalEditorOpenFailed");
  });
  ipcMain.handle(DESKTOP_CHANNELS.openExternalUrl, async (event, url: unknown) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (typeof url !== "string" || !isHttpUrl(url)) return unsupported("httpOnly");
    await shell.openExternal(url);
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.showNotification, (event, title: unknown, body: unknown, sessionId: unknown) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (!isBoundedText(title, 160) || !isBoundedText(body, 1_024)) return unsupported("desktop.invalidNotification");
    if (sessionId !== undefined && !isSessionNavigationId(sessionId)) return unsupported("desktop.invalidSessionId");
    if (!Notification.isSupported()) return unsupported("notificationUnsupported");
    const notification = new Notification({ title, body });
    notification.on("click", () => activateNotification(mainWindow, sessionId));
    notification.show();
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.setWindowTitle, async (event, title: unknown) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (!isBoundedText(title, 256)) return unsupported("desktop.invalidWindowTitle");
    mainWindow?.setTitle(title);
    if (DESKTOP_SMOKE && title === "Longo Code") {
      const senderIdentity = event.senderFrame === null
        ? ""
        : `${new URL(event.senderFrame.url).origin}#${String(smokeRendererGeneration)}`;
      if (smokeRendererReadyIdentities.has(senderIdentity)) return supported(undefined);
      smokeRendererReadyIdentities.add(senderIdentity);
      const rendererOrigin = activeRendererOrigin;
      const rendererGeneration = smokeRendererGeneration;
      const currentRenderer = () => mainWindow?.isDestroyed() === false
        && !event.sender.isDestroyed()
        && mainWindow.webContents === event.sender
        && activeRendererOrigin === rendererOrigin
        && smokeRendererGeneration === rendererGeneration;
      try {
        await waitForSmokeRenderer(
          () => currentRenderer()
            ? event.sender.executeJavaScript(smokeStartupReadyExpression)
            : Promise.resolve(true),
          "visible product startup",
        );
      } catch (cause) {
        if (!currentRenderer()) return supported(undefined);
        smokeTrace(`renderer-startup-failed:${boundedDiagnostic(
          cause instanceof Error ? cause.message : String(cause),
        )}`);
        process.exitCode = 1;
        app.quit();
        return supported(undefined);
      }
      if (!currentRenderer()) return supported(undefined);
      clearSmokeRendererDeadline();
      smokeTrace("renderer-ready");
      if (smokeRendererReadyCount === 0) {
        smokeMetric("cold-start-ms", performance.now() - smokeProcessStartedAt);
      }
      smokeRendererReadyCount += 1;
      if (DESKTOP_SMOKE_MODE === "host-restart") {
        if (smokeRendererReadyCount === 1) {
          const child = javaHost;
          if (child === undefined || child.exitCode !== null || child.signalCode !== null) {
            process.exitCode = 1;
            app.quit();
          } else {
            smokeTrace("java-crash-injected");
            child.kill("SIGKILL");
          }
        } else {
          finishHostRestartSmokeWhenReady();
        }
      } else if (DESKTOP_SMOKE_MODE === "idle-restart") {
        if (smokeRendererReadyCount === 1) {
          const previous = javaHost;
          void restartProduct().then((result) => {
            if (!result.supported || javaHost === previous) {
              smokeTrace("idle-restart-failed");
              process.exitCode = 1;
              app.quit();
              return;
            }
            smokeHostRestartComplete = true;
            finishHostRestartSmokeWhenReady();
          });
        } else finishHostRestartSmokeWhenReady();
      } else if (DESKTOP_SMOKE_MODE === "daily-workflow") {
        void driveDailyWorkflowSmoke().catch((cause: unknown) => {
          smokeTrace(`daily-workflow-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "session-resume") {
        void driveSessionResumeSmoke().catch((cause: unknown) => {
          smokeTrace(`session-resume-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "renderer-crash") {
        if (smokeRendererReadyCount === 1) {
          smokeTrace("renderer-crash-injected");
          void crashRendererForSmoke(mainWindow);
        } else {
          finishRendererCrashSmokeWhenReady();
        }
      } else if (DESKTOP_SMOKE_MODE === WINDOWS_REFUSAL_MODE) {
        void driveWindowsSandboxRefusalSmoke(smokeRendererReadyCount).catch((cause: unknown) => {
          smokeTrace(`windows-sandbox-refusal-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "active-run-crash") {
        void driveActiveRunRendererCrashSmoke(smokeRendererReadyCount).catch((cause: unknown) => {
          smokeTrace(`active-run-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "active-host-crash") {
        void driveActiveHostCrashSmoke(smokeRendererReadyCount).catch((cause: unknown) => {
          smokeTrace(`active-host-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "provider-unknown-recovery") {
        void driveProviderUnknownRecoverySmoke(smokeRendererReadyCount).catch((cause: unknown) => {
          smokeTrace(`provider-unknown-recovery-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "project-task-switch") {
        void driveProjectTaskSwitchSmoke(smokeRendererReadyCount).catch((cause: unknown) => {
          smokeTrace(`project-task-switch-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "window-close") {
        void driveWindowCloseSmoke().catch((cause: unknown) => {
          smokeTrace(`window-close-failed:${boundedDiagnostic(
            cause instanceof Error ? cause.message : String(cause),
          )}`);
          process.exitCode = 1;
          app.quit();
        });
      } else if (DESKTOP_SMOKE_MODE === "owner-exit") {
        smokeTrace("owner-exit-injected");
        process.exit(0);
      } else if (DESKTOP_SMOKE_MODE === "onboarding-provider-ready"
        || DESKTOP_SMOKE_MODE === "onboarding-provider-offline") {
        smokeTrace("onboarding-provider-workbench-ready");
        setImmediate(() => app.quit());
      } else {
        setImmediate(() => app.quit());
      }
    }
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.setProductLocale, (
    event,
    locale: unknown,
    preference: unknown,
  ) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (!isPlatformLocale(locale) || !isPlatformLocalePreference(preference)) {
      return unsupported("desktop.invalidLocale");
    }
    nativeProductLocale = locale;
    configureApplicationMenu();
    rememberNativeLocalePreference(preference);
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.setBadge, (event, count: unknown) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (typeof count !== "number" || !Number.isSafeInteger(count) || count < 0 || count > 99) {
      return unsupported("desktop.invalidBadge");
    }
    if (process.platform !== "darwin") return unsupported("desktop.badgeUnsupported");
    app.dock?.setBadge(count === 0 ? "" : String(count));
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.getPlatform, (event) => (
    trustedSender(event) ? supported(process.platform) : unsupported("desktop.invalidIpcSource")
  ));
  ipcMain.handle(DESKTOP_CHANNELS.getAppVersion, (event) => (
    trustedSender(event) ? supported(app.getVersion()) : unsupported("desktop.invalidIpcSource")
  ));
  ipcMain.handle(DESKTOP_CHANNELS.checkUpdate, async (event) => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (!app.isPackaged) return unsupported("desktop.updateDevelopmentUnavailable");
    if (updateOperationInFlight) return unsupported("desktop.productRestartBusy");
    updateOperationInFlight = true;
    try {
      const result = await getDesktopUpdater().checkForUpdates();
      const version = result?.isUpdateAvailable === true ? result.updateInfo.version : app.getVersion();
      if (!isVersion(version)) return unsupported("desktop.updateVersionInvalid");
      updateAvailable = result?.isUpdateAvailable === true;
      return supported({ available: updateAvailable, version });
    } catch {
      return unsupported("desktop.updateCheckFailed");
    } finally {
      updateOperationInFlight = false;
    }
  });
  ipcMain.handle(DESKTOP_CHANNELS.restartProduct, async (event): Promise<PlatformResult<void>> => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (developmentRenderer !== undefined || activeWorkspace === undefined) {
      return unsupported("desktop.productRestartUnavailable");
    }
    return restartProduct();
  });
  ipcMain.handle(DESKTOP_CHANNELS.restartToUpdate, async (event): Promise<PlatformResult<void>> => {
    if (!trustedSender(event)) return unsupported("desktop.invalidIpcSource");
    if (!app.isPackaged || !updateAvailable) return unsupported("desktop.updateUnavailable");
    return installAvailableUpdate();
  });
  ipcMain.handle(DESKTOP_CHANNELS.getProductConfiguration, async (event) => (
    trustedProductSender(event)
      ? getProductConfigurationAfterSmokeHydrationGate(event)
      : unsupported("desktop.invalidProductSource")
  ));
  ipcMain.handle(DESKTOP_CHANNELS.listProductProviderConnections, async (event) => (
    trustedProductSender(event)
      ? listProductProviderConnections()
      : unsupported("desktop.invalidProductSource")
  ));
  ipcMain.handle(DESKTOP_CHANNELS.listProductProviderModels, async (event, input: unknown) => (
    trustedProductSender(event)
      ? listProductProviderModels(input)
      : unsupported("desktop.invalidProductSource")
  ));
  ipcMain.handle(DESKTOP_CHANNELS.checkProductConfiguration, async (event, input: unknown) => {
    if (!trustedProductSender(event)) return unsupported("desktop.invalidProductSource");
    return checkProductConfiguration(input);
  });
  ipcMain.handle(DESKTOP_CHANNELS.saveProductConfiguration, async (event, input: unknown) => {
    if (!trustedProductSender(event)) return unsupported("desktop.invalidProductSource");
    if (developmentRenderer !== undefined && trustedSender(event)) {
      return unsupported("desktop.developmentRendererReadOnly");
    }
    return runCredentialMutation(async () => {
      const onboardingRequest = trustedOnboardingSender(event);
      if (onboardingRequest) onboardingOfflineContinuationAllowed = false;
      let onboardingFailure: string | undefined;
      if (onboardingRequest) {
        const checked = await checkProductConfiguration(input);
        if (!checked.supported) return checked;
        onboardingFailure = providerStatusFailureReason(checked.value.status);
        if (onboardingFailure !== undefined
          && onboardingFailure !== "desktop.providerUnavailable"
          && onboardingFailure !== "desktop.providerUnreachable") {
          if (DESKTOP_SMOKE_MODE === "onboarding-provider-rejected") {
            setTimeout(() => void verifyRejectedOnboardingSmoke(), 50).unref();
          }
          return unsupported(onboardingFailure);
        }
      }
      const result = await saveProductConfiguration(input);
      if (result.supported && onboardingRequest) {
        if (onboardingFailure !== undefined) {
          onboardingOfflineContinuationAllowed = true;
          if (DESKTOP_SMOKE_MODE === "onboarding-provider-offline") {
            setTimeout(() => void verifyOfflineOnboardingSmoke(), 50).unref();
          }
          return unsupported(onboardingFailure);
        }
        onboardingOfflineContinuationAllowed = false;
        if (DESKTOP_SMOKE_MODE === "onboarding-provider-ready") {
          smokeTrace("onboarding-provider-ready");
        }
        setImmediate(() => {
          finishOnboarding?.(true);
          onboardingWindow?.close();
        });
      }
      return result;
    });
  });
  ipcMain.handle(DESKTOP_CHANNELS.removeProductCredential, async (event, provider: unknown) => {
    if (!trustedProductSender(event)) return unsupported("desktop.invalidProductSource");
    if (developmentRenderer !== undefined && trustedSender(event)) {
      return unsupported("desktop.developmentRendererReadOnly");
    }
    if (!isProductProvider(provider)) return unsupported("desktop.invalidProvider");
    const baseUrl = await configuredCredentialEndpoint(provider);
    if (provider === "openai-compatible" && baseUrl === undefined) return unsupported("desktop.credentialMissing");
    if (environmentCredentialConfigured(provider, baseUrl)) {
      return unsupported("desktop.environmentCredentialReadOnly");
    }
    // Every published Provider has credentials captured by the Java Host.
    // Stop its admission owner before removing any key, including an inactive one.
    // Only the storage mutation holds the queue: onboarding may need it again.
    const remove = () => runCredentialMutation(() => removeProductCredential(provider, baseUrl));
    return trustedSender(event) ? restartProduct(remove) : remove();
  });
  ipcMain.handle(DESKTOP_CHANNELS.onboardingCancel, (event) => {
    if (!trustedOnboardingSender(event)) return unsupported("desktop.invalidOnboardingSource");
    setImmediate(() => {
      finishOnboarding?.(false);
      onboardingWindow?.close();
    });
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.onboardingContinueOffline, (event) => {
    if (!trustedOnboardingSender(event)) {
      return unsupported("desktop.invalidOnboardingSource");
    }
    if (!onboardingOfflineContinuationAllowed) {
      return unsupported("desktop.providerOfflineContinuationUnavailable");
    }
    onboardingOfflineContinuationAllowed = false;
    if (DESKTOP_SMOKE_MODE === "onboarding-provider-offline") {
      smokeTrace("onboarding-provider-offline");
    }
    setImmediate(() => {
      finishOnboarding?.(true);
      onboardingWindow?.close();
    });
    return supported(undefined);
  });
  ipcMain.handle(DESKTOP_CHANNELS.onboardingOpenProviderSite, async (event, provider: unknown) => {
    if (!trustedOnboardingSender(event)) {
      return unsupported("desktop.invalidOnboardingSource");
    }
    if (!isProductProvider(provider)) return unsupported("desktop.invalidProvider");
    await shell.openExternal(provider === "openai" || provider === "openai-compatible"
      ? "https://platform.openai.com/api-keys"
      : provider === "zhipu"
        ? "https://open.bigmodel.cn/usercenter/apikeys"
        : "https://platform.deepseek.com/api_keys");
    return supported(undefined);
  });
}

function getDesktopUpdater(): AppUpdater {
  if (configuredUpdater !== undefined) return configuredUpdater;
  // Update checks are user initiated. Load the native platform updater on first use.
  const { autoUpdater } = loadDesktopModule("electron-updater") as typeof import("electron-updater");
  autoUpdater.autoDownload = false;
  autoUpdater.autoInstallOnAppQuit = false;
  autoUpdater.allowDowngrade = false;
  autoUpdater.allowPrerelease = allowPrereleaseUpdates(app.getVersion());
  autoUpdater.logger = null;
  autoUpdater.on("update-available", () => {
    updateAvailable = true;
  });
  autoUpdater.on("update-not-available", () => {
    updateAvailable = false;
  });
  configuredUpdater = autoUpdater;
  return autoUpdater;
}

function trustedSender(event: Electron.IpcMainInvokeEvent): boolean {
  const window = mainWindow;
  const senderFrame = event.senderFrame;
  if (window === undefined || senderFrame === null) return false;
  return isTrustedIpcSender({
    senderId: event.sender.id,
    mainFrameId: event.sender.mainFrame.routingId,
    senderFrameId: senderFrame.routingId,
    senderFrameUrl: senderFrame.url,
  }, window.webContents.id, activeRendererOrigin ?? "invalid://unowned");
}

function trustedOnboardingSender(event: Electron.IpcMainInvokeEvent): boolean {
  const window = onboardingWindow;
  const senderFrame = event.senderFrame;
  return window !== undefined
    && senderFrame !== null
    && event.sender.id === window.webContents.id
    && senderFrame.routingId === event.sender.mainFrame.routingId
    && senderFrame.url === onboardingUrl();
}

function trustedProductSender(event: Electron.IpcMainInvokeEvent): boolean {
  return trustedSender(event) || trustedOnboardingSender(event);
}

function isHttpUrl(value: string): boolean {
  try {
    const url = new URL(value);
    return url.protocol === "https:" || url.protocol === "http:";
  } catch {
    return false;
  }
}

function isPlatformLocale(value: unknown): value is PlatformLocale {
  return value === "zh-CN" || value === "en-US";
}

function isBoundedText(value: unknown, maximum: number): value is string {
  return typeof value === "string" && value.trim().length > 0 && value.length <= maximum
    && !/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/u.test(value);
}

function isVersion(value: string): boolean {
  return value.length > 0 && value.length <= 128
    && /^[0-9A-Za-z][0-9A-Za-z.+-]*$/u.test(value);
}

function smokeTrace(phase: string): void {
  if (DESKTOP_SMOKE) process.stderr.write(`[desktop-smoke] ${phase}\n`);
}

interface SmokeGate {
  readonly promise: Promise<void>;
  readonly release: () => void;
}

function createSmokeGate(): SmokeGate {
  let release: () => void = () => undefined;
  const promise = new Promise<void>((resolvePromise) => {
    release = resolvePromise;
  });
  return Object.freeze({ promise, release });
}

function isProviderOnboardingSmoke(): boolean {
  return DESKTOP_SMOKE_MODE === "onboarding-provider-ready"
    || DESKTOP_SMOKE_MODE === "onboarding-provider-rejected"
    || DESKTOP_SMOKE_MODE === "onboarding-provider-offline";
}

async function getProductConfigurationAfterSmokeHydrationGate(
  event: Electron.IpcMainInvokeEvent,
): Promise<PlatformResult<ProductConfigurationView | null>> {
  if (trustedOnboardingSender(event) && isProviderOnboardingSmoke()) {
    if (onboardingSmokeHydrationGate !== undefined) await onboardingSmokeHydrationGate.promise;
    onboardingSmokeHydrationReadAttempts += 1;
    if (onboardingSmokeHydrationReadAttempts === 1) {
      return unsupported("desktop.productConfigReadFailed");
    }
  }
  if (trustedOnboardingSender(event) && initialOnboardingConfiguration !== undefined) {
    const configuration = initialOnboardingConfiguration;
    initialOnboardingConfiguration = undefined;
    return configuration;
  }
  return getProductConfiguration();
}

function smokeMetric(name: string, value: number): void {
  if (!DESKTOP_SMOKE) return;
  process.stderr.write(`[desktop-perf] ${name}=${value.toFixed(1)}\n`);
}

async function verifyRejectedOnboardingSmoke(): Promise<void> {
  const window = onboardingWindow;
  if (DESKTOP_SMOKE_MODE !== "onboarding-provider-rejected"
    || window === undefined || window.isDestroyed()) return;
  try {
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
        const input = document.querySelector('#api-key');
        const save = document.querySelector('#save');
        const offline = document.querySelector('#continue-offline');
        const status = document.querySelector('#status');
        return input instanceof HTMLInputElement && input.value.length > 0
          && save instanceof HTMLButtonElement && !save.disabled
          && offline instanceof HTMLButtonElement && offline.hidden
          && status instanceof HTMLElement && status.dataset.tone === 'error';
      })()`, true), "rejected Provider retry state", 5_000);
    smokeTrace("onboarding-provider-rejected-retained");
  } catch (cause) {
    const state = await onboardingSmokeState(window);
    smokeTrace(`onboarding-provider-rejected-failed:${boundedDiagnostic(
      `${cause instanceof Error ? cause.message : String(cause)}; state=${state}`,
    )}`);
    process.exitCode = 1;
  } finally {
    window.close();
  }
}

async function verifyOfflineOnboardingSmoke(): Promise<void> {
  const window = onboardingWindow;
  if (DESKTOP_SMOKE_MODE !== "onboarding-provider-offline"
    || window === undefined || window.isDestroyed()) return;
  try {
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
        const input = document.querySelector('#api-key');
        const offline = document.querySelector('#continue-offline');
        const status = document.querySelector('#status');
        return input instanceof HTMLInputElement && input.value.length > 0
          && offline instanceof HTMLButtonElement && !offline.hidden && !offline.disabled
          && status instanceof HTMLElement && status.dataset.tone === 'warning';
      })()`, true), "transient Provider offline continuation", 5_000);
    smokeTrace("onboarding-provider-offline-option");
    await window.webContents.executeJavaScript(`(() => {
      const offline = document.querySelector('#continue-offline');
      if (!(offline instanceof HTMLButtonElement) || offline.hidden || offline.disabled) return false;
      offline.click();
      return true;
    })()`, true).then((clicked: unknown) => {
      if (clicked !== true) throw new Error("Offline continuation could not be selected");
    });
  } catch (cause) {
    const state = await onboardingSmokeState(window);
    smokeTrace(`onboarding-provider-offline-failed:${boundedDiagnostic(
      `${cause instanceof Error ? cause.message : String(cause)}; state=${state}`,
    )}`);
    process.exitCode = 1;
    window.close();
  }
}

async function onboardingSmokeState(window: BrowserWindow): Promise<string> {
  try {
    const state = await window.webContents.executeJavaScript(`(() => {
      const input = document.querySelector('#api-key');
      const save = document.querySelector('#save');
      const offline = document.querySelector('#continue-offline');
      const status = document.querySelector('#status');
      return {
        credentialRetained: input instanceof HTMLInputElement && input.value.length > 0,
        saveDisabled: save instanceof HTMLButtonElement ? save.disabled : null,
        offlineHidden: offline instanceof HTMLButtonElement ? offline.hidden : null,
        offlineDisabled: offline instanceof HTMLButtonElement ? offline.disabled : null,
        statusTone: status instanceof HTMLElement ? status.dataset.tone ?? null : null,
        statusText: status instanceof HTMLElement ? status.textContent ?? '' : '',
      };
    })()`, true);
    return boundedDiagnostic(JSON.stringify(state));
  } catch {
    return "unavailable";
  }
}

async function crashRendererForSmoke(window: BrowserWindow | undefined): Promise<void> {
  if (window === undefined || window.isDestroyed()) {
    smokeTrace("renderer-crash-injection-failed:target-unavailable");
    process.exitCode = 1;
    app.quit();
    return;
  }
  const startingGeneration = smokeRendererGeneration;
  const debuggerSession = window.webContents.debugger;
  if (!debuggerSession.isAttached()) debuggerSession.attach("1.3");
  try {
    await debuggerSession.sendCommand("Page.crash");
  } catch (cause: unknown) {
    // Page.crash normally severs the target before Chromium can answer. Only
    // fail after giving render-process-gone one event-loop turn to settle.
    await new Promise<void>((resolve) => setTimeout(resolve, 50));
    if (!window.webContents.isCrashed() && smokeRendererGeneration === startingGeneration) {
      smokeTrace(`renderer-crash-injection-failed:${boundedDiagnostic(
        cause instanceof Error ? cause.message : String(cause),
      )}`);
      process.exitCode = 1;
      app.quit();
    }
  }
}

function finishHostRestartSmokeWhenReady(): void {
  if ((DESKTOP_SMOKE_MODE !== "host-restart" && DESKTOP_SMOKE_MODE !== "idle-restart") || smokeRendererReadyCount < 2
    || !smokeHostRestartComplete) return;
  smokeTrace(DESKTOP_SMOKE_MODE === "idle-restart" ? "idle-restart-complete" : "java-restart-complete");
  setImmediate(() => app.quit());
}

function finishRendererCrashSmokeWhenReady(): void {
  if (DESKTOP_SMOKE_MODE !== "renderer-crash" || smokeRendererReadyCount < 2
    || !smokeRendererCrashObserved) return;
  smokeTrace("renderer-restart-complete");
  setImmediate(() => app.quit());
}

async function driveWindowCloseSmoke(): Promise<void> {
  const window = mainWindow;
  if (DESKTOP_SMOKE_MODE !== "window-close" || window === undefined || window.isDestroyed()) return;
  const rendererId = window.webContents.id;
  window.show();
  smokeTrace("window-close-visible");
  window.close();
  await new Promise<void>((resolvePromise) => setImmediate(resolvePromise));
  if (window.isDestroyed() || window.isVisible() || window.webContents.id !== rendererId) {
    throw new Error("macOS close did not retain one hidden Renderer");
  }
  smokeTrace("window-close-hidden");
  window.show();
  window.focus();
  if (!window.isVisible() || window.isDestroyed() || window.webContents.id !== rendererId
      || await window.webContents.executeJavaScript("document.querySelector('main') !== null") !== true) {
    throw new Error("macOS activation did not restore the retained product Renderer");
  }
  smokeTrace("window-close-restored");
  setImmediate(() => app.quit());
}

async function driveDailyWorkflowSmoke(): Promise<void> {
  const window = mainWindow;
  if (DESKTOP_SMOKE_MODE !== "daily-workflow" || window === undefined || window.isDestroyed()) return;
  await installSmokeLongTaskObserver(window);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[contenteditable="true"][role="textbox"]');
    if (!(editor instanceof HTMLElement)) return false;
    editor.focus();
    document.execCommand('selectAll', false);
    document.execCommand('insertText', false, 'Fix Main.value, run the matching Java check, and leave reviewable evidence.');
    return editor.innerText.includes('Fix Main.value');
  })()`), "daily task entry");
  await addDailyWorkspaceReference("Main.java");
  await clickSmokeButton(/^(Send|发送)$/u, "daily structured task submission");
  smokeTrace("daily-task-sent");
  // The source harness releases the gated Provider stream as soon as the
  // submission marker is observed. Wait until that exact tool call reaches
  // the approval boundary before sending steering; otherwise a fast Renderer
  // can interrupt the still-streaming response and the smoke starts asserting
  // against the following command approval instead of the patch it intends to
  // exercise.
  await waitForDailyApproval("Main.java");
  await submitDailyRunningInput(
    STEERING_INPUT_SMOKE_TEXT,
    "steering",
    /^(Steer|引导|Stop and send|停止并发送)$/u,
  );
  smokeTrace("daily-steering-retained");
  await submitDailyRunningInput(FOLLOW_UP_INPUT_SMOKE_TEXT, "follow-up", /^(Queue|排队)$/u);
  smokeTrace("daily-follow-up-retained");
  smokeTrace("daily-running-inputs-retained");
  await allowDailyApproval("Main.java");
  smokeTrace("daily-patch-approved");
  await allowDailyApproval("javac");
  smokeTrace("daily-check-approved");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const items = [...document.querySelectorAll('[data-pending-input-dock] [data-input-placement]')];
    return items.length === 1
      && items[0] instanceof HTMLElement
      && items[0].dataset.inputPlacement === 'follow-up'
      && items[0].innerText.includes(${JSON.stringify(FOLLOW_UP_INPUT_SMOKE_TEXT)});
  })()`), "steering consumed before retained follow-up", 15_000);
  smokeTrace("daily-steering-consumed");
  await waitForSmokeText("The fix is implemented and the matching Java check passed.", 20_000);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
    "document.querySelector('[data-pending-input-dock]') === null",
  ), "running inputs consumed", 15_000);
  smokeTrace("daily-running-inputs-consumed");
  smokeTrace("daily-task-complete");
  await updateDailyTaskBrief();
  smokeTrace("daily-task-brief-saved");
  await recordSmokeMemory(window, "before-review");

  await clickSmokeSelector("[data-run-usage]", "model usage summary");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
    "document.querySelector('[data-provider-usage-evidence]') instanceof HTMLElement",
  ), "provider usage evidence", 10_000);
  const usageEvidence = await window.webContents.executeJavaScript(`(() => {
    const usage = document.querySelector('[data-provider-usage-evidence]');
    const details = usage?.querySelector('details');
    if (details instanceof HTMLDetailsElement) details.open = true;
    return usage instanceof HTMLElement ? usage.innerText : '';
  })()`);
  if (typeof usageEvidence !== "string"
      || !usageEvidence.includes("82.8%")
      || !/(?:4 calls|4 次)/u.test(usageEvidence)
      || !/(?:可能降低模型缓存命中|may reduce provider cache reuse)/u.test(usageEvidence)) {
    throw new Error(`provider cache and call evidence drifted: ${boundedDiagnostic(String(usageEvidence))}`);
  }
  smokeTrace("daily-usage-evidence");

  await ensureDailyReviewOpen();
  await clickSmokeTab("verification", "run results tab");
  await waitForSmokeCopy(
    /The latest checks cover the current changes|最新检查已覆盖当前变更/u,
    "settled checks",
    10_000,
  );
  await clickSmokeTab("changes", "changes tab");
  await clickSmokeSelector('[data-change-file-row][aria-label="Main.java"]', "changed file review");
  await waitForSmokeText("Main.java");
  await waitForSmokeText("return 2");
  await addDailyReviewFeedback();
  smokeTrace("daily-review-feedback-sent");
  await allowDailyApproval("Main.java");
  smokeTrace("daily-review-feedback-patch-approved");
  await allowDailyApproval("javac");
  smokeTrace("daily-review-feedback-check-approved");
  await waitForSmokeText(
    "The review feedback is implemented with EXPECTED_VALUE and the current Java check passed.",
    20_000,
  );
  smokeTrace("daily-review-feedback-complete");

  await ensureDailyReviewOpen();
  await assertDailyTaskBriefInReview();
  smokeTrace("daily-task-brief-reviewed");
  await clickSmokeTab("verification", "review feedback run results tab");
  await waitForSmokeCopy(
    /The latest checks cover the current changes|最新检查已覆盖当前变更/u,
    "review feedback settled checks",
    10_000,
  );
  await clickSmokeTab("changes", "review feedback changes tab");
  await clickSmokeSelector('[data-change-file-row][aria-label="Main.java"]', "review feedback changed file");
  await waitForSmokeText("EXPECTED_VALUE");
  smokeTrace("daily-review-complete");
  await clickSmokeButton(
    /^(Back to review|Back to task|返回审查总览|返回任务)$/u,
    "deep review close",
  );
  await recordSmokeMemory(window, "after-review");
  await ensureDailyReviewOpen();
  await clickSmokeButton(/^(Commit changes|提交变更)$/u, "delivery open");
  await clickSmokeButton(/^(Commit|确认提交)$/u, "delivery commit");
  await waitForSmokeCopy(/Changes committed|变更已提交/u, "delivery committed", 15_000);
  await clickSmokeButton(/^(Close|关闭)$/u, "delivery close");
  await waitForSmokeCopy(/Task delivered|任务已交付/u, "task delivered", 10_000);
  smokeTrace("daily-delivery-complete");
  const deliveredSessionId = await selectedSmokeSessionId("delivered task identity");

  // A real menu/accelerator command arrives in the foreground app. Native
  // window focus is required; focusing only webContents can leave an occluded
  // page without a frame for the editor's focus effect.
  window.show();
  window.focus();
  window.webContents.focus();
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
    "document.visibilityState === 'visible' && document.hasFocus()",
  ), "native new task foreground precondition", 5_000);
  // Exercise the native menu command path, not a Renderer-only button alias.
  sendMenuCommand("new-task");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
    `document.querySelector("main[data-product-state-ready='true'] [data-composer-draft-identity^='new:']") instanceof HTMLElement
      && document.querySelector('[data-session-selected="true"]') === null`,
  ), "new task draft hydration", 15_000);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement && document.activeElement === editor;
  })()`), "native new task Composer focus", 10_000);
  await window.webContents.insertText("Explain the current Main.value behavior and its matching Java check.");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement
      && editor.innerText.includes('Explain the current Main.value behavior');
  })()`), "native new task direct keyboard input", 10_000);
  smokeTrace("daily-native-new-task-composer-ready");
  await clickSmokeButton(/^(Send|发送)$/u, "second task send");
  await waitForDailyApproval("javac");
  smokeTrace("daily-second-task-approval-visible");
  const secondSessionId = await routeDailyApprovalThroughBackgroundTask("javac", deliveredSessionId);
  await allowDailyApproval("javac");
  smokeTrace("daily-second-task-check-approved");
  await waitForSmokeText("Main.value now returns 2 and the matching Java check is present.", 20_000);
  smokeTrace("daily-second-task-complete");

  window.webContents.focus();
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    if (!(editor instanceof HTMLElement)) return false;
    editor.focus();
    return document.activeElement === editor;
  })()`), "second task question Composer focus", 10_000);
  await window.webContents.insertText(
    "Before recommending next steps, ask which verification posture to preserve.",
  );
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement
      && editor.innerText.includes('Before recommending next steps, ask which verification posture to preserve.');
  })()`), "second task question draft", 10_000);
  await clickSmokeButton(/^(Send|发送)$/u, "second task question send");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const dock = document.querySelector('[data-question-dock]');
    return dock instanceof HTMLElement
      && dock.innerText.includes('Which verification posture should the recommendation preserve?');
  })()`), "second task question", 15_000);
  smokeTrace("daily-second-task-question-visible");
  await routeDailyQuestionThroughBackgroundTask(
    "Which verification posture should the recommendation preserve?",
    deliveredSessionId,
    secondSessionId,
  );
  await answerDailyQuestion("Keep current javac check");
  smokeTrace("daily-second-task-question-answered");
  await waitForSmokeText("The current javac verification posture remains unchanged.", 20_000);
  smokeTrace("daily-second-task-question-complete");

  process.stdout.write("[desktop-probe] reset-long-tasks:start\n");
  await resetSmokeLongTasks(window);
  process.stdout.write("[desktop-probe] reset-long-tasks:complete\n");
  // Establish both completed projections and let the first revisit settle
  // before measuring. Rapidly revisiting the first task can otherwise overlap
  // the preceding authoritative navigation receipt and measure that one-time
  // persistence boundary as if it were steady-state task switching.
  await settleSmokeSessionSelection(deliveredSessionId, "materialize delivered task before warm switching");
  await settleSmokeSessionSelection(secondSessionId, "materialize second task before warm switching");
  await settleSmokeSessionSelection(deliveredSessionId, "settle second task persistence before warm switching");
  await settleSmokeSessionSelection(secondSessionId, "settle delivered task persistence before warm switching");
  const switchDurations: number[] = [];
  const switchDriverDurations: number[] = [];
  // A nearest-rank p95 needs at least twenty samples; with nine samples p95
  // collapses to max and one unrelated OS scheduling spike makes the gate
  // flaky. Twenty-one also returns to the delivered task on the final switch.
  for (let index = 0; index < 21; index += 1) {
    const switchStartedAt = performance.now();
    let rendererDuration: number;
    if (index % 2 === 0) {
      rendererDuration = await settleSmokeSessionSelection(
        deliveredSessionId,
        `return to delivered task ${String(index / 2 + 1)}`,
      );
    } else {
      rendererDuration = await settleSmokeSessionSelection(
        secondSessionId,
        `switch to the second task ${String((index + 1) / 2)}`,
      );
    }
    switchDurations.push(rendererDuration);
    switchDriverDurations.push(performance.now() - switchStartedAt);
  }
  await waitForSmokeCopy(/Task delivered|任务已交付/u, "returned task delivery after repeated switching", 15_000);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
    `document.querySelectorAll('[data-session-id]').length === 2`,
  ), "two task directory entries", 10_000);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    if (!(selected instanceof HTMLElement)) return false;
    return new URL(location.href).searchParams.get('session') === (selected.dataset.sessionId ?? '');
  })()`), "selected task navigation", 15_000);
  const selectedNavigation = await window.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    return selected instanceof HTMLElement ? selected.dataset.sessionId ?? '' : '';
  })()`);
  if (typeof selectedNavigation !== "string" || selectedNavigation.length === 0) {
    throw new Error("the selected task was not reflected in product navigation");
  }
  // Historical patch artifacts are intentionally outside task-switch
  // settlement. Opening Review must still demand-load the exact Java-owned
  // Diff after repeated navigation, not rely on an eager Renderer copy.
  smokeTrace("daily-lazy-review-open-start");
  await ensureDailyReviewOpen();
  smokeTrace("daily-lazy-review-opened");
  await clickSmokeTab("changes", "restored changes tab");
  smokeTrace("daily-lazy-review-changes-tab");
  await clickSmokeSelector('[data-change-file-row][aria-label="Main.java"]', "restored changed file review");
  smokeTrace("daily-lazy-review-file-opened");
  try {
    await waitForSmokeText("EXPECTED_VALUE", 10_000);
  } catch (cause) {
    const diffDiagnostic = await window.webContents.executeJavaScript(`(() => {
      const container = document.querySelector('[data-longo-diff-settled]');
      if (!(container instanceof HTMLElement)) return 'diff container absent';
      const shadowText = [...container.querySelectorAll('*')]
        .flatMap((element) => element.shadowRoot === null ? [] : [element.shadowRoot.textContent ?? ''])
        .join('\\n');
      return 'state=' + (container.dataset.longoDiffSettled ?? '')
        + '; text=' + (container.textContent ?? '')
        + '; shadow=' + shadowText
        + '; html=' + container.outerHTML;
    })()`);
    throw new Error(`${cause instanceof Error ? cause.message : String(cause)}; Diff DOM: ${boundedDiagnostic(String(diffDiagnostic))}`);
  }
  smokeTrace("daily-lazy-review-restored");
  await clickSmokeButton(
    /^(Back to review|Back to task|返回审查总览|返回任务)$/u,
    "restored deep review close",
  );
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const result = document.querySelector('[data-task-completion]');
    const changes = document.querySelector('[role="tab"][data-tab-value="changes"]');
    const verification = document.querySelector('[role="tab"][data-tab-value="verification"]');
    const evidence = document.querySelector('[role="tab"][data-tab-value="evidence"]');
    const changeList = document.querySelector('[data-change-file-list]');
    const deepDiff = document.querySelector('[data-longo-diff-settled]');
    return result instanceof HTMLElement
      && result.offsetParent !== null
      && changes instanceof HTMLElement
      && changes.offsetParent !== null
      && verification instanceof HTMLElement
      && verification.offsetParent !== null
      && evidence instanceof HTMLElement
      && evidence.offsetParent !== null
      && changeList instanceof HTMLElement
      && changeList.offsetParent !== null
      && deepDiff === null;
  })()`), "complete Review overview after deep Diff return", 10_000);
  for (const duration of switchDurations) smokeMetric("task-switch-ms", duration);
  for (const duration of switchDriverDurations) smokeMetric("task-switch-driver-ms", duration);
  const longTasks = await readSmokeLongTasks(window);
  smokeMetric("task-switch-long-task-count", longTasks.length);
  smokeMetric("task-switch-long-task-max-ms", Math.max(0, ...longTasks));
  await recordSmokeMemory(window);
  smokeTrace(`daily-navigation:${selectedNavigation}`);
  smokeTrace("daily-task-switch-complete");
  await clickSmokeButton(/^(Back to task|返回任务)$/u, "return to task before unsent draft");
  window.webContents.focus();
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    if (!(editor instanceof HTMLElement)) return false;
    editor.focus();
    return document.activeElement === editor;
  })()`), "unsent draft Composer focus", 10_000);
  await window.webContents.insertText(UNSENT_DRAFT_SMOKE_TEXT);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement && editor.innerText.includes(${JSON.stringify(UNSENT_DRAFT_SMOKE_TEXT)});
  })()`), "unsent draft entry", 10_000);
  smokeTrace("daily-unsent-draft-written");
  // Task navigation is the hard Java Product State persistence boundary. A
  // round trip proves the draft receipt settled before the whole app exits.
  await settleSmokeSessionSelection(secondSessionId, "persist unsent draft away from the delivered task");
  await settleSmokeSessionSelection(deliveredSessionId, "restore delivered task with its unsent draft");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement && editor.innerText.includes(${JSON.stringify(UNSENT_DRAFT_SMOKE_TEXT)});
  })()`), "Java-settled unsent draft before process exit", 15_000);
  smokeTrace("daily-unsent-draft-persisted");
  setImmediate(() => app.quit());
}

async function submitDailyRunningInput(
  prompt: string,
  placement: "steering" | "follow-up",
  action: RegExp,
): Promise<void> {
  const window = mainWindow;
  if (window === undefined || window.isDestroyed()) {
    throw new Error(`${placement} input submission lost its Renderer`);
  }
  const exactPrompt = JSON.stringify(prompt);
  const actionSource = JSON.stringify(action.source);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[contenteditable="true"][role="textbox"]');
    if (!(editor instanceof HTMLElement)) return false;
    editor.focus();
    document.execCommand('selectAll', false);
    document.execCommand('insertText', false, ${exactPrompt});
    const pattern = new RegExp(${actionSource}, 'u');
    const submit = [...document.querySelectorAll('button')].find((button) =>
      pattern.test(button.textContent?.trim() ?? ''));
    return submit instanceof HTMLButtonElement && !submit.disabled;
  })()`), `${placement} input readiness`, 15_000);
  const receiptObserved = await window.webContents.executeJavaScript(`new Promise((resolve) => {
    const pattern = new RegExp(${actionSource}, 'u');
    const submit = [...document.querySelectorAll('button')].find((button) =>
      pattern.test(button.textContent?.trim() ?? ''));
    if (!(submit instanceof HTMLButtonElement) || submit.disabled) {
      resolve(false);
      return;
    }
    const matchesReceipt = (candidate) => candidate instanceof HTMLElement
      && candidate.matches('[data-pending-input-dock] [data-input-placement]')
      && candidate.dataset.inputPlacement === ${JSON.stringify(placement)}
      && candidate.dataset.inputStatus === 'pending'
      && candidate.innerText.includes(${exactPrompt});
    const containsReceipt = (node) => {
      if (matchesReceipt(node)) return true;
      return node instanceof HTMLElement
        && [...node.querySelectorAll('[data-pending-input-dock] [data-input-placement]')].some(matchesReceipt);
    };
    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      observer.disconnect();
      clearTimeout(timeout);
      resolve(value);
    };
    const observer = new MutationObserver((records) => {
      for (const record of records) {
        if ([...record.addedNodes].some(containsReceipt)) {
          finish(true);
          return;
        }
      }
      const current = [...document.querySelectorAll('[data-pending-input-dock] [data-input-placement]')];
      if (current.some(matchesReceipt)) finish(true);
    });
    observer.observe(document.body, { childList: true, subtree: true, attributes: true });
    const timeout = setTimeout(() => finish(false), 15_000);
    submit.click();
    const current = [...document.querySelectorAll('[data-pending-input-dock] [data-input-placement]')];
    if (current.some(matchesReceipt)) finish(true);
  })`, true);
  if (receiptObserved !== true) {
    throw new Error(`${placement} input receipt was never rendered after submission`);
  }
}

async function driveSessionResumeSmoke(): Promise<void> {
  const window = mainWindow;
  if (DESKTOP_SMOKE_MODE !== "session-resume" || window === undefined || window.isDestroyed()) return;
  await waitForSmokeText("Fix Main.value, run the matching Java check, and leave reviewable evidence.", 20_000);
  await waitForSmokeText("The fix is implemented and the matching Java check passed.", 20_000);
  await waitForSmokeCopy(/Task delivered|任务已交付/u, "restored task delivery", 20_000);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const structured = document.querySelector('[data-structured-user-input]');
    return structured instanceof HTMLElement && structured.innerText.includes('Main.java');
  })()`), "Java-issued structured prompt after full-process Session resume", 15_000);
  smokeTrace("session-structured-prompt-restored");
  await clickSmokeButton(/^(Goal|目标)$/u, "restored task goal open");
  await assertDailyTaskBriefDialog();
  await clickSmokeButton(/^(Cancel|取消)$/u, "restored task goal close");
  const restored = await window.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    return selected instanceof HTMLElement
      && (selected.dataset.sessionId ?? '').length > 0
      && document.querySelectorAll('[data-session-id]').length === 2;
  })()`);
  if (restored !== true) throw new Error("the restarted Desktop did not restore one exact delivered task");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement && editor.innerText.includes(${JSON.stringify(UNSENT_DRAFT_SMOKE_TEXT)});
  })()`), "unsent draft after full-process Session resume", 15_000);
  smokeTrace("session-unsent-draft-restored");
  smokeTrace("session-resume-complete");
  setImmediate(() => app.quit());
}

async function addDailyWorkspaceReference(query: string): Promise<void> {
  await clickSmokeButton(/^(Insert context reference|插入上下文引用)$/u, "daily context reference open");
  const encodedQuery = JSON.stringify(query);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const dialog = document.querySelector('[role="dialog"]');
    const input = dialog?.querySelector('input[placeholder]');
    if (!(input instanceof HTMLInputElement)) return false;
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set;
    setter?.call(input, ${encodedQuery});
    input.dispatchEvent(new Event('input', { bubbles: true }));
    return input.value === ${encodedQuery};
  })()`) ?? Promise.resolve(false), "daily context reference search", 15_000);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const option = [...document.querySelectorAll('[role="dialog"] [role="option"]')].find((candidate) =>
      candidate.textContent?.includes(${encodedQuery}) === true);
    if (!(option instanceof HTMLButtonElement)) return false;
    option.click();
    return option.getAttribute('aria-selected') === 'true';
  })()`) ?? Promise.resolve(false), "daily context reference selection", 15_000);
  await clickSmokeButton(/^(Add context|加入上下文)$/u, "daily context reference add");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const reference = document.querySelector('[data-composer-input="true"] [data-reference-type="file"]');
    return reference instanceof HTMLElement && reference.textContent?.includes(${encodedQuery}) === true;
  })()`) ?? Promise.resolve(false), "daily structured context reference", 15_000);
}

async function allowDailyApproval(expectedTarget: string): Promise<void> {
  await waitForDailyApproval(expectedTarget, true);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(
    `document.querySelector('[data-approval-dock]') === null`,
  ) ?? Promise.resolve(false), `approval settlement ${expectedTarget}`, 15_000);
}

async function waitForDailyApproval(expectedTarget: string, allow = false): Promise<void> {
  const target = JSON.stringify(expectedTarget);
  const expectedTool = expectedTarget === "Main.java" ? "apply_patch"
    : expectedTarget === "javac" ? "run_command" : "";
  const tool = JSON.stringify(expectedTool);
  const shouldAllow = JSON.stringify(allow);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const dock = document.querySelector('[data-approval-dock]');
    if (!(dock instanceof HTMLElement) || !dock.innerText.includes(${target})) return false;
    if (${tool}.length > 0 && dock.dataset.approvalToolName !== ${tool}) return false;
    if (!${shouldAllow}) return true;
    const allow = [...dock.querySelectorAll('button')].find((button) =>
      /^(Allow once|仅允许本次)$/u.test(button.textContent?.trim() ?? ''));
    if (!(allow instanceof HTMLButtonElement) || allow.disabled) return false;
    allow.click();
    return true;
  })()`) ?? Promise.resolve(false), `approval ${expectedTarget}`, 15_000);
}

async function routeDailyApprovalThroughBackgroundTask(
  expectedTarget: string,
  inspectedSessionId: string,
): Promise<string> {
  const target = JSON.stringify(expectedTarget);
  const approvalSessionId: unknown = await mainWindow?.webContents.executeJavaScript(`(() => {
    const dock = document.querySelector('[data-approval-dock]');
    return dock instanceof HTMLElement ? dock.dataset.approvalSessionId ?? '' : '';
  })()`);
  if (typeof approvalSessionId !== "string" || approvalSessionId.length === 0) {
    throw new Error("background approval lost the exact task identity");
  }
  if (approvalSessionId === inspectedSessionId) {
    throw new Error("background approval was attributed to the inspected task");
  }
  await settleSmokeSessionSelection(inspectedSessionId, "inspect the delivered task during another task approval");
  const exactApprovalSession = JSON.stringify(approvalSessionId);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    if (document.querySelector('[data-approval-dock]') !== null) return false;
    const row = [...document.querySelectorAll('[data-session-id]')].find((candidate) =>
      candidate instanceof HTMLElement && candidate.dataset.sessionId === ${exactApprovalSession});
    const attention = row?.querySelector('[data-session-attention="approval"]');
    const open = [...document.querySelectorAll('button')].find((button) =>
      /^(Open task|打开该任务)$/u.test(button.textContent?.trim() ?? ''));
    return attention instanceof Element && open instanceof HTMLButtonElement && !open.disabled;
  })()`) ?? Promise.resolve(false), "background task approval attention", 15_000);
  smokeTrace("daily-background-approval-reachable");
  await clickSmokeButton(/^(Open task|打开该任务)$/u, "return to the exact task waiting for approval");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    const dock = document.querySelector('[data-approval-dock]');
    return selected instanceof HTMLElement
      && selected.dataset.sessionId === ${exactApprovalSession}
      && new URL(location.href).searchParams.get('session') === ${exactApprovalSession}
      && dock instanceof HTMLElement
      && dock.innerText.includes(${target});
  })()`) ?? Promise.resolve(false), "exact background approval task restoration", 15_000);
  smokeTrace("daily-background-approval-restored");
  return approvalSessionId;
}

async function routeDailyQuestionThroughBackgroundTask(
  expectedQuestion: string,
  inspectedSessionId: string,
  expectedQuestionSessionId: string,
): Promise<void> {
  const question = JSON.stringify(expectedQuestion);
  const questionSessionId: unknown = await mainWindow?.webContents.executeJavaScript(`(() => {
    const dock = document.querySelector('[data-question-dock]');
    return dock instanceof HTMLElement ? dock.dataset.questionSessionId ?? '' : '';
  })()`);
  if (typeof questionSessionId !== "string" || questionSessionId.length === 0) {
    throw new Error("background question lost the exact task identity");
  }
  if (questionSessionId !== expectedQuestionSessionId || questionSessionId === inspectedSessionId) {
    throw new Error("background question changed the task identity of the active work");
  }
  await settleSmokeSessionSelection(inspectedSessionId, "inspect the delivered task during another task question");
  const exactQuestionSession = JSON.stringify(questionSessionId);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    if (document.querySelector('[data-question-dock]') !== null) return false;
    const row = [...document.querySelectorAll('[data-session-id]')].find((candidate) =>
      candidate instanceof HTMLElement && candidate.dataset.sessionId === ${exactQuestionSession});
    const attention = row?.querySelector('[data-session-attention="question"]');
    const open = [...document.querySelectorAll('button')].find((button) =>
      /^(Open task|打开该任务)$/u.test(button.textContent?.trim() ?? ''));
    return attention instanceof Element && open instanceof HTMLButtonElement && !open.disabled;
  })()`) ?? Promise.resolve(false), "background task question attention", 15_000);
  smokeTrace("daily-background-question-reachable");
  await clickSmokeButton(/^(Open task|打开该任务)$/u, "return to the exact task waiting for an answer");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    const dock = document.querySelector('[data-question-dock]');
    return selected instanceof HTMLElement
      && selected.dataset.sessionId === ${exactQuestionSession}
      && new URL(location.href).searchParams.get('session') === ${exactQuestionSession}
      && dock instanceof HTMLElement
      && dock.innerText.includes(${question});
  })()`) ?? Promise.resolve(false), "exact background question task restoration", 15_000);
  smokeTrace("daily-background-question-restored");
}

async function answerDailyQuestion(answer: string): Promise<void> {
  const exactAnswer = JSON.stringify(answer);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const dock = document.querySelector('[data-question-dock]');
    if (!(dock instanceof HTMLElement)) return false;
    const option = [...dock.querySelectorAll('button')].find((button) =>
      button.textContent?.trim() === ${exactAnswer});
    if (!(option instanceof HTMLButtonElement) || option.disabled) return false;
    option.click();
    const submit = [...dock.querySelectorAll('button')].find((button) =>
      /^(Answer and continue|回答并继续)$/u.test(button.textContent?.trim() ?? ''));
    if (!(submit instanceof HTMLButtonElement) || submit.disabled) return false;
    submit.click();
    return true;
  })()`) ?? Promise.resolve(false), "exact question answer", 15_000);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(
    `document.querySelector('[data-question-dock]') === null`,
  ) ?? Promise.resolve(false), "question answer settlement", 15_000);
}

async function addDailyReviewFeedback(): Promise<void> {
  const feedback = "Replace the magic number with one named EXPECTED_VALUE constant and rerun javac.";
  const exactFeedback = JSON.stringify(feedback);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const roots = [document];
    for (let index = 0; index < roots.length; index += 1) {
      for (const candidate of roots[index].querySelectorAll('*')) {
        if (candidate.shadowRoot !== null) roots.push(candidate.shadowRoot);
      }
    }
    const line = roots.flatMap((root) => [
      ...root.querySelectorAll('[data-column-number="2"]'),
    ]).find((candidate) => candidate instanceof HTMLElement
      && candidate.dataset.lineType === 'change-addition');
    if (!(line instanceof HTMLElement)) return false;
    const pointerId = 1;
    line.dispatchEvent(new PointerEvent('pointerdown', {
      bubbles: true,
      composed: true,
      button: 0,
      buttons: 1,
      pointerId,
      pointerType: 'mouse',
      isPrimary: true,
    }));
    document.dispatchEvent(new PointerEvent('pointerup', {
      bubbles: true,
      composed: true,
      button: 0,
      buttons: 0,
      pointerId,
      pointerType: 'mouse',
      isPrimary: true,
    }));
    return document.querySelector('[data-review-comment-editor] textarea') instanceof HTMLTextAreaElement;
  })()`) ?? Promise.resolve(false), "review feedback line selection", 15_000);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-review-comment-editor]');
    const input = editor?.querySelector('textarea');
    if (!(input instanceof HTMLTextAreaElement)) return false;
    const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')?.set;
    if (setter === undefined) return false;
    setter.call(input, ${exactFeedback});
    input.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`) ?? Promise.resolve(false), "review feedback input", 15_000);
  await clickSmokeButton(/^(Add feedback|Add to task|加入反馈|加入任务)$/u, "review feedback add");
  await clickSmokeButton(/^(Edit feedback|编辑反馈)/u, "review feedback edit");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const reference = document.querySelector('[data-reference-type="review-comment"]');
    const remove = [...document.querySelectorAll('button')].find((button) =>
      /^(Remove|移除)/u.test(button.getAttribute('aria-label') ?? ''));
    return reference instanceof HTMLElement
      && reference.getAttribute('aria-label')?.includes(${exactFeedback}) === true
      && remove instanceof HTMLButtonElement;
  })()`) ?? Promise.resolve(false), "review feedback structured draft", 15_000);
  await clickSmokeButton(/^(Send|发送)$/u, "review feedback send");
}

async function updateDailyTaskBrief(): Promise<void> {
  await clickSmokeButton(/^(Goal|目标)$/u, "task goal open");
  const objective = JSON.stringify("Replace the magic value with one named constant and preserve Main.value behavior.");
  await clickSmokeButton(/^(Add criterion|添加标准)$/u, "task goal criterion add");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(
    `(() => {
      const dialog = document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]')?.closest('[role="dialog"]');
      return dialog !== null && [...dialog.querySelectorAll('input')].some((candidate) =>
        /verifiable completion condition|可验证的完成条件/u.test(candidate.placeholder));
    })()`,
  ) ?? Promise.resolve(false), "task goal criterion input", 15_000);
  await clickSmokeButton(/^(Add constraint|添加约束)$/u, "task goal constraint add");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(
    `(() => {
      const dialog = document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]')?.closest('[role="dialog"]');
      return dialog !== null && [...dialog.querySelectorAll('input')].some((candidate) =>
        /scope, compatibility|范围、兼容性/u.test(candidate.placeholder));
    })()`,
  ) ?? Promise.resolve(false), "task goal constraint input", 15_000);
  const criterion = JSON.stringify("The current javac check passes after the reviewed revision.");
  const constraint = JSON.stringify("Change only Main.java.");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(async () => {
    const dialog = document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]')?.closest('[role="dialog"]');
    const input = [...(dialog?.querySelectorAll('input') ?? [])].find((candidate) =>
      /verifiable completion condition|可验证的完成条件/u.test(candidate.placeholder));
    const inputSetter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set;
    if (!(input instanceof HTMLInputElement) || inputSetter === undefined) return false;
    inputSetter.call(input, ${criterion});
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise((resolvePromise) => setTimeout(resolvePromise, 50));
    return [...(dialog?.querySelectorAll('input') ?? [])].some((candidate) => candidate.value === ${criterion});
  })()`) ?? Promise.resolve(false), "task goal criterion", 15_000);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const dialog = document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]')?.closest('[role="dialog"]');
    const binding = dialog?.querySelector(
      'input[data-task-criterion-evidence-binding="current-verification"]',
    );
    if (!(binding instanceof HTMLInputElement)) return false;
    if (!binding.checked) binding.click();
    return binding.checked;
  })()`) ?? Promise.resolve(false), "task goal criterion evidence binding", 15_000);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(async () => {
    const dialog = document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]')?.closest('[role="dialog"]');
    const input = [...(dialog?.querySelectorAll('input') ?? [])].find((candidate) =>
      /scope, compatibility|范围、兼容性/u.test(candidate.placeholder));
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set;
    if (!(input instanceof HTMLInputElement) || setter === undefined) return false;
    setter.call(input, ${constraint});
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise((resolvePromise) => setTimeout(resolvePromise, 50));
    return [...(dialog?.querySelectorAll('input') ?? [])].some((candidate) => candidate.value === ${constraint});
  })()`) ?? Promise.resolve(false), "task goal constraint", 15_000);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(async () => {
    const dialog = document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]')?.closest('[role="dialog"]');
    const input = dialog?.querySelector('textarea');
    const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')?.set;
    if (!(input instanceof HTMLTextAreaElement) || setter === undefined) return false;
    setter.call(input, ${objective});
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise((resolvePromise) => setTimeout(resolvePromise, 50));
    return dialog?.querySelector('textarea')?.value === ${objective};
  })()`) ?? Promise.resolve(false), "task goal objective", 15_000);
  await clickSmokeButton(/^(Save goal|保存目标)$/u, "task goal save");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    return document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]') === null;
  })()`) ?? Promise.resolve(false), "task goal settlement", 15_000);
}

async function assertDailyTaskBriefInReview(): Promise<void> {
  const objective = JSON.stringify("Replace the magic value with one named constant and preserve Main.value behavior.");
  const criterion = JSON.stringify("The current javac check passes after the reviewed revision.");
  const constraint = JSON.stringify("Change only Main.java.");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const goal = document.querySelector('[data-review-task-goal]');
    if (!(goal instanceof HTMLDetailsElement)) return false;
    goal.open = true;
    const text = goal.innerText;
    return text.includes(${objective}) && text.includes(${criterion}) && text.includes(${constraint})
      && goal.querySelector('[data-criterion-evidence-status="verified"]') instanceof HTMLElement;
  })()`) ?? Promise.resolve(false), "review task goal evidence", 15_000);
}

async function assertDailyTaskBriefDialog(): Promise<void> {
  const objective = JSON.stringify("Replace the magic value with one named constant and preserve Main.value behavior.");
  const criterion = JSON.stringify("The current javac check passes after the reviewed revision.");
  const constraint = JSON.stringify("Change only Main.java.");
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const dialog = document.querySelector('[role="dialog"][data-open] [data-task-brief-dialog]')?.closest('[role="dialog"]');
    const objectiveInput = dialog?.querySelector('textarea');
    const values = [...(dialog?.querySelectorAll('input') ?? [])].map((candidate) => candidate.value);
    const binding = dialog?.querySelector(
      'input[data-task-criterion-evidence-binding="current-verification"]',
    );
    return objectiveInput instanceof HTMLTextAreaElement && objectiveInput.value === ${objective}
      && values.includes(${criterion}) && values.includes(${constraint})
      && binding instanceof HTMLInputElement && binding.checked;
  })()`) ?? Promise.resolve(false), "restored task goal evidence", 15_000);
}

async function ensureDailyReviewOpen(): Promise<void> {
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    if (document.querySelector('[data-review-surface]') instanceof HTMLElement) return true;
    const trigger = document.querySelector('button[data-review-panel-open]');
    if (!(trigger instanceof HTMLButtonElement) || trigger.disabled) return false;
    if (trigger.dataset.reviewPanelOpen === 'true') return true;
    trigger.click();
    return true;
  })()`) ?? Promise.resolve(false), "review open", 15_000);
}

async function clickSmokeButton(label: RegExp, action: string): Promise<void> {
  const source = label.toString();
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const pattern = ${source};
    const button = [...document.querySelectorAll('button')].find((candidate) =>
      pattern.test(candidate.textContent?.trim() ?? '')
      || pattern.test(candidate.getAttribute('aria-label')?.trim() ?? ''));
    if (!(button instanceof HTMLButtonElement) || button.disabled) return false;
    button.click();
    return true;
  })()`) ?? Promise.resolve(false), action, 15_000);
}

async function enterSmokePrompt(text: string, action: string): Promise<void> {
  const window = mainWindow;
  if (window === undefined || window.isDestroyed()) throw new Error(`${action} has no active Renderer`);
  // DOM focus alone can succeed inside a hidden BrowserWindow without routing native text to the editor.
  window.show();
  window.focus();
  window.webContents.focus();
  await waitForSmokeRenderer(async () => window.isFocused() && await window.webContents.executeJavaScript(
    "document.visibilityState === 'visible' && document.hasFocus()",
  ), `${action} native input foreground`, 5_000);
  await enterSmokeComposerText(window.webContents, text, action);
}

async function clickSmokeSelector(selector: string, action: string): Promise<void> {
  const encoded = JSON.stringify(selector);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const target = document.querySelector(${encoded});
    if (!(target instanceof HTMLButtonElement) || target.disabled) return false;
    target.click();
    return true;
  })()`) ?? Promise.resolve(false), action, 15_000);
}

async function clickSmokeTab(value: string, action: string): Promise<void> {
  const selector = JSON.stringify(`[role="tab"][data-tab-value="${value}"]`);
  await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
    const tab = document.querySelector(${selector});
    if (!(tab instanceof HTMLButtonElement) || tab.disabled) return false;
    tab.click();
    return tab.getAttribute('aria-selected') === 'true';
  })()`) ?? Promise.resolve(false), action, 15_000);
}

async function selectedSmokeSessionId(action: string): Promise<string> {
  const sessionId: unknown = await mainWindow?.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    return selected instanceof HTMLElement ? selected.dataset.sessionId ?? '' : '';
  })()`);
  if (typeof sessionId !== "string" || sessionId.length === 0) {
    throw new Error(`${action} is unavailable`);
  }
  return sessionId;
}

async function settleSmokeSessionSelection(targetSessionId: string, action: string): Promise<number> {
  // Foreground interaction latency cannot be measured in an occluded page.
  // Establish visibility before starting the clock, never substitute a timer
  // for a frame or change the shipping app's background scheduling policy.
  const window = mainWindow;
  if (window === undefined) throw new Error(`${action} has no active Renderer`);
  window.show();
  window.focus();
  window.webContents.focus();
  await waitForSmokeRenderer(async () => window.isFocused() && await window.webContents.executeJavaScript(
    "document.visibilityState === 'visible' && document.hasFocus()",
  ), `${action} requires a visible Desktop window`, 5_000);
  process.stdout.write(`[desktop-probe] selection:start:${action}\n`);
  if (mainWindow !== undefined) {
    process.stdout.write(`[desktop-probe] window:${JSON.stringify({
      visible: mainWindow.isVisible(), minimized: mainWindow.isMinimized(),
      focused: mainWindow.isFocused(),
      throttling: mainWindow.webContents.backgroundThrottling,
    })}\n`);
  }
  const execution = mainWindow?.webContents.executeJavaScript(
    smokeSessionSelectionExpression(targetSessionId, action),
  );
  if (execution === undefined) throw new Error(`${action} has no active Renderer`);
  let watchdog: ReturnType<typeof setTimeout> | undefined;
  const measured: unknown = await Promise.race([
    execution,
    new Promise<never>((_, reject) => {
      watchdog = setTimeout(() => reject(new Error(`${action} Renderer selection watchdog expired`)), 20_000);
    }),
  ]).finally(() => {
    if (watchdog !== undefined) clearTimeout(watchdog);
  });
  if (typeof measured !== "number" || !Number.isFinite(measured) || measured < 0) {
    throw new Error(`${action} returned invalid Renderer timing evidence`);
  }
  process.stdout.write(`[desktop-probe] selection:complete:${action}\n`);
  return measured;
}

async function installSmokeLongTaskObserver(window: BrowserWindow): Promise<void> {
  const installed = await window.webContents.executeJavaScript(`(() => {
    if (!('PerformanceObserver' in window)) return false;
    window.__longoSmokeLongTasks = [];
    const supported = PerformanceObserver.supportedEntryTypes?.includes('longtask') === true;
    if (!supported) return false;
    window.__longoSmokeLongTaskObserver?.disconnect();
    window.__longoSmokeLongTaskObserver = new PerformanceObserver((list) => {
      for (const entry of list.getEntries()) window.__longoSmokeLongTasks.push(entry.duration);
    });
    window.__longoSmokeLongTaskObserver.observe({ type: 'longtask', buffered: true });
    return true;
  })()`);
  if (installed !== true) throw new Error("Chromium Long Tasks API is unavailable in the Desktop Renderer");
}

async function resetSmokeLongTasks(window: BrowserWindow): Promise<void> {
  const reset = await window.webContents.executeJavaScript(`(() => {
    if (!Array.isArray(window.__longoSmokeLongTasks)) return false;
    window.__longoSmokeLongTasks.length = 0;
    return true;
  })()`);
  if (reset !== true) throw new Error("Desktop Renderer Long Task evidence was not initialized");
}

async function readSmokeLongTasks(window: BrowserWindow): Promise<readonly number[]> {
  const durations: unknown = await window.webContents.executeJavaScript(`(() =>
    Array.isArray(window.__longoSmokeLongTasks)
      ? window.__longoSmokeLongTasks.filter((duration) => Number.isFinite(duration))
      : null
  )()`);
  if (!Array.isArray(durations) || !durations.every((duration) => typeof duration === "number")) {
    throw new Error("Desktop Renderer Long Task evidence is invalid");
  }
  return durations;
}

async function recordSmokeMemory(window: BrowserWindow, phase = ""): Promise<void> {
  const metrics = app.getAppMetrics();
  const rendererPid = window.webContents.getOSProcessId();
  const renderer = metrics.find((metric) => metric.pid === rendererPid);
  if (renderer === undefined) throw new Error("Desktop Renderer memory evidence is unavailable");
  const rendererHeap: unknown = await window.webContents.executeJavaScript(`(() => {
    const memory = performance.memory;
    return memory && Number.isFinite(memory.usedJSHeapSize) && Number.isFinite(memory.totalJSHeapSize)
      ? {
          used: memory.usedJSHeapSize,
          total: memory.totalJSHeapSize,
          domNodes: document.getElementsByTagName('*').length,
        }
      : null;
  })()`);
  if (rendererHeap === null || typeof rendererHeap !== "object"
      || !("used" in rendererHeap) || typeof rendererHeap.used !== "number"
      || !("total" in rendererHeap) || typeof rendererHeap.total !== "number"
      || !("domNodes" in rendererHeap) || typeof rendererHeap.domNodes !== "number") {
    throw new Error("Desktop Renderer heap evidence is unavailable");
  }
  let totalWorkingSetKilobytes = 0;
  for (const metric of metrics) {
    totalWorkingSetKilobytes += metric.memory.workingSetSize;
  }
  const prefix = phase.length === 0 ? "" : `memory-${phase}-`;
  smokeMetric(`${prefix}app-working-set-mb`, totalWorkingSetKilobytes / 1_024);
  smokeMetric(`${prefix}renderer-working-set-mb`, renderer.memory.workingSetSize / 1_024);
  smokeMetric(`${prefix}renderer-used-js-heap-mb`, rendererHeap.used / (1_024 * 1_024));
  smokeMetric(`${prefix}renderer-total-js-heap-mb`, rendererHeap.total / (1_024 * 1_024));
  smokeMetric(`${prefix}renderer-dom-nodes`, rendererHeap.domNodes);
}

function nativeWindowsPackagedSmoke(): boolean {
  return process.platform === "win32" && app.isPackaged;
}

async function selectNativeWindowsSmokeFullAccess(): Promise<void> {
  if (!nativeWindowsPackagedSmoke()) return;
  requireNativeWindowsSmokeFixture(process.platform, process.env);
  const selected = () => mainWindow?.webContents.executeJavaScript(`(() => {
    const trigger = [...document.querySelectorAll('[role="combobox"]')].find((candidate) =>
      /^(Choose task permissions|选择任务权限)$/u.test(candidate.getAttribute('aria-label') ?? ''));
    return trigger instanceof HTMLElement
      && /^(Full access|完全访问权限)/u.test(trigger.innerText.trim());
  })()`) ?? Promise.resolve(false);
  if (!await selected()) {
    await clickSmokeButton(/^(Choose task permissions|选择任务权限)$/u, "fixture explicit permission selection");
    await waitForSmokeRenderer(() => mainWindow?.webContents.executeJavaScript(`(() => {
      const option = [...document.querySelectorAll('[role="option"]')].find((candidate) =>
        /^(Full access|完全访问权限)/u.test(candidate.textContent?.trim() ?? ''));
      if (!(option instanceof HTMLElement) || option.getAttribute('aria-disabled') === 'true') return false;
      option.click();
      return true;
    })()`) ?? Promise.resolve(false), "fixture Full access option");
    await waitForSmokeRenderer(selected, "fixture explicit Full access acknowledgement");
  }
  smokeTrace("windows-explicit-full-access");
}

async function driveWindowsSandboxRefusalSmoke(generation: number): Promise<void> {
  if (!nativeWindowsPackagedSmoke() || generation !== 1) {
    throw new Error("Unexpected native Windows sandbox refusal scenario");
  }
  requireNativeWindowsSmokeFixture(process.platform, process.env);
  const window = mainWindow;
  if (window === undefined || window.isDestroyed()) throw new Error("Windows refusal smoke has no Renderer");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const trigger = [...document.querySelectorAll('[role="combobox"]')].find((candidate) =>
      /^(Choose task permissions|选择任务权限)$/u.test(candidate.getAttribute('aria-label') ?? ''));
    return trigger instanceof HTMLElement
      && /^(Request approval|请求批准)/u.test(trigger.innerText.trim());
  })()`), "native Windows default approval policy");
  const prompt = "Verify unsupported native Windows sandbox admission.";
  await enterSmokePrompt(prompt, "native Windows default task submission");
  await clickSmokeButton(/^(Send|发送)$/u, "native Windows default task submission");
  await waitForSmokeCopy(
    /(?:This task requires a local command sandbox\. The native Windows host does not provide one\.|此任务需要本地命令沙箱，Windows 原生版本暂不支持。)/u,
    "native Windows sandbox refusal",
  );
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement && editor.innerText.trim() === ${JSON.stringify(prompt)}
      && document.querySelectorAll('[data-session-selected]').length === 0;
  })()`), "refused task retains draft without creating a Session");
  smokeTrace("windows-default-sandbox-refused");
  setImmediate(() => app.quit());
}

async function driveActiveRunRendererCrashSmoke(generation: number): Promise<void> {
  const window = mainWindow;
  if (DESKTOP_SMOKE_MODE !== "active-run-crash" || window === undefined || window.isDestroyed()) return;
  if (generation === 1) {
    await selectNativeWindowsSmokeFullAccess();
    await enterSmokePrompt(nativeWindowsPackagedSmoke()
      ? "Prove active Electron Renderer recovery with one bounded workspace inventory."
      : "Prove active Electron Renderer recovery with one bounded command.", "active task submission");
    await clickSmokeButton(/^(Send|发送)$/u, "active task submission");
    smokeTrace("active-task-sent");
    await waitForSmokeText("Streaming checkpoint before renderer recovery.");
    smokeTrace("active-stream-visible");
    smokeTrace("active-stream-crash-injected");
    void crashRendererForSmoke(window);
    return;
  }
  if (generation === 2) {
    await waitForSmokeText("Streaming checkpoint before renderer recovery.");
    smokeTrace("active-streaming-recovered");
    if (nativeWindowsPackagedSmoke()) {
      // Native Windows cannot provide the approval-gated command sandbox.
      // The explicitly selected fixture policy exercises a read-only tool.
      await waitForSmokeText("Active Run recovered through streaming and read-only tool execution.", 20_000);
      await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
        `document.querySelector('[data-approval-dock]') === null`,
      ), "read-only Windows tool settlement");
      smokeTrace("active-read-tool-recovered");
      smokeTrace("active-run-complete");
      setImmediate(() => app.quit());
      return;
    }
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
      `document.querySelector('[data-approval-dock]') !== null`,
    ), "approval after streaming recovery");
    smokeTrace("active-approval-visible");
    smokeTrace("active-approval-crash-injected");
    void crashRendererForSmoke(window);
    return;
  }
  if (generation === 3) {
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
      `document.querySelector('[data-approval-dock]') !== null`,
    ), "approval recovery");
    smokeTrace("active-approval-recovered");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const dock = document.querySelector('[data-approval-dock]');
      const allow = dock === null ? undefined : [...dock.querySelectorAll('button')]
        .find((button) => /^(Allow once|仅允许本次)$/u.test(button.textContent?.trim() ?? ''));
      if (!(allow instanceof HTMLButtonElement) || allow.disabled) return false;
      allow.click();
      return true;
    })()`), "approval decision");
    smokeTrace("active-approval-allowed");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
      `document.querySelector('[data-approval-dock]') === null`,
    ), "approval settlement");
    smokeTrace("active-tool-crash-injected");
    void crashRendererForSmoke(window);
    return;
  }
  if (generation === 4) {
    await waitForSmokeText("Active Run recovered through streaming, approval, and tool execution.", 20_000);
    smokeTrace("active-tool-recovered");
    smokeTrace("active-run-complete");
    setImmediate(() => app.quit());
    return;
  }
  throw new Error(`unexpected active Renderer generation ${String(generation)}`);
}

async function driveActiveHostCrashSmoke(generation: number): Promise<void> {
  const window = mainWindow;
  if (DESKTOP_SMOKE_MODE !== "active-host-crash" || window === undefined || window.isDestroyed()) return;
  if (generation === 1) {
    await selectNativeWindowsSmokeFullAccess();
    await enterSmokePrompt("Prove safe recovery after the Java Host stops during an active task.", "active Host task submission");
    await clickSmokeButton(/^(Send|发送)$/u, "active Host task submission");
    smokeTrace("active-host-task-sent");
    if (nativeWindowsPackagedSmoke()) {
      await waitForSmokeText("Streaming checkpoint before Java Host recovery.", 20_000);
      await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
        `document.querySelector('[data-approval-dock]') === null`,
      ), "native Windows explicit Full access patch settlement");
      smokeTrace("active-host-patch-full-access-settled");
    } else {
      await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
        `document.querySelector('[data-approval-dock]') !== null`,
      ), "interrupted workspace patch approval", 20_000);
      await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
        const dock = document.querySelector('[data-approval-dock]');
        const allow = dock === null ? undefined : [...dock.querySelectorAll('button')]
          .find((button) => /^(Allow once|仅允许本次)$/u.test(button.textContent?.trim() ?? ''));
        if (!(allow instanceof HTMLButtonElement) || allow.disabled) return false;
        allow.click();
        return true;
      })()`), "interrupted workspace patch decision");
      await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
        `document.querySelector('[data-approval-dock]') === null`,
      ), "interrupted workspace patch settlement");
      smokeTrace("active-host-patch-approved");
      await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
        const activity = document.querySelector('[data-context-status="running"]');
        const liveCommentary = document.querySelector('[data-timeline-commentary]');
        // A running status rail may be hidden while the streamed candidate owns
        // the active surface. Both are Java-authoritative evidence that the
        // approved ToolResult crossed the Step boundary into the next turn.
        return (activity instanceof HTMLElement
          && activity.dataset.modelActivityPhase === 'reasoning')
          || liveCommentary !== null
          || document.body.textContent?.includes('Streaming checkpoint before Java Host recovery.') === true;
      })()`), "active Provider turn after approved workspace patch");
    }
    // Terminal Changes remain withheld until the interrupted Run settles, but
    // provisional model text is intentionally visible while the turn streams.
    smokeTrace("active-host-change-preserved");
    smokeTrace("active-host-stream-active");
    const child = javaHost;
    if (child === undefined || child.exitCode !== null || child.signalCode !== null) {
      throw new Error("active Java Host was unavailable for crash injection");
    }
    smokeTrace("active-host-java-crash-injected");
    child.kill("SIGKILL");
    return;
  }
  if (generation === 2) {
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const tasks = [...document.querySelectorAll('[data-session-selected]')];
      const task = tasks.find((candidate) =>
        candidate instanceof HTMLElement
        && candidate.dataset.sessionContinuation === 'RECOVERY_REQUIRED');
      if (!(task instanceof HTMLElement)) return false;
      if (task.dataset.sessionSelected !== 'true') {
        const select = task.querySelector('button');
        if (!(select instanceof HTMLButtonElement)) return false;
        select.click();
      }
      return true;
    })()`), "Host-owned interrupted Session recovery state", 20_000);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const selected = document.querySelector('[data-session-selected="true"]');
      return selected instanceof HTMLElement
        && selected.dataset.sessionContinuation === 'RECOVERY_REQUIRED';
    })()`), "interrupted Session selection");
    smokeTrace("active-host-recovery-required");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const result = document.querySelector('[data-task-completion][data-completion-readiness="interrupted"]');
      const recoveryRail = document.querySelector('[data-context-status="warning"]');
      const visibleRecoveryActions = [...document.querySelectorAll('button')].filter((button) =>
        /^(Continue task|继续任务)$/u.test(button.textContent?.trim() ?? '')
        && button instanceof HTMLElement && button.offsetParent !== null);
      return (result instanceof HTMLElement || recoveryRail instanceof HTMLElement)
        && visibleRecoveryActions.length === 1
        && document.querySelector('[data-timeline-recovery-action]') === null;
    })()`), "interrupted result and unique recovery action", 20_000);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      // Recovery may be shown in the compact completion card or in the
      // contextual status rail, depending on the persisted Review layout.
      // Both are valid product surfaces; smoke the user-visible intent rather
      // than assuming one DOM owner.
      const review = [...document.querySelectorAll('button')].find((button) =>
        /^(Review changes|审查变更|Expand review|展开审查|View details|查看详情)$/u.test(button.textContent?.trim() ?? '')
        && button instanceof HTMLElement && button.offsetParent !== null);
      if (!(review instanceof HTMLButtonElement) || review.disabled) return false;
      review.click();
      return true;
    })()`), "interrupted preserved changes open");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      if (document.querySelector('[data-review-surface]') === null) return false;
      if ([...document.querySelectorAll('button')].some((button) =>
        button.textContent?.includes('Interrupted.java'))) return true;
      // The compact status rail opens Review on Evidence. Move to Changes
      // before asserting the file-level diff so both persisted layouts are
      // covered by the same user journey.
      const tab = document.querySelector('[role="tab"][data-tab-value="changes"]');
      if (!(tab instanceof HTMLButtonElement) || tab.disabled) return false;
      if (tab.getAttribute('aria-selected') !== 'true') tab.click();
      return false;
    })()`), "interrupted preserved file review", 20_000);
    smokeTrace("active-host-interrupted-review");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const back = [...document.querySelectorAll('button')].find((button) =>
        /^(Back to review|Back to task|返回审查总览|返回任务)$/u.test(button.textContent?.trim() ?? ''));
      if (!(back instanceof HTMLButtonElement) || back.disabled) return false;
      back.click();
      return true;
    })()`), "interrupted review overview return");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const result = document.querySelector(
        '[data-task-completion="incomplete"][data-completion-readiness="interrupted"]',
      );
      const action = [...document.querySelectorAll('button')].find((button) =>
        /^(Continue task|继续任务)$/u.test(button.textContent?.trim() ?? '')
        && button instanceof HTMLElement && button.offsetParent !== null);
      if (!(action instanceof HTMLButtonElement) || action.disabled) return false;
      action.click();
      return true;
    })()`), "review-owned safe recovery preparation");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const tasks = [...document.querySelectorAll('[data-session-selected]')];
      // Recovery is a continuation of one user-visible task, not a second
      // sidebar task. The selected leaf retains the exact lineage evidence.
      if (tasks.length !== 1) return false;
      const recovery = tasks.find((candidate) =>
        candidate instanceof HTMLElement
        && (candidate.dataset.sessionForkedFrom ?? '').length > 0);
      if (!(recovery instanceof HTMLElement)) return false;
      if (recovery.dataset.sessionSelected !== 'true') {
        const select = recovery.querySelector('button');
        if (!(select instanceof HTMLButtonElement)) return false;
        select.click();
      }
      return true;
    })()`), "published recovery branch", 20_000);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      if (document.querySelector('[data-context-status="running"]') !== null) return true;
      const back = [...document.querySelectorAll('button')].find((button) =>
        /^(Back to task|返回任务)$/u.test(button.textContent?.trim() ?? ''));
      if (!(back instanceof HTMLButtonElement) || back.disabled) return false;
      back.click();
      return true;
    })()`), "automatic recovery task return");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const activity = document.querySelector('[data-context-status="running"]');
      const liveCommentary = document.querySelector('[data-timeline-commentary]');
      // A visible candidate intentionally replaces the redundant status rail.
      // Either surface proves the Recovery Run crossed its start boundary.
      const active = (activity instanceof HTMLElement
        && activity.dataset.modelActivityPhase === 'reasoning')
        || liveCommentary !== null;
      return active && document.querySelector('[data-recovery-boundary]') === null;
    })()`), "automatic recovery continuation", 20_000);
    smokeTrace("active-host-recovery-continued");
    setImmediate(() => app.quit());
    return;
  }
  throw new Error(`unexpected active Host generation ${String(generation)}`);
}

async function driveProviderUnknownRecoverySmoke(generation: number): Promise<void> {
  const window = mainWindow;
  if (DESKTOP_SMOKE_MODE !== "provider-unknown-recovery"
      || window === undefined || window.isDestroyed()) return;
  if (generation !== 1) throw new Error(`unexpected Provider UNKNOWN generation ${String(generation)}`);
  await enterSmokePrompt("Explain the confirmed workspace state without changing files.", "Provider UNKNOWN task submission");
  await clickSmokeButton(/^(Send|发送)$/u, "Provider UNKNOWN task submission");
  smokeTrace("provider-unknown-task-sent");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const copy = document.body.textContent ?? '';
    const safeActions = [...document.querySelectorAll('button')].filter((button) =>
      /^(Continue task|继续任务)$/u.test(button.textContent?.trim() ?? ''));
    return /(?:Outcome needs review|Operation needs review|结果待确认|操作结果待确认)/u.test(copy)
      && /(?:will not retry automatically|不会自动重试)/iu.test(copy)
      && safeActions.length === 1;
  })()`), "user-facing Provider UNKNOWN boundary", 20_000);
  smokeTrace("provider-unknown-visible");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const actions = [...document.querySelectorAll('button')].filter((button) =>
      /^(Continue task|继续任务)$/u.test(button.textContent?.trim() ?? ''));
    if (actions.length !== 1 || !(actions[0] instanceof HTMLButtonElement) || actions[0].disabled) return false;
    actions[0].click();
    return true;
  })()`), "unique safe resume action");
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    return selected instanceof HTMLElement
      && selected.dataset.sessionContinuation === 'RECOVERY'
      && document.querySelector('[data-recovery-boundary]') !== null;
  })()`), "Host-issued Provider recovery branch", 20_000);
  smokeTrace("provider-recovery-prepared");
  smokeTrace("provider-recovery-sent");
  await waitForSmokeText("Safe recovery used confirmed local evidence and did not replay the uncertain turn.", 20_000);
  await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const selected = document.querySelector('[data-session-selected="true"]');
    return selected instanceof HTMLElement
      && selected.dataset.sessionContinuation === 'NORMAL'
      && document.querySelectorAll('[data-session-selected]').length === 1
      && document.querySelector('[data-recovery-boundary]') === null;
  })()`), "settled logical task recovery", 20_000);
  smokeTrace("provider-recovery-complete");
  setImmediate(() => app.quit());
}

async function driveProjectTaskSwitchSmoke(generation: number): Promise<void> {
  const window = mainWindow;
  if (DESKTOP_SMOKE_MODE !== "project-task-switch" || window === undefined || window.isDestroyed()) return;
  const configuredTarget = process.env.LONGO_DESKTOP_SMOKE_TARGET_WORKSPACE?.trim() ?? "";
  const targetWorkspace = canonicalWorkspaceDirectory(configuredTarget);
  if (targetWorkspace === undefined) throw new Error("project task switch smoke requires a canonical target workspace");
  if (generation === 1) {
    const sourceWorkspace = activeWorkspace;
    if (sourceWorkspace === undefined || targetWorkspace === sourceWorkspace) {
      throw new Error("project task switch smoke requires two distinct canonical workspaces");
    }
    await selectNativeWindowsSmokeFullAccess();
    await enterSmokePrompt("Verify exact task resume across local projects.", "cross-project task");
    // A separate key press submits the draft after its trusted text input was observed.
    await sendSmokeComposerEnter(window.webContents);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
      "window.__longoComposerInput.some((event) => event.type === 'keydown' && event.key === 'Enter' && event.trusted && event.inComposer)",
    ), "cross-project Composer Enter");
    smokeTrace("project-switch-task-sent");
    try {
      await waitForSmokeText("Cross-project task resume is verified.", 20_000);
    } finally {
      smokeTrace(`project-switch-input:${await window.webContents.executeJavaScript(readSmokeComposerInput)}`);
    }
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const selected = document.querySelector('[data-session-selected="true"]');
      if (!(selected instanceof HTMLElement)
        || selected.dataset.sessionContinuation !== 'NORMAL') return false;
      return selected.dataset.sessionPhase === 'completed'
        || selected.dataset.sessionPhase === 'answered'
        || selected.dataset.sessionOutcome === 'answered'
        || selected.dataset.sessionThreadState === 'done';
    })()`), "completed cross-project task settlement", 20_000);
    smokeTrace("project-switch-task-complete");
    const selected = await window.webContents.executeJavaScript(`(() => {
      const row = document.querySelector('[data-session-selected="true"]');
      return row instanceof HTMLElement ? row.dataset.sessionId ?? '' : '';
    })()`);
    if (!isSessionNavigationId(selected)) throw new Error("completed task identity was not projected");
    smokeProjectSessionId = selected;
    smokeProjectSourceWorkspace = sourceWorkspace;
    smokeTrace("project-switch-to-target");
    if (!await switchWorkspace(targetWorkspace)) throw new Error("target project did not open");
    return;
  }
  if (generation === 2) {
    if (smokeProjectSourceWorkspace.length === 0) throw new Error("source project identity was not retained");
    const sourcePath = JSON.stringify(smokeProjectSourceWorkspace);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const project = document.querySelector('[data-project-path=' + CSS.escape(${sourcePath}) + ']');
      if (!(project instanceof HTMLButtonElement)) return false;
      const disclosure = project.parentElement?.querySelector('[data-project-disclosure]');
      if (!(disclosure instanceof HTMLButtonElement)) return false;
      if (disclosure.getAttribute('aria-expanded') !== 'true') disclosure.click();
      return true;
    })()`), "inactive project expansion", 20_000);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const task = document.querySelector('[data-project-session-id=' + CSS.escape(${JSON.stringify(smokeProjectSessionId)}) + ']');
      return task instanceof HTMLButtonElement;
    })()`), "inactive project task catalog", 20_000);
    smokeTrace("project-switch-catalog-visible");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
      const task = document.querySelector('[data-project-session-id=' + CSS.escape(${JSON.stringify(smokeProjectSessionId)}) + ']');
      if (!(task instanceof HTMLButtonElement) || task.disabled) return false;
      task.click();
      return true;
    })()`), "inactive project task open");
    smokeTrace("project-switch-task-opened");
    return;
  }
  if (generation === 3) {
    const expression = smokeProjectTaskRestorationExpression(smokeProjectSessionId, "Cross-project task resume is verified.");
    let observation = "Renderer unavailable";
    await waitForSmokeRenderer(async () => {
      if (activeWorkspace !== smokeProjectSourceWorkspace) {
        observation = "source workspace inactive";
        return false;
      }
      observation = await window.webContents.executeJavaScript(expression);
      return observation === "restored";
    }, () => `exact cross-project task restoration (${observation})`, 20_000);
    smokeTrace("project-switch-task-restored");
    setImmediate(() => app.quit());
    return;
  }
  throw new Error(`unexpected project task switch generation ${String(generation)}`);
}

async function waitForSmokeText(text: string, timeoutMs = 15_000): Promise<void> {
  const escaped = JSON.stringify(text);
  await waitForSmokeRenderer(
    () => mainWindow?.webContents.executeJavaScript(
      `${smokeRenderedTextExpression()}.includes(${escaped}) === true`,
    )
      ?? Promise.resolve(false),
    `text ${text}`,
    timeoutMs,
  );
}

async function waitForSmokeCopy(copy: RegExp, label: string, timeoutMs = 15_000): Promise<void> {
  const source = copy.toString();
  await waitForSmokeRenderer(
    () => mainWindow?.webContents.executeJavaScript(
      `(${source}).test(${smokeRenderedTextExpression()})`,
    ) ?? Promise.resolve(false),
    label,
    timeoutMs,
  );
}

async function waitForSmokeRenderer(
  probe: () => Promise<unknown>,
  label: string | (() => string),
  timeoutMs = 15_000,
): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      if (await probe() === true) return;
    } catch {
      // A crash can reject an in-flight executeJavaScript call. The new
      // generation will own the next state-machine step.
    }
    await new Promise<void>((resolvePromise) => setTimeout(resolvePromise, 50));
  }
  let visibleText = "";
  let readinessDiagnostic = "";
  try {
    const rendered = await mainWindow?.webContents.executeJavaScript(smokeRenderedTextExpression());
    if (typeof rendered === "string") visibleText = boundedDiagnostic(rendered);
    const diagnostics = await mainWindow?.webContents.executeJavaScript(smokeReadinessExpression);
    if (diagnostics !== undefined) readinessDiagnostic = `; readiness: ${JSON.stringify(diagnostics)}`;
  } catch {
    // A mechanical Shadow DOM renderer can invalidate the richer diagnostic
    // walk while the page itself remains alive. Fall back to the native light
    // DOM text so connection and protocol notices are never hidden.
    try {
      const rendered = await mainWindow?.webContents.executeJavaScript(
        "document.body instanceof HTMLElement ? document.body.innerText : ''",
      );
      if (typeof rendered === "string") visibleText = boundedDiagnostic(rendered);
    } catch {
      // Preserve the original readiness failure when the Renderer disappeared.
    }
  }
  throw new Error(
    `${typeof label === "string" ? label : label()} did not become ready within ${String(timeoutMs)}ms`
      + readinessDiagnostic
      + (visibleText.length === 0 ? "" : `; visible product text: ${visibleText}`),
  );
}
