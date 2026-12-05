import { describe, expect, test } from "vitest";
import {
  createCriticalContextFixture,
  createQuestionWorkbenchFixture,
  createRunningWorkbenchFixture,
  createUnknownDiagnosticFixture,
  createWorkbenchFixture,
} from "@/projection/fixtures/workbench-fixture";
import {
  canContinueInFreshTask,
  shouldShowContextCompactionNotice,
} from "@/product/task/context-handoff";
import { createContextHandoffDraft } from "@/product/task/context-handoff-draft";

describe("context handoff", () => {
  test("creates a bounded editable draft from authoritative task facts", () => {
    const projection = createCriticalContextFixture();
    const draft = createContextHandoffDraft(projection, "zh-CN");

    expect(shouldShowContextCompactionNotice(projection)).toBe(true);
    expect(draft?.parts).toHaveLength(1);
    const text = draft?.parts[0]?.type === "text" ? draft.parts[0].text : "";
    expect(text).toContain(`目标：${projection.taskBrief.objective}`);
    expect(text).toContain(projection.taskBrief.successCriteria[0]?.text);
    expect(text).toContain("当前工作区已通过定向检查。");
    expect(text).toContain("最近检查：已通过 · 对应当前变更");
    expect(text).not.toContain("passed / CURRENT");
    expect(text).toContain("不要假定先前的工具调用、检查或外部操作仍然有效");
    expect(draft?.attachments).toEqual([]);
  });

  test("creates an English handoff without leaking internal verification enums", () => {
    const draft = createContextHandoffDraft(createCriticalContextFixture(), "en-US");
    const text = draft?.parts[0]?.type === "text" ? draft.parts[0].text : "";

    expect(text).toContain("Latest checks: Passed · Matches current changes");
    expect(text).not.toContain("passed / CURRENT");
  });

  test("does not tell the next task that an insufficient no-change check never ran", () => {
    const base = createCriticalContextFixture();
    const projection = {
      ...base,
      changes: [],
      sessions: base.sessions.map((session) => session.id === base.selectedSessionId
        ? { ...session, taskOutcome: "answered" as const }
        : session),
      verification: {
        ...base.verification,
        status: "unverified" as const,
        required: false,
        relation: "NONE" as const,
        summary: "只运行了部分测试。",
        attempts: [{
          toolCallId: "partial-check",
          command: "./mvnw test -Dtest=OnlyOneTest",
          commandTruncated: false,
          outcome: "not-accepted" as const,
          exitCode: 0,
          durationMillis: 850,
          kind: "MAVEN",
          commandDigest: "e".repeat(64),
          reasonCode: "VALIDATION_PARTIAL_TEST_SELECTION",
          authoritativeExplanation: "Partial test selection",
          artifacts: [],
        }],
      },
    };
    const draft = createContextHandoffDraft(projection, "zh-CN");
    const text = draft?.parts[0]?.type === "text" ? draft.parts[0].text : "";

    expect(text).toContain("最近检查：结果不完整 · 未改文件");
    expect(text).not.toContain("最近检查：尚未检查");
  });

  test("states every bounded omission instead of silently losing task requirements", () => {
    const base = createCriticalContextFixture();
    const projection = {
      ...base,
      taskBrief: {
        ...base.taskBrief,
        successCriteria: Array.from({ length: 10 }, (_, index) => ({
          ...base.taskBrief.successCriteria[0]!,
          id: `criterion-${index}`,
          text: `验收条件 ${index}`,
        })),
        constraints: Array.from({ length: 11 }, (_, index) => ({
          ...base.taskBrief.constraints[0]!,
          id: `constraint-${index}`,
          text: `约束 ${index}`,
        })),
      },
      changes: Array.from({ length: 22 }, (_, index) => ({
        ...base.changes[0]!,
        path: `src/File${index}.java`,
      })),
    };
    const draft = createContextHandoffDraft(projection, "zh-CN");
    const text = draft?.parts[0]?.type === "text" ? draft.parts[0].text : "";

    expect(text).toContain("验收条件 7");
    expect(text).not.toContain("验收条件 8");
    expect(text).toContain("另有 2 项未列出");
    expect(text).toContain("另有 3 项未列出");
    expect(text).toContain("另有 2 个文件未列出");
  });

  test("never offers a fresh-task shortcut across an UNKNOWN recovery boundary", () => {
    const projection = createUnknownDiagnosticFixture();

    expect(canContinueInFreshTask(projection)).toBe(false);
    expect(shouldShowContextCompactionNotice(projection)).toBe(false);
    expect(createContextHandoffDraft(projection, "en-US")).toBeUndefined();
  });

  test.each([
    ["active run", createRunningWorkbenchFixture],
    ["approval", createWorkbenchFixture],
    ["question", createQuestionWorkbenchFixture],
    ["queued input", () => ({
      ...createCriticalContextFixture(),
      pendingInputs: createRunningWorkbenchFixture().pendingInputs,
    })],
  ])("uses one eligibility rule when blocked by %s", (_reason, fixture) => {
    const projection = fixture();

    expect(canContinueInFreshTask(projection)).toBe(false);
    expect(createContextHandoffDraft(projection, "en-US")).toBeUndefined();
  });
});
