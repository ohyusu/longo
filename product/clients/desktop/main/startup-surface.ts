import type { NativeLocale } from "./native-copy.js";

const MAX_PROJECT_LABEL_CHARACTERS = 80;

/**
 * A zero-script, short-lived Desktop surface used only while the Java Product
 * Host cold-starts. It deliberately carries no Agent, Session, credential, or
 * transport state; the authoritative shared Renderer replaces it as soon as
 * the one-shot startup frame arrives.
 */
export function desktopStartupSurfaceUrl(
  locale: NativeLocale,
  shouldUseDarkColors: boolean,
  projectLabel: string,
): string {
  const palette = shouldUseDarkColors
    ? {
        background: "#0c0f0d",
        surface: "#121613",
        border: "#292f2a",
        foreground: "#edf1ee",
        muted: "#969e98",
        track: "#313833",
      }
    : {
        background: "#f3f4f1",
        surface: "#fbfcfa",
        border: "#daddd8",
        foreground: "#1d211e",
        muted: "#68706a",
        track: "#daddd8",
      };
  // A split UTF-16 pair would make the startup data URL itself unencodable.
  const boundedProject = projectLabel.trim().slice(0, MAX_PROJECT_LABEL_CHARACTERS)
    .replace(/[\uD800-\uDBFF]$/u, "");
  const safeProject = escapeHtml(boundedProject);
  const title = locale === "zh-CN"
    ? `正在打开${safeProject.length === 0 ? "项目" : ` ${safeProject}`}`
    : `Opening${safeProject.length === 0 ? " project" : ` ${safeProject}`}`;
  const detail = locale === "zh-CN"
    ? "正在恢复本机任务记录…"
    : "Restoring local task history…";
  const html = `<!doctype html>
<html lang="${locale}">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
  <title>Longo Code</title>
  <style>
    :root{color-scheme:${shouldUseDarkColors ? "dark" : "light"}}
    *{box-sizing:border-box}
    html,body{width:100%;height:100%;margin:0}
    body{display:grid;place-items:center;background:${palette.background};color:${palette.foreground};font-family:Inter,-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;-webkit-font-smoothing:antialiased;-webkit-user-select:none;user-select:none;-webkit-app-region:drag}
    main{display:flex;width:min(420px,calc(100vw - 48px));align-items:center;gap:16px;padding:18px 20px;border:1px solid ${palette.border};border-radius:14px;background:${palette.surface};box-shadow:0 18px 54px rgba(0,0,0,${shouldUseDarkColors ? ".18" : ".08"})}
    .mark{position:relative;display:grid;width:42px;height:42px;flex:0 0 42px;place-items:center;border:1px solid ${palette.border};border-radius:11px;font-size:17px;font-weight:650;letter-spacing:-.03em}
    .mark::after{position:absolute;right:5px;bottom:5px;width:6px;height:6px;border-radius:999px;background:#4f8f67;content:""}
    .copy{min-width:0;flex:1}
    .title{overflow:hidden;margin:0;text-overflow:ellipsis;white-space:nowrap;font-size:14px;font-weight:620;letter-spacing:-.01em}
    .detail{margin:5px 0 0;color:${palette.muted};font-size:12px;line-height:1.4}
    .spinner{width:17px;height:17px;flex:0 0 17px;border:2px solid ${palette.track};border-top-color:#4f8f67;border-radius:50%;animation:spin .8s linear infinite}
    @media (prefers-reduced-motion:reduce){.spinner{animation:none;border-top-color:${palette.track};background:#4f8f67;box-shadow:inset 0 0 0 5px ${palette.surface}}}
    @keyframes spin{to{transform:rotate(360deg)}}
  </style>
</head>
<body>
  <main role="status" aria-live="polite">
    <div class="mark" aria-hidden="true">L</div>
    <div class="copy"><p class="title">${title}</p><p class="detail">${detail}</p></div>
    <div class="spinner" aria-hidden="true"></div>
  </main>
</body>
</html>`;
  return `data:text/html;charset=utf-8,${encodeURIComponent(html)}`;
}

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/gu, (character) => ({
    "&": "&amp;",
    "<": "&lt;",
    ">": "&gt;",
    "\"": "&quot;",
    "'": "&#39;",
  })[character]!);
}
