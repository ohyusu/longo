export interface DesktopWindowChrome {
  readonly backgroundColor: string;
  readonly titleBarStyle?: "hiddenInset";
  readonly trafficLightPosition?: {
    readonly x: number;
    readonly y: number;
  };
}

/** Native window chrome only; the shared Renderer remains browser-compatible. */
export function desktopWindowChrome(
  platform: NodeJS.Platform,
  shouldUseDarkColors = true,
): DesktopWindowChrome {
  const backgroundColor = shouldUseDarkColors ? "#111318" : "#f5f5f3";
  return platform === "darwin"
    ? Object.freeze({
      backgroundColor,
      titleBarStyle: "hiddenInset" as const,
      trafficLightPosition: Object.freeze({ x: 15, y: 18 }),
    })
    : Object.freeze({ backgroundColor });
}
