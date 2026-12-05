import { describe, expect, test } from "bun:test";
import {
  interruptedRecoveryPrompt,
  normalizePromptDraft,
  promptDraftFromProductState,
  recoveryPromptDraft,
  promptDraftToPlainText,
  promptDraftToProductState,
  promptDraftToSubmission,
  type PromptDraft,
} from "../src/prompt.js";

describe("PromptDraft", () => {
  test("keeps synthetic recovery in the retained task language", () => {
    expect(interruptedRecoveryPrompt("帮我修复这个游戏"))
      .toContain("最终回复必须使用简体中文");
    expect(interruptedRecoveryPrompt("Fix the game"))
      .toContain("final response in English");
    expect(interruptedRecoveryPrompt("帮我修复这个游戏"))
      .toContain("不要重复执行或增加替代检查");
  });

  test("keeps exact recovery guidance and structured context", () => {
    const draft: PromptDraft = {
      version: 1,
      parts: [
        { type: "text", text: "只运行一次 node test-ludo.js" },
        {
          type: "reference",
          reference: {
            id: "file-ludo",
            type: "file",
            path: "ludo.js",
            label: "ludo.js",
          },
        },
      ],
      attachments: [{
        id: `product-artifact:${"a".repeat(32)}`,
        kind: "report",
        label: "browser evidence",
        mediaType: "text/plain",
        bytes: 12,
        artifactUri: `product-artifact://${"b".repeat(32)}`,
        preview: "14 pieces",
      }],
      metadata: { "compileflow.product.submissionId": "input_exact" },
    };

    const recovered = recoveryPromptDraft("飞行棋", draft);
    expect(promptDraftToPlainText(recovered)).toContain(
      "只运行一次 node test-ludo.js@file:ludo.js",
    );
    expect(recovered.parts).toHaveLength(draft.parts.length);
    expect(recovered.attachments).toEqual(draft.attachments);
    expect(recovered.metadata).toEqual(draft.metadata);
  });

  test("keeps structured references outside editor implementation state", () => {
    const draft: PromptDraft = {
      version: 1,
      parts: [
        { type: "text", text: "修复 " },
        {
          type: "reference",
          reference: {
            id: "file-1",
            type: "file",
            path: "src/OrderService.java",
            label: "OrderService.java",
          },
        },
        { type: "text", text: " 并使用 " },
        {
          type: "reference",
          reference: {
            id: "skill-1",
            type: "skill",
            skillId: "java-review",
            label: "java-review",
          },
        },
      ],
      attachments: [],
      metadata: {},
    };

    expect(normalizePromptDraft(draft).parts.map((part) => part.type)).toEqual([
      "text",
      "reference",
      "text",
      "reference",
    ]);
    expect(promptDraftToPlainText(draft)).toBe(
      "修复 @file:src/OrderService.java 并使用 @skill:java-review",
    );
  });

  test("projects large paste attachments as ArtifactRef instead of inline data", () => {
    const draft: PromptDraft = {
      version: 1,
      parts: [{ type: "text", text: "检查这个日志" }],
      attachments: [{
        id: `product-artifact:${"a".repeat(32)}`,
        kind: "pasted-text",
        label: "Pasted text · 42 KB",
        mediaType: "text/plain",
        bytes: 42 * 1024,
        artifactUri: `product-artifact://${"a".repeat(32)}`,
        preview: "first bounded preview",
      }],
      metadata: {},
    };

    expect(promptDraftToPlainText(draft)).toBe(
      `检查这个日志\n@artifact:product-artifact://${"a".repeat(32)}`,
    );
  });

  test("round-trips domain prompt parts without Lexical JSON", () => {
    const draft: PromptDraft = {
      version: 1,
      parts: [
        { type: "text", text: "Review " },
        {
          type: "reference",
          reference: {
            id: "comment-1",
            type: "review-comment",
            label: "OrderService.java:17",
            runId: "run-1",
            patchDigest: "a".repeat(64),
            file: "src/OrderService.java",
            side: "new",
            line: 17,
            endSide: "new",
            endLine: 19,
            text: "Prefer one settlement path",
          },
        },
      ],
      attachments: [],
      metadata: { intent: "review" },
    };

    const persisted = promptDraftToProductState(draft);
    expect(JSON.stringify(persisted)).not.toContain("lexical");
    expect(promptDraftFromProductState(persisted)).toEqual(
      normalizePromptDraft(draft),
    );
    const submission = promptDraftToSubmission(draft);
    expect(submission).toEqual(persisted);
    expect(submission).not.toBe(persisted);
    expect(promptDraftToPlainText(draft)).toContain(
      `run-1:${"a".repeat(64)}:src/OrderService.java:new:17-new:19[Prefer one settlement path]`,
    );
  });
});
