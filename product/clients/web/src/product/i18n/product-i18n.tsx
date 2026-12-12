import type { ProjectionCopyRef } from "@ohyusu/longo-app-client/projection";
import { createContext, useContext, useEffect, useState, type ReactNode } from "react";
import {
  productMessagesZh,
  singularMessageKeys,
  type ProductMessageKey,
  type ProductSingularMessageKey,
} from "./product-messages-zh";

export type { ProductMessageKey } from "./product-messages-zh";

export type ProductLocale = "zh-CN" | "en-US";
export interface ProductI18n {
  readonly locale: ProductLocale;
  readonly t: (key: ProductMessageKey, variables?: Readonly<Record<string, string | number>>) => string;
}

export interface LoadedProductI18nState {
  readonly i18n: ProductI18n;
  readonly requestedLocale: ProductLocale;
  readonly loadFailed: boolean;
}

interface ProductMessageCatalog {
  readonly messages: Readonly<Record<ProductMessageKey, string>>;
  readonly singular: Readonly<Record<ProductSingularMessageKey, string>>;
}

const catalogs = new Map<ProductLocale, ProductMessageCatalog>([["zh-CN", {
  messages: productMessagesZh,
  singular: productMessagesZh, // Chinese uses the same form for every count.
}]]);
const i18nInstances = new Map<ProductLocale, ProductI18n>();
let englishCatalog: Promise<ProductMessageCatalog> | undefined;

function loadProductMessageCatalog(locale: ProductLocale): Promise<ProductMessageCatalog> {
  const loaded = catalogs.get(locale);
  if (loaded !== undefined) return Promise.resolve(loaded);
  englishCatalog ??= import("./product-messages-en").then((module) => {
    const catalog: ProductMessageCatalog = {
      messages: module.productMessagesEn,
      singular: module.productSingularMessagesEn,
    };
    catalogs.set("en-US", catalog);
    return catalog;
  }).catch((failure: unknown) => {
    englishCatalog = undefined;
    throw failure;
  });
  return englishCatalog;
}

function requireProductMessageCatalog(locale: ProductLocale): ProductMessageCatalog {
  const catalog = catalogs.get(locale);
  if (catalog === undefined) {
    throw new Error(`Product locale ${locale} has not been loaded`);
  }
  return catalog;
};

export function resolveProductLocale(preference: string, systemLocale: string): ProductLocale {
  const requested = preference.trim().length > 0 ? preference : systemLocale;
  return requested.toLowerCase().startsWith("zh") ? "zh-CN" : "en-US";
}

export function createProductI18n(locale: ProductLocale): ProductI18n {
  const existing = i18nInstances.get(locale);
  if (existing !== undefined) return existing;
  const catalog = requireProductMessageCatalog(locale);
  const value: ProductI18n = {
    locale,
    t: (key, variables) => {
      const singular = variables?.count === 1
        ? catalog.singular[key as ProductSingularMessageKey]
        : undefined;
      return formatProductMessage(singular ?? catalog.messages[key], variables);
    },
  };
  i18nInstances.set(locale, value);
  return value;
}

/** Interpolate the original catalog template once; factual values stay literal. */
export function formatProductMessage(
  template: string,
  variables: Readonly<Record<string, string | number>> = {},
): string {
  return template.replace(/\{([a-zA-Z][a-zA-Z0-9]*)\}/gu, (placeholder: string, name: string) =>
    Object.hasOwn(variables, name) ? String(variables[name]) : placeholder);
}

export async function loadProductI18n(locale: ProductLocale): Promise<ProductI18n> {
  await loadProductMessageCatalog(locale);
  return createProductI18n(locale);
}

export function loadedProductI18n(locale: ProductLocale): ProductI18n | undefined {
  return catalogs.has(locale) ? createProductI18n(locale) : undefined;
}

/**
 * Keeps the currently rendered language intact until the requested local
 * catalog has loaded. This prevents a language switch from producing a mixed
 * frame while the second product-owned chunk is in flight.
 */
export function useProductI18nState(locale: ProductLocale): LoadedProductI18nState {
  const [state, setState] = useState<LoadedProductI18nState>(() => {
    const loaded = catalogs.get(locale);
    return {
      i18n: createProductI18n(loaded === undefined ? "zh-CN" : locale),
      requestedLocale: locale,
      loadFailed: false,
    };
  });
  const loaded = loadedProductI18n(locale);
  const visible = loaded === undefined
    ? state
    : { i18n: loaded, requestedLocale: locale, loadFailed: false };
  useEffect(() => {
    if (loaded !== undefined) {
      if (state.i18n !== loaded || state.requestedLocale !== locale || state.loadFailed) {
        setState({ i18n: loaded, requestedLocale: locale, loadFailed: false });
      }
      return;
    }
    if (state.requestedLocale === locale && state.loadFailed) return;
    let current = true;
    void loadProductI18n(locale).then((loaded) => {
      if (current) setState({ i18n: loaded, requestedLocale: locale, loadFailed: false });
    }, () => {
      if (current) setState({ i18n: state.i18n, requestedLocale: locale, loadFailed: true });
    });
    return () => {
      current = false;
    };
  }, [loaded, locale, state.i18n, state.loadFailed, state.requestedLocale]);
  return visible;
}

