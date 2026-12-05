import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { isTrustedIpcSender, type IpcSenderFacts } from "../main/ipc-security.js";

const trusted: IpcSenderFacts = {
  senderId: 42,
  mainFrameId: 7,
  senderFrameId: 7,
  senderFrameUrl: "http://127.0.0.1:41329/index.html",
};

describe("Desktop IPC sender fencing", () => {
  test("accepts only the owned top-level product renderer", () => {
    assert.equal(isTrustedIpcSender(trusted, 42, "http://127.0.0.1:41329"), true);
  });

  test("rejects another webContents, child frames and hostile origins", () => {
    assert.equal(isTrustedIpcSender({ ...trusted, senderId: 41 }, 42, "http://127.0.0.1:41329"), false);
    assert.equal(isTrustedIpcSender({ ...trusted, senderFrameId: 8 }, 42, "http://127.0.0.1:41329"), false);
    assert.equal(isTrustedIpcSender({ ...trusted, senderFrameUrl: "https://attacker.example/" }, 42,
      "http://127.0.0.1:41329"), false);
    assert.equal(isTrustedIpcSender({ ...trusted, senderFrameUrl: "not a url" }, 42,
      "http://127.0.0.1:41329"), false);
  });
});
