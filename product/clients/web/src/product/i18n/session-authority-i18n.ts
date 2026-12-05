import { useMemo } from "react";
import { formatProductMessage, useProductI18n, type ProductMessageKey } from "./product-i18n";
import { sessionAuthorityMessagesZh } from "./session-authority-messages-zh";
import { sessionAuthorityMessagesEn } from "./session-authority-messages-en";

type SessionMessageKey = keyof typeof sessionAuthorityMessagesZh;
/** Strings for the Session authority surface, loaded when that surface is selected. */
export function useSessionI18n() {
  const product = useProductI18n();
  return useMemo(() => {
  const catalog = product.locale === "zh-CN" ? sessionAuthorityMessagesZh : sessionAuthorityMessagesEn;
  return { locale: product.locale, t(key: ProductMessageKey | SessionMessageKey, variables?: Readonly<Record<string, string | number>>) {
    if (!Object.hasOwn(catalog, key)) return product.t(key as ProductMessageKey, variables);
    return formatProductMessage(catalog[key as SessionMessageKey], variables);
  } };
  }, [product]);
}
