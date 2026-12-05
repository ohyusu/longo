import { useMemo } from "react";
import { formatProductMessage, useProductI18n, type ProductMessageKey } from "./product-i18n";
import { settingsSurfaceMessagesZh } from "./settings-surface-messages-zh";
import { settingsSurfaceMessagesEn } from "./settings-surface-messages-en";

type SettingsMessageKey = keyof typeof settingsSurfaceMessagesZh;
/** This catalog belongs to the deferred Settings surface, so the workbench does not load these descriptions until Settings is opened. */
export function useSettingsI18n() {
  const product = useProductI18n();
  return useMemo(() => {
  const catalog = product.locale === "zh-CN" ? settingsSurfaceMessagesZh : settingsSurfaceMessagesEn;
  return { locale: product.locale, t(key: ProductMessageKey | SettingsMessageKey, variables?: Readonly<Record<string, string | number>>) {
    if (!Object.hasOwn(catalog, key)) return product.t(key as ProductMessageKey, variables);
    return formatProductMessage(catalog[key as SettingsMessageKey], variables);
  } };
  }, [product]);
}
