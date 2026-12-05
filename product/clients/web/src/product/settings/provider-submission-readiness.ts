import type {
  PlatformResult,
  ProductConfigurationView,
} from "@ohyusu/longo-app-client/platform";

export function providerConfigurationRequired(
  result: PlatformResult<ProductConfigurationView | null>,
): boolean {
  return result.supported
    && (result.value === null || !result.value.credentialConfigured);
}
