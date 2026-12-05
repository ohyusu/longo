import type { Session, WebContents } from "electron";

const ALLOWED_RENDERER_PERMISSIONS = new Set(["clipboard-sanitized-write"]);

export interface RendererPermissionFacts {
  readonly permission: string;
  readonly requestingUrl: string | undefined;
  readonly senderId: number | undefined;
  readonly expectedSenderId: number;
  readonly expectedOrigin: string | undefined;
}

/**
 * The product Renderer receives only the one Chromium permission needed by a
 * user-initiated copy action. Every decision is fenced to the current Java
 * Host origin and the exact top-level WebContents; Provider content and stale
 * Renderers never inherit browser authority.
 */
export function isRendererPermissionAllowed(facts: RendererPermissionFacts): boolean {
  if (!ALLOWED_RENDERER_PERMISSIONS.has(facts.permission)
      || facts.requestingUrl === undefined
      || facts.senderId !== facts.expectedSenderId
      || facts.expectedOrigin === undefined) {
    return false;
  }
  try {
    const requesting = new URL(facts.requestingUrl);
    const expected = new URL(facts.expectedOrigin);
    return requesting.origin === expected.origin
      && requesting.username === ""
      && requesting.password === "";
  } catch {
    return false;
  }
}

/** Installs a default-deny permission policy on the non-persistent Renderer session. */
export function configureRendererSessionSecurity(
  rendererSession: Session,
  renderer: WebContents,
  expectedOrigin: () => string | undefined,
): void {
  const expectedSenderId = renderer.id;
  rendererSession.setPermissionRequestHandler((webContents, permission, callback, details) => {
    callback(isRendererPermissionAllowed({
      permission,
      requestingUrl: details.requestingUrl,
      senderId: webContents.id,
      expectedSenderId,
      expectedOrigin: expectedOrigin(),
    }));
  });
  rendererSession.setPermissionCheckHandler((webContents, permission, requestingOrigin, details) =>
    isRendererPermissionAllowed({
      permission,
      requestingUrl: details.requestingUrl || requestingOrigin,
      senderId: webContents?.id,
      expectedSenderId,
      expectedOrigin: expectedOrigin(),
    }));
}
