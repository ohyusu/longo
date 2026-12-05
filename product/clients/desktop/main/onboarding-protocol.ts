import { readFile } from "node:fs/promises";
import { join } from "node:path";

export const ONBOARDING_SCHEME = "longo-onboarding";
export const ONBOARDING_URL = `${ONBOARDING_SCHEME}://app/index.html`;

const ASSETS = new Map<string, { readonly file: string; readonly contentType: string }>([
  ["/index.html", { file: "index.html", contentType: "text/html; charset=utf-8" }],
  ["/index.css", { file: "index.css", contentType: "text/css; charset=utf-8" }],
  ["/index.js", { file: "index.js", contentType: "text/javascript; charset=utf-8" }],
  ["/i18n.js", { file: "i18n.js", contentType: "text/javascript; charset=utf-8" }],
]);

/**
 * Serves the fixed first-run surface without granting the Renderer arbitrary
 * file:// access. Electron's Node filesystem layer reads packaged ASAR entries
 * as regular files, while this allow-list remains identical in source builds.
 */
export async function onboardingProtocolResponse(
  request: Request,
  assetRoot: string,
): Promise<Response> {
  if (request.method !== "GET") return response(405, "Method not allowed\n", "text/plain; charset=utf-8");
  const asset = onboardingAsset(request.url);
  if (asset === undefined) return response(404, "Not found\n", "text/plain; charset=utf-8");
  try {
    return response(200, await readFile(join(assetRoot, asset.file)), asset.contentType);
  } catch {
    return response(404, "Not found\n", "text/plain; charset=utf-8");
  }
}

export function onboardingAsset(
  value: string,
): { readonly file: string; readonly contentType: string } | undefined {
  try {
    const url = new URL(value);
    if (url.protocol !== `${ONBOARDING_SCHEME}:`
      || url.hostname !== "app"
      || url.port.length > 0
      || url.username.length > 0
      || url.password.length > 0
      || url.search.length > 0
      || url.hash.length > 0) return undefined;
    return ASSETS.get(url.pathname);
  } catch {
    return undefined;
  }
}

function response(status: number, body: BodyInit, contentType: string): Response {
  return new Response(body, {
    status,
    headers: {
      "Cache-Control": "no-store",
      "Content-Type": contentType,
      "X-Content-Type-Options": "nosniff",
    },
  });
}
