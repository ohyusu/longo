import type { ProductModelProfileOption } from "@ohyusu/longo-app-client/client";
import type { Meta, StoryObj } from "@storybook/react-vite";
import { useState } from "react";
import { ModelProfileMenu } from "@/product/composer/model-profile-menu";

const capabilities = {
  contextWindowTokens: 0,
  contextWindowMode: "UNKNOWN",
  promptCacheMode: "UNKNOWN",
  inputModalities: ["TEXT"],
} as const;

const unknownPricing = {
  available: false,
  currency: "",
  inputPerMillion: "",
  cacheReadPerMillion: "",
  cacheWritePerMillion: "",
  outputPerMillion: "",
  catalogRevision: "",
  source: "",
  rateMode: "UNKNOWN",
} as const;

function deepSeekPricing(input: string, cacheRead: string, output: string) {
  return {
    available: true,
    currency: "USD",
    inputPerMillion: input,
    cacheReadPerMillion: cacheRead,
    cacheWritePerMillion: input,
    outputPerMillion: output,
    catalogRevision: "deepseek-official-usd-2026-09-10-v4.1-peak-offpeak",
    source: "https://api-docs.deepseek.com/quick_start/pricing/",
    rateMode: "SCHEDULED_MAXIMUM" as const,
  };
}

const profiles: readonly ProductModelProfileOption[] = [
  ...["none", "low", "medium", "high", "xhigh", "max"].map((reasoningEffort) => ({
    profileId: `openai-compatible:gpt-5.6-sol:${reasoningEffort}`,
    provider: "openai-compatible",
    model: "gpt-5.6-sol",
    reasoningEffort,
    maxOutputTokens: 0,
    capabilities,
    pricing: unknownPricing,
  })),
  ...["low", "medium", "high"].map((reasoningEffort) => ({
    profileId: `openai-compatible:gpt-5.6-terra:${reasoningEffort}`,
    provider: "openai-compatible",
    model: "gpt-5.6-terra",
    reasoningEffort,
    maxOutputTokens: 0,
    capabilities,
    pricing: unknownPricing,
  })),
  ...["none", "low", "medium", "high", "xhigh", "max"].map((reasoningEffort) => ({
    profileId: `openai-compatible:gpt-5.6-luna:${reasoningEffort}`,
    provider: "openai-compatible",
    model: "gpt-5.6-luna",
    reasoningEffort,
    maxOutputTokens: 0,
    capabilities,
    pricing: unknownPricing,
  })),
  ...["none", "low", "medium", "high", "xhigh"].map((reasoningEffort) => ({
    profileId: `openai-compatible:gpt-5.5:${reasoningEffort}`,
    provider: "openai-compatible",
    model: "gpt-5.5",
    reasoningEffort,
    maxOutputTokens: 0,
    capabilities,
    pricing: unknownPricing,
  })),
  ...["auto", "off", "low", "high", "max"].flatMap((reasoningEffort) => [
    {
      profileId: `deepseek:deepseek-v4-pro:${reasoningEffort}`,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort,
      maxOutputTokens: 0,
      capabilities,
      pricing: deepSeekPricing("1.32", "0.044", "3.96"),
    },
    {
      profileId: `deepseek:deepseek-flash:${reasoningEffort}`,
      provider: "deepseek",
      model: "deepseek-flash",
      reasoningEffort,
      maxOutputTokens: 0,
      capabilities,
      pricing: deepSeekPricing("0.30", "0.006", "1.20"),
    },
  ]),
];

function ModelProfileMenuCatalog() {
  const [selectedId, setSelectedId] = useState("openai-compatible:gpt-5.6-sol:medium");
  const selectedProfile = profiles.find((profile) => profile.profileId === selectedId) ?? profiles[0]!;
  return (
    <div className="flex min-h-72 items-end justify-center rounded-[var(--radius-xl)] border border-[var(--border)]/70 bg-[var(--surface)] p-8">
      <div className="flex w-full max-w-2xl items-center justify-end rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--background)] p-3 shadow-[var(--shadow-2)]">
        <ModelProfileMenu
          profiles={profiles}
          selectedProfile={selectedProfile}
          existingSession
          onProfileChange={setSelectedId}
        />
      </div>
    </div>
  );
}

const meta = {
  title: "Product/Composer/Model Profile Menu",
  component: ModelProfileMenuCatalog,
  parameters: { layout: "centered" },
} satisfies Meta<typeof ModelProfileMenuCatalog>;

export default meta;
type Story = StoryObj<typeof meta>;

export const MultiProvider: Story = {};
