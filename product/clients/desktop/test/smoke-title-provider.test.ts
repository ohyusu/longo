import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { isSessionTitleRequest, titleMetadataResponse } from "../scripts/smoke-title-provider.js";

const titleInstruction = "Name this coding task so the user can recognize it later.";

describe("Desktop smoke title Provider", () => {
  it("recognizes only the metadata system instruction, not user or tool text", () => {
    assert.equal(isSessionTitleRequest({ messages: [{ role: "system", content: titleInstruction }] }), true);
    for (const role of ["user", "assistant", "tool"]) {
      assert.equal(isSessionTitleRequest({ messages: [{ role, content: titleInstruction }] }), false);
    }
    for (const value of [null, undefined, [], titleInstruction, {}, { messages: [null] }]) {
      assert.equal(isSessionTitleRequest(value), false);
    }
  });

  it("settles a title stream with one answer, terminal frame, usage and DONE", async () => {
    const response = titleMetadataResponse("Verify project task resume", "title-1");
    assert.equal(response.headers.get("content-type"), "text/event-stream");
    const frames = (await response.text()).trim().split("\n\n");
    assert.equal(frames.length, 3);
    assert.equal(frames[2], "data: [DONE]");
    assert.ok(frames[0] !== undefined && frames[1] !== undefined);
    const answer = JSON.parse(frames[0].slice(6));
    const terminal = JSON.parse(frames[1].slice(6));
    assert.equal(answer.id, "title-1");
    assert.equal(answer.choices[0].delta.content, "<title>Verify project task resume</title>");
    assert.equal(terminal.choices[0].finish_reason, "stop");
    assert.equal(terminal.usage.total_tokens, 34);
  });
});
