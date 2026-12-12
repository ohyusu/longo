import { createElement, StrictMode, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import { authenticateRendererHost } from "@/app/bootstrap/authenticate-browser";
import { createAppRuntime } from "@/app/bootstrap/create-app-runtime";
import { startupFailurePresentation } from "@/app/bootstrap/startup-failure";
import {
  renderStartupFailureSurface,
  startupFailureI18n,
} from "@/app/bootstrap/startup-failure-surface";
import { installExternalFileDropGuard } from "@/app/security/external-file-drop";
import "@/design/theme/index.css";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import {
  loadProductI18n,
  ProductI18nProvider,
  resolveProductLocale,
} from "@/product/i18n/product-i18n";

installExternalFileDropGuard();

async function start(): Promise<void> {
  const initialLocale = resolveProductLocale("", navigator.language);
  const localeReady = loadProductI18n(initialLocale);
  const bootstrap = await authenticateRendererHost();
  const platform = resolvePlatformBridge();
  const [runtime] = await Promise.all([
    createAppRuntime(bootstrap),
    localeReady,
  ]);
  const root = document.querySelector("#root");
  if (!(root instanceof HTMLElement)) throw new Error("startup.rootMissing");
  let surface: ReactNode;
  if ("sessions" in runtime) {
    document.documentElement.lang = initialLocale;
    surface = <ProductI18nProvider locale={initialLocale}>
      {createElement((await import("@/product/session/session-workbench")).SessionWorkbench, { store: runtime.sessions, platform })}
    </ProductI18nProvider>;
  } else {
    const [{ Workbench }, { ProjectionProvider }] = await Promise.all([
      import("@/product/shell/workbench"), import("@/projection/react/projection-context"),
    ]);
    surface = <ProjectionProvider store={runtime.projection}>
      <Workbench platform={platform} actions={runtime.actions} notices={runtime.notices} />
    </ProjectionProvider>;
  }
  createRoot(root).render(<StrictMode>{surface}</StrictMode>);
  await platform.setWindowTitle("Longo Code");
}

start().catch((failure: unknown) => void renderStartupFailure(failure));

async function renderStartupFailure(failure: unknown): Promise<void> {
  const root = document.querySelector("#root");
  if (root instanceof HTMLElement) {
    const requestedLocale = resolveProductLocale("", navigator.language);
    const i18n = await startupFailureI18n(loadProductI18n(requestedLocale));
    document.documentElement.lang = i18n.locale;
    const presentation = startupFailurePresentation(failure, i18n);
    const desktop = window.longoDesktop;
    renderStartupFailureSurface(
      root,
      presentation,
      i18n,
      {
        ...(desktop === undefined ? {} : {
          restart: async () => (await desktop.restartProduct()).supported,
        }),
        copyDiagnostic: async (evidence) => {
          try {
            await navigator.clipboard.writeText(evidence);
            return true;
          } catch {
            return false;
          }
        },
      },
    );
  }
}
