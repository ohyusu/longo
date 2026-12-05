import { vi } from "vitest";
import { LongoSessionClient } from "@ohyusu/longo-app-client/client";
import { createAppRuntime as createSelectedRuntime, type LegacyAppRuntime } from "@/app/bootstrap/create-app-runtime";

/** Existing Run fixtures explicitly declare that no original Session authority is configured. */
export async function createAppRuntime(...args: Parameters<typeof createSelectedRuntime>): Promise<LegacyAppRuntime> {
  vi.spyOn(LongoSessionClient.prototype, "authority").mockResolvedValue({
    available: false, mode: "UNAVAILABLE", intentVersion: "", defaultCreateRequest: {},
  });
  const runtime = await createSelectedRuntime(...args);
  if ("sessions" in runtime) throw new Error("Legacy fixture unexpectedly selected original Session authority");
  return runtime;
}
