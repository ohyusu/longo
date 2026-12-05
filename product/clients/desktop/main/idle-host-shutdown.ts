import { supported, unsupported, type PlatformResult } from "@ohyusu/longo-app-client/platform";
import type { JavaHostStartupFrame } from "./startup-frame.js";

/**
 * Lifecycle-only control: Java decides idleness; Electron never counts Runs.
 * The instance header is a stable wire identity across Product renames.
 */
export async function requestIdleHostShutdown(
  host: Pick<JavaHostStartupFrame, "port" | "epoch" | "capability">,
  request: (url: string, options: RequestInit) => Promise<Response>,
): Promise<PlatformResult<void>> {
  const origin = `http://127.0.0.1:${String(host.port)}`;
  try {
    const options: RequestInit = {
      method: "POST",
      headers: { Origin: origin },
      credentials: "include",
      redirect: "error",
      signal: AbortSignal.timeout(10_000),
    };
    let response = await request(`${origin}/_shutdown-if-idle`, options);
    if (response.status === 401 && response.headers.get("X-CompileFlow-Instance") === host.epoch) {
      // The Renderer may have failed before redeeming its one-time startup
      // capability. Authenticate this same ephemeral Chromium session once.
      const bootstrap = await request(`${origin}/_bootstrap`, {
        ...options, headers: { Origin: origin, "Content-Type": "text/plain" }, body: host.capability,
      });
      if (bootstrap.status !== 204 || bootstrap.headers.get("X-CompileFlow-Instance") !== host.epoch) {
        return unsupported("desktop.productRestartUnavailable");
      }
      response = await request(`${origin}/_shutdown-if-idle`, options);
    }
    if (response.headers.get("X-CompileFlow-Instance") !== host.epoch) {
      return unsupported("desktop.productRestartUnavailable");
    }
    if (response.status === 204) return supported(undefined);
    return unsupported(response.status === 409
      ? "desktop.productRestartBusy" : "desktop.productRestartUnavailable");
  } catch {
    return unsupported("desktop.productRestartUnavailable");
  }
}
