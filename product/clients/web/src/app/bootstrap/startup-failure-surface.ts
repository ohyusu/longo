import {
  createProductI18n,
  type ProductI18n,
} from "@/product/i18n/product-i18n";
import type { StartupFailurePresentation } from "./startup-failure";

export interface StartupFailureSurfaceOptions {
  readonly restart?: () => Promise<boolean>;
  readonly copyDiagnostic?: (evidence: string) => Promise<boolean>;
}

/** Keeps an early failure in the requested language even when bootstrap wins the locale-loading race. */
export async function startupFailureI18n(
  loading: Promise<ProductI18n>,
): Promise<ProductI18n> {
  try {
    return await loading;
  } catch {
    return createProductI18n("zh-CN");
  }
}

/** Renders without React so failures before the Product tree mounts stay recoverable. */
export function renderStartupFailureSurface(
  root: HTMLElement,
  presentation: StartupFailurePresentation,
  i18n: ProductI18n,
  options: StartupFailureSurfaceOptions = {},
): void {
  const main = document.createElement("main");
  main.className = "fatal";

  const mark = document.createElement("div");
  mark.className = "fatal-mark";
  mark.setAttribute("aria-hidden", "true");
  mark.textContent = "L";

  const title = document.createElement("h1");
  title.textContent = i18n.t("startup.title");
  const message = document.createElement("p");
  message.className = "fatal-message";
  message.textContent = presentation.message;
  main.append(mark, title, message);

  const status = document.createElement("p");
  status.className = "fatal-status";
  status.setAttribute("role", "status");
  status.setAttribute("aria-live", "polite");
  const actions = document.createElement("div");
  actions.className = "fatal-actions";
  if (options.restart !== undefined) {
    const assurance = document.createElement("p");
    assurance.className = "fatal-assurance";
    assurance.textContent = i18n.t("startup.stateSafe");
    const button = document.createElement("button");
    button.className = "fatal-restart";
    button.type = "button";
    button.textContent = i18n.t("startup.retry");
    button.addEventListener("click", () => {
      button.disabled = true;
      button.textContent = i18n.t("startup.retrying");
      status.textContent = "";
      void options.restart!().then((accepted) => {
        if (accepted) return;
        button.disabled = false;
        button.textContent = i18n.t("startup.retry");
        status.textContent = i18n.t("startup.retryFailed");
      }).catch(() => {
        button.disabled = false;
        button.textContent = i18n.t("startup.retry");
        status.textContent = i18n.t("startup.retryFailed");
      });
    });
    main.append(assurance);
    actions.append(button);
  }

  if (presentation.technicalEvidence.length > 0 && options.copyDiagnostic !== undefined) {
    const button = document.createElement("button");
    button.className = "fatal-diagnostic-copy";
    button.type = "button";
    button.textContent = i18n.t("startup.copyDiagnostic");
    button.addEventListener("click", () => {
      button.disabled = true;
      status.textContent = "";
      void options.copyDiagnostic!(presentation.technicalEvidence).then((copied) => {
        button.disabled = false;
        status.textContent = i18n.t(copied
          ? "startup.diagnosticCopied"
          : "startup.diagnosticCopyFailed");
      }).catch(() => {
        button.disabled = false;
        status.textContent = i18n.t("startup.diagnosticCopyFailed");
      });
    });
    actions.append(button);
  }
  if (actions.childElementCount > 0) main.append(actions, status);
  root.replaceChildren(main);
}
