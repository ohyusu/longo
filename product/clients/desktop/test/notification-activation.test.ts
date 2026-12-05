import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { DESKTOP_CHANNELS } from "../bridge/channels.js";
import {
  activateNotification,
  type NotificationActivationWindow,
} from "../main/notification-activation.js";

describe("Desktop notification activation", () => {
  test("restores the existing shell and forwards only one opaque task hint", () => {
    const calls: string[] = [];
    const window = fixtureWindow(calls, true);

    assert.equal(activateNotification(window, "session:review-12"), true);
    assert.deepEqual(calls, [
      "restore",
      "show",
      "focus",
      `${DESKTOP_CHANNELS.notificationActivated}:session:review-12`,
    ]);
  });

  test("keeps aggregate notifications navigation-neutral and ignores dead windows", () => {
    const aggregateCalls: string[] = [];
    assert.equal(activateNotification(fixtureWindow(aggregateCalls, false), undefined), true);
    assert.deepEqual(aggregateCalls, ["show", "focus"]);

    const destroyedCalls: string[] = [];
    assert.equal(activateNotification(fixtureWindow(destroyedCalls, true, true), "session-1"), false);
    assert.deepEqual(destroyedCalls, []);
  });
});

function fixtureWindow(
  calls: string[],
  minimized: boolean,
  destroyed = false,
): NotificationActivationWindow {
  return {
    isDestroyed: () => destroyed,
    isMinimized: () => minimized,
    restore: () => calls.push("restore"),
    show: () => calls.push("show"),
    focus: () => calls.push("focus"),
    webContents: {
      send: (channel, sessionId) => calls.push(`${channel}:${sessionId}`),
    },
  };
}
