import { DESKTOP_CHANNELS } from "../bridge/channels.js";

export interface NotificationActivationWindow {
  isDestroyed(): boolean;
  isMinimized(): boolean;
  restore(): void;
  show(): void;
  focus(): void;
  readonly webContents: {
    send(channel: string, sessionId: string): void;
  };
}

/**
 * Restores the existing thin shell and forwards only one opaque task hint.
 * The Renderer must re-resolve that hint against its current Java projection.
 */
export function activateNotification(
  window: NotificationActivationWindow | undefined,
  sessionId: string | undefined,
): boolean {
  if (window === undefined || window.isDestroyed()) return false;
  if (window.isMinimized()) window.restore();
  window.show();
  window.focus();
  if (sessionId !== undefined) {
    window.webContents.send(DESKTOP_CHANNELS.notificationActivated, sessionId);
  }
  return true;
}
