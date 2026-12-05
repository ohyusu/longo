import {
  type ProductModel,
  type ProductProvider,
} from "@ohyusu/longo-app-client/platform";

export type ProviderStatus = "READY" | "UNAUTHENTICATED" | "PERMISSION_DENIED" | "MODEL_UNAVAILABLE"
  | "PROVIDER_UNAVAILABLE" | "UNREACHABLE" | "INVALID_RESPONSE";

export interface ProviderStatusResult {
  readonly provider: ProductProvider;
  readonly model: ProductModel;
  readonly status: ProviderStatus;
  readonly checkedAt: string;
}

export function decodeProviderStatusResult(text: string): ProviderStatusResult | undefined {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    return undefined;
  }
  if (!isRecord(value)
    || Object.keys(value).sort().join(",") !== "checkedAt,model,provider,status"
    || (value.provider !== "deepseek" && value.provider !== "openai"
      && value.provider !== "openai-compatible" && value.provider !== "zhipu")
    || typeof value.model !== "string"
    || value.model.length > 256
    || !/^[A-Za-z0-9][A-Za-z0-9._:/-]*$/u.test(value.model)
    || !isProviderStatus(value.status)
    || typeof value.checkedAt !== "string"
    || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/u.test(value.checkedAt)
    || Number.isNaN(Date.parse(value.checkedAt))) return undefined;
  return value as unknown as ProviderStatusResult;
}

export function providerStatusFailureReason(status: ProviderStatus): string | undefined {
  switch (status) {
    case "READY": return undefined;
    case "UNAUTHENTICATED": return "desktop.providerUnauthenticated";
    case "PERMISSION_DENIED": return "desktop.providerPermissionDenied";
    case "MODEL_UNAVAILABLE": return "desktop.providerModelUnavailable";
    case "PROVIDER_UNAVAILABLE": return "desktop.providerUnavailable";
    case "UNREACHABLE": return "desktop.providerUnreachable";
    case "INVALID_RESPONSE": return "desktop.providerCheckInvalid";
  }
}

function isProviderStatus(value: unknown): value is ProviderStatus {
  return value === "READY" || value === "UNAUTHENTICATED" || value === "PERMISSION_DENIED"
    || value === "MODEL_UNAVAILABLE"
    || value === "PROVIDER_UNAVAILABLE" || value === "UNREACHABLE" || value === "INVALID_RESPONSE";
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
