import { win32 } from "node:path";

export const PACKAGED_SMOKE_CREDENTIAL = "desktop-smoke-non-network-placeholder";
export const WINDOWS_REFUSAL_MODE = "windows-sandbox-refusal";

const modes = new Set([WINDOWS_REFUSAL_MODE, "active-run-crash", "active-host-crash", "project-task-switch"]);

/** Never apply the native Windows test selection to an ordinary task or real Provider. */
export function requireNativeWindowsSmokeFixture(
  platform: string,
  environment: NodeJS.ProcessEnv,
): void {
  const workspace = environment.LONGO_WORKSPACE ?? "";
  const endpoint = environment.LONGO_BASE_URL ?? "";
  const mode = environment.LONGO_DESKTOP_SMOKE ?? "";
  const root = win32.dirname(win32.normalize(workspace));
  const inside = (value: string | undefined): boolean => {
    if (value === undefined || !win32.isAbsolute(value)) return false;
    const relative = win32.relative(root, value);
    return relative.length > 0 && relative !== ".." && !relative.startsWith("..\\")
      && !win32.isAbsolute(relative);
  };
  const localEndpoint = /^http:\/\/127\.0\.0\.1:([0-9]{1,5})\/v1\/$/u.exec(endpoint);
  const port = Number(localEndpoint?.[1]);
  if (platform !== "win32" || !modes.has(mode)
      || environment.DEEPSEEK_API_KEY !== PACKAGED_SMOKE_CREDENTIAL
      || !Number.isInteger(port) || port < 1 || port > 65_535
      || !win32.isAbsolute(workspace) || win32.basename(workspace) !== "workspace"
      || !/^longo-desktop-smoke\.[a-zA-Z0-9]+$/u.test(win32.basename(root))
      || !inside(environment.LONGO_SESSION_DIRECTORY)
      || !inside(environment.LONGO_PRODUCT_STATE_FILE)) {
    throw new Error("Native Windows task smoke requires its disposable workspace and deterministic local Provider");
  }
}
