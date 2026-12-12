import { supported, unsupported, type PlatformResult } from "@ohyusu/longo-app-client/platform";
import type { JavaHostStartupFrame } from "./startup-frame.js";

/**
 * Lifecycle-only control: Java decides idleness; Electron never counts Runs.
 * The instance header is a stable wire identity across Product renames.
 */
export async function requestIdleHostShutdown(
  host: Pick<JavaHostStartupFrame, "port" | "epoch" | "capability">,
  request: (url: string, options: RequestInit) => Promise<Response>,
  retireStoppedHost?: () => Promise<void>,
): Promise<PlatformResult<void>> {
  const origin = `http://127.0.0.1:${String(host.port)}`;
  // Ambiguous responses never authorize an install or a workspace switch.
  // Re-read only the original Host, allowing the lifecycle owner to restore
  // the same project after a proven clean stop.
  async function recoverStoppedHost(): Promise<void> {
    if (!retireStoppedHost) return;
    try {
      const signal = AbortSignal.timeout(15_000);
      for (let attempt = 0; attempt < 30; attempt++) {
        const response = await request(origin + "/_idle-shutdown-status", {
          method: "POST", headers: { Origin: origin }, credentials: "include", redirect: "error", signal,
        });
        if (response.headers.get("X-CompileFlow-Instance") !== host.epoch) return;
        if (response.status === 204) return await retireStoppedHost();
        if (response.status !== 202) return;
        await new Promise<void>((resolve) => setTimeout(resolve, 500));
      }
    } catch {
      // No proof of a clean stop. Leave process ownership intact.
    }
  }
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
    if (response.status === 503) await recoverStoppedHost();
    return unsupported(response.status === 409
      ? "desktop.productRestartBusy" : "desktop.productRestartUnavailable");
  } catch {
    await recoverStoppedHost();
    return unsupported("desktop.productRestartUnavailable");
  }
}