export function useLoadedProductI18n(locale: ProductLocale): ProductI18n {
  return useProductI18nState(locale).i18n;
}

export function projectionCopy(
  i18n: ProductI18n,
  copy: ProjectionCopyRef | undefined,
  fallback: string,
): string {
  if (copy === undefined) return fallback;
  return productCopyByKey(i18n, copy.key, fallback, copy.variables);
}

export function productCopyByKey(
  i18n: ProductI18n,
  key: string,
  fallback: string,
  variables?: Readonly<Record<string, string | number>>,
): string {
  return Object.hasOwn(productMessagesZh, key)
    ? i18n.t(key as ProductMessageKey, variables)
    : fallback;
}

export function platformReason(i18n: ProductI18n, reason: string): string {
  const key = `platform.${reason}`;
  return productCopyByKey(i18n, key, i18n.t("platform.unknown"));
}

/** Build-time product-copy audit surface; domain facts and user content are intentionally excluded. */
export function productCopyCatalog(locale: ProductLocale): readonly string[] {
  const catalog = requireProductMessageCatalog(locale);
  return Object.freeze([
    ...Object.values(catalog.messages),
    ...singularMessageKeys.map(key => catalog.singular[key]),
  ]);
}

const ProductI18nContext = createContext<ProductI18n>(createProductI18n("zh-CN"));

export function ProductI18nProvider({
  locale,
  children,
}: {
  readonly locale: ProductLocale;
  readonly children: ReactNode;
}) {
  const value = useLoadedProductI18n(locale);
  return <ProductI18nContext.Provider value={value}>{children}</ProductI18nContext.Provider>;
}

export function useProductI18n(): ProductI18n {
  return useContext(ProductI18nContext);
}

export function reasoningEffortLabel(i18n: ProductI18n, effort: string): string {
  if (effort.toLowerCase() === "auto") return i18n.t("reasoning.auto");
  if (effort.toLowerCase() === "off" || effort.toLowerCase() === "disabled") return i18n.t("reasoning.off");
  if (effort.toLowerCase() === "none") return i18n.t("reasoning.none");
  if (effort.toLowerCase() === "minimal") return i18n.t("reasoning.minimal");
  if (effort.toLowerCase() === "low") return i18n.t("reasoning.low");
  if (effort.toLowerCase() === "medium") return i18n.t("reasoning.medium");
  if (effort.toLowerCase() === "high") return i18n.t("reasoning.high");
  if (effort.toLowerCase() === "xhigh") return i18n.t("reasoning.xhigh");
  if (effort.toLowerCase() === "max") return i18n.t("reasoning.max");
  return effort;
}

export function reasoningEffortDescription(i18n: ProductI18n, effort: string): string {
  const normalized = effort.toLowerCase();
  if (normalized === "auto") return i18n.t("composer.profile.reasoningHelp.auto");
  if (normalized === "off" || normalized === "disabled") return i18n.t("composer.profile.reasoningHelp.off");
  if (normalized === "none") return i18n.t("composer.profile.reasoningHelp.none");
  if (normalized === "minimal") return i18n.t("composer.profile.reasoningHelp.minimal");
  if (normalized === "low") return i18n.t("composer.profile.reasoningHelp.low");
  if (normalized === "medium") return i18n.t("composer.profile.reasoningHelp.medium");
  if (normalized === "high") return i18n.t("composer.profile.reasoningHelp.high");
  if (normalized === "xhigh") return i18n.t("composer.profile.reasoningHelp.xhigh");
  if (normalized === "max") return i18n.t("composer.profile.reasoningHelp.max");
  return "";
}

export function governedEffectLabel(i18n: ProductI18n, effect: string): string {
  return effect.split("·").map((part) => {
    switch (part.trim().toLowerCase()) {
      case "workspace write":
      case "workspace_write": return i18n.t("effect.workspaceWrite");
      case "local command":
      case "local_command": return i18n.t("effect.localCommand");
      case "read only":
      case "read_only": return i18n.t("effect.readOnly");
      case "external side effect":
      case "external_side_effect": return i18n.t("effect.external");
      case "governed operation":
      case "governed_operation": return i18n.t("effect.governed");
      default: return part.trim();
    }
  }).join(" · ");
}
