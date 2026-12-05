import type { ProductConfigurationView } from "@ohyusu/longo-app-client/platform";
import { supported, unsupported } from "@ohyusu/longo-app-client/platform";
import { describe, expect, it } from "vitest";
import { providerConfigurationRequired } from "@/product/settings/provider-submission-readiness";

const configured: ProductConfigurationView = {
  provider: "openai",
  model: "gpt-5.6-sol",
  reasoningEffort: "",
  credentialConfigured: true,
};

describe("Provider submission readiness", () => {
  it("routes only a confirmed missing configuration or credential to Settings", () => {
    expect(providerConfigurationRequired(supported(null))).toBe(true);
    expect(providerConfigurationRequired(supported({
      ...configured,
      credentialConfigured: false,
    }))).toBe(true);
    expect(providerConfigurationRequired(supported(configured))).toBe(false);
  });

  it("does not block a submission when the native capability is unavailable", () => {
    expect(providerConfigurationRequired(unsupported("desktop.productConfigReadFailed"))).toBe(false);
  });
});
