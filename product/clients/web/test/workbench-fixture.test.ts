import { DEEPSEEK_PRODUCT_MODELS } from "@ohyusu/longo-app-client/platform";
import { describe, expect, test } from "vitest";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";

describe("Workbench product-state catalog", () => {
  test("uses only models that a new Longo Code task can actually select", () => {
    const authorized = new Set<string>(DEEPSEEK_PRODUCT_MODELS);
    const fixture = createWorkbenchFixture();

    expect(authorized.has(fixture.productHost.model)).toBe(true);
    expect(fixture.sessions.every((session) => authorized.has(session.model))).toBe(true);
  });

  test("keeps implementation vocabulary out of the visible connection summary", () => {
    expect(createWorkbenchFixture().connection.detail).not.toMatch(/Runtime|Java|Session|Host/u);
  });

  test("publishes a selectable profile for every historical task model and effort", () => {
    const fixture = createWorkbenchFixture();
    const profiles = new Set(fixture.productHost.modelProfiles.map((profile) =>
      `${profile.provider}:${profile.model}:${profile.reasoningEffort}`));

    for (const session of fixture.sessions) {
      expect(profiles.has(`${session.provider}:${session.model}:${session.reasoningEffort}`)).toBe(true);
    }
  });
});
