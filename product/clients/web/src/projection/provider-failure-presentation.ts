import type { NoticeRow } from "@ohyusu/longo-app-client/projection";
import { PRODUCT_PROVIDERS, type ProductProvider } from "@ohyusu/longo-app-client/platform";

/** Presentation of explicit adapter facts; never infer authentication from free text. */
export function providerFailureKind(reasonCode: string): "credentials" | "permission" | "rateLimited" | undefined {
  const status = /^(?:DEEPSEEK|OPENAI)_HTTP_(401|403|429)$/u.exec(reasonCode)?.[1];
  if (status === "401") return "credentials";
  if (status === "403") return "permission";
  if (status === "429") return "rateLimited";
  return undefined;
}

export function providerFailureNoticeAction(
  reasonCode: string,
  admittedProvider = "",
): Pick<NoticeRow, "action" | "actionProvider"> {
  const kind = providerFailureKind(reasonCode);
  if (kind !== "credentials" && kind !== "permission") return {};
  const exactProvider = productProvider(admittedProvider)
    ?? (reasonCode.startsWith("DEEPSEEK_") ? "deepseek" : undefined);
  return {
    action: "configure-provider",
    ...(exactProvider === undefined ? {} : { actionProvider: exactProvider }),
  };
}

function productProvider(value: string): ProductProvider | undefined {
  const normalized = value.toLowerCase();
  return PRODUCT_PROVIDERS.find((provider) => provider === normalized);
}
