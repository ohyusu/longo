export type DesktopWindowCloseAction = "hide" | "close";
export type DesktopWindowReadyAction = "show" | "keep-hidden";

/**
 * The daily workflow smoke is a visual product acceptance test: keeping its
 * window hidden lets Chromium throttle requestAnimationFrame and can prevent
 * worker-backed renderers such as the diff surface from ever settling. Other
 * lifecycle/crash smokes intentionally remain headless and must not steal
 * focus from the developer running them.
 */
export function desktopWindowReadyAction(
  smoke: boolean,
  smokeMode: string,
): DesktopWindowReadyAction {
  if (!smoke) return "show";
  return smokeMode === "daily-workflow" ? "show" : "keep-hidden";
}

/**
 * macOS applications remain active after their last window is dismissed. For
 * Longo the window is hidden instead of destroyed so the authenticated
 * Renderer connection, Java-owned run and native attention notifications stay
 * alive. Explicit application quit always wins.
 */
export function desktopWindowCloseAction(
  platform: NodeJS.Platform,
  applicationQuitting: boolean,
): DesktopWindowCloseAction {
  return platform === "darwin" && !applicationQuitting ? "hide" : "close";
}

export function shouldQuitAfterAllWindowsClosed(platform: NodeJS.Platform): boolean {
  return platform !== "darwin";
}
