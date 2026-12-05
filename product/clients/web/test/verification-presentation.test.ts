import { describe, expect, test } from "vitest";
import {
  deliverySummary,
  verificationAttemptExplanation,
  verificationKindLabel,
  verificationProductStatusLabel,
  verificationStatusLabel,
  verificationSummaryFallback,
} from "@/projection/verification-presentation";
import type { VerificationView } from "@ohyusu/longo-app-client/projection";

describe("delivery evidence product language", () => {
  test("localizes stable Java reason codes and keeps unknown diagnostics out of product copy", () => {
    expect(deliverySummary(
      "code.answered",
      "The final response completed with complete evidence that no workspace change was made",
    )).toBe("已完成，没有修改文件。");
    expect(deliverySummary("provider.future-status", "Exact provider evidence"))
      .toBe("当前证据不足以说明这项操作的结果。请先核对项目状态与相关记录，再决定下一步。");
    expect(deliverySummary("git.reviewed-workspace-changes-missing", "Exact Git evidence"))
      .toBe("项目内容已在审查后变化。没有提交任何内容；请重新核对当前变更。");
  });

  test("distinguishes unverified from an observed verification failure", () => {
    expect(verificationStatusLabel("unverified")).toBe("尚未检查");
    expect(verificationStatusLabel("failed")).toBe("未通过");
  });

  test("presents every Java build-evidence kind in ordinary product language", () => {
    expect([
      verificationKindLabel("MAVEN_COMPILE"),
      verificationKindLabel("GRADLE_COMPILE"),
      verificationKindLabel("PROJECT_VERIFY_SCRIPT"),
      verificationKindLabel("NODE_TEST"),
      verificationKindLabel("GIT_DIFF_CHECK"),
    ]).toEqual([
      "Maven 仅编译",
      "Gradle 仅编译",
      "项目检查脚本",
      "Node.js 测试",
      "补丁空白检查",
    ]);
    expect(verificationKindLabel("GRADLE_COMPILE", "en-US")).toBe("Gradle compile only");
  });

  test("explains why a recognized check did not count without exposing Java codes", () => {
    expect(verificationAttemptExplanation(
      "VALIDATION_PARTIAL_TEST_SELECTION",
      "Gradle command-line test filters do not establish full task-scope verification",
    )).toBe("这里只运行了部分测试，结果不足以覆盖当前改动。");
    expect(verificationAttemptExplanation(
      "VALIDATION_FAILURE_IGNORED",
      "Maven fail-never mode cannot establish that validation succeeded",
      "en-US",
    )).toBe("This command ignores build failures, so a successful exit cannot count as a pass.");
  });

  test("uses localized fallback copy instead of an unclassified authoritative sentence", () => {
    expect(verificationSummaryFallback("failed")).toBe("检查未通过。请修复问题后重新运行检查。");
    expect(verificationSummaryFallback("partial", "en-US"))
      .toBe("The current checks are incomplete. Run the remaining checks before delivery.");
  });

  test("turns admission dimensions into one actionable product status", () => {
    const stale: VerificationView = {
      status: "partial",
      summary: "",
      required: true,
      relation: "STALE",
      kind: "MAVEN",
      commandDigest: "",
      workspaceDigest: "",
      currentWorkspaceDigest: "",
      scopeComplete: false,
      evidenceComplete: true,
      artifacts: [],
      attempts: [],
    };
    expect(verificationProductStatusLabel(stale)).toBe("待重新验证");
    expect(verificationProductStatusLabel({ ...stale, status: "running" })).toBe("检查中");
    expect(verificationProductStatusLabel({
      ...stale,
      status: "passed",
      relation: "CURRENT",
      scopeComplete: true,
    })).toBe("已通过");
    const noChangeAttempt = {
      toolCallId: "check-no-change",
      command: "./mvnw test",
      commandTruncated: false,
      outcome: "passed" as const,
      exitCode: 0,
      durationMillis: 1200,
      kind: "MAVEN",
      commandDigest: "d".repeat(64),
      reasonCode: "VALIDATION_PASSED",
      authoritativeExplanation: "Validation passed",
      artifacts: [],
    };
    expect(verificationProductStatusLabel({
      ...stale,
      status: "passed",
      required: false,
      relation: "NONE",
      attempts: [noChangeAttempt],
    })).toBe("已通过");
    expect(verificationProductStatusLabel({
      ...stale,
      status: "unverified",
      required: false,
      relation: "NONE",
      attempts: [{ ...noChangeAttempt, outcome: "not-accepted" }],
    })).toBe("结果不完整");
  });
});
