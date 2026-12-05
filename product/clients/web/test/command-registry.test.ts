import { describe, expect, test, vi } from "vitest";
import { CommandRegistry } from "@/foundation/commands/command-registry";

describe("CommandRegistry", () => {
  test("keeps typed commands explicit, gated, and uniquely owned", async () => {
    const registry = new CommandRegistry();
    const execute = vi.fn();
    const dispose = registry.register({
      id: "composer.send",
      label: "发送",
      enabled: () => true,
      execute,
    });

    expect(await registry.execute("composer.send")).toBe(true);
    expect(execute).toHaveBeenCalledOnce();
    expect(() => registry.register({
      id: "composer.send",
      label: "重复",
      enabled: () => true,
      execute: vi.fn(),
    })).toThrow("already registered");

    dispose();
    expect(await registry.execute("composer.send")).toBe(false);
  });
});
