import { describe, expect, it } from "vitest";

import { createArtifactReviewFixture } from "@/projection/fixtures/artifact-review-fixture";
import {
  createDeliveryReadyFixture,
  createInterruptedChangesFixture,
  createPreparedRecoveryFixture,
  createProviderRejectedFixture,
  createQuestionWorkbenchFixture,
  createUnknownDiagnosticFixture,
} from "@/projection/fixtures/workbench-fixture";

describe("workbench fixture product contracts", () => {
  it("preserves failed execution history before the later authoritative verification", () => {
    const snapshot = createDeliveryReadyFixture();
    const failedCommandIndex = snapshot.committedRows.findIndex((row) => (
      row.kind === "command" && row.status === "failed"
    ));
    const currentVerificationIndex = snapshot.committedRows.findIndex((row) => (
      row.kind === "verification"
      && row.status === "passed"
      && row.summary === "最新代码已通过检查，可以审查和交付。"
    ));

    expect(failedCommandIndex).toBeGreaterThanOrEqual(0);
    expect(currentVerificationIndex).toBeGreaterThan(failedCommandIndex);
  });

  it("uses one current workspace identity for a passed delivery conclusion", () => {
    const verification = createDeliveryReadyFixture().verification;

    expect(verification.relation).toBe("CURRENT");
    expect(verification.commandDigest).toBe(verification.attempts.at(-1)?.commandDigest);
    expect(verification.workspaceDigest).toBe(verification.currentWorkspaceDigest);
  });

  it.each([
    ["provider rejection", createProviderRejectedFixture],
    ["unknown outcome", createUnknownDiagnosticFixture],
    ["interrupted changes", createInterruptedChangesFixture],
  ])("keeps %s aligned with Java-required safe continuation", (_name, createFixture) => {
    const snapshot = createFixture();
    const selected = snapshot.sessions.find((session) => session.id === snapshot.selectedSessionId);

    expect(selected?.continuation).toBe("RECOVERY_REQUIRED");
    expect(snapshot.committedRows).toContainEqual(expect.objectContaining({
      id: `recovery-required:${snapshot.selectedSessionId}`,
      kind: "recovery",
      prepareAvailable: true,
    }));
  });

  it("routes a rejected DeepSeek task back to its exact provider without losing recovery", () => {
    const snapshot = createProviderRejectedFixture();
    const providerNotice = snapshot.committedRows.find((row) => row.kind === "notice");

    expect(snapshot.productHost.provider).toBe("deepseek");
    expect(providerNotice).toMatchObject({
      action: "configure-provider",
      actionProvider: "deepseek",
    });
  });

  it("keeps a Host-prepared recovery distinct from one that still needs preparation", () => {
    const snapshot = createPreparedRecoveryFixture();
    const selected = snapshot.sessions.find((session) => session.id === snapshot.selectedSessionId);

    expect(selected?.continuation).toBe("RECOVERY");
    expect(snapshot.committedRows).toContainEqual(expect.objectContaining({
      id: `recovery-prepared:${snapshot.selectedSessionId}`,
      kind: "recovery",
      prepareAvailable: false,
    }));
  });

  it("does not retain fake Provider or Tool activity while waiting for a human answer", () => {
    const snapshot = createQuestionWorkbenchFixture();

    expect(snapshot.phase).toBe("waiting-for-question");
    expect(snapshot.modelActivity).toBeUndefined();
    expect(snapshot.pendingQuestions).toHaveLength(1);
    expect(snapshot.committedRows.some((row) => (
      row.kind === "work-group" && row.status === "active"
    ))).toBe(false);
  });

  it("keeps the switched Artifact task's patch, counts, and criterion evidence coherent", () => {
    const snapshot = createArtifactReviewFixture();
    const changeRow = snapshot.committedRows.find((row) => row.kind === "change");
    const patchCounts = snapshot.changes.map((change) => ({
      additions: change.patch.split("\n").filter((line) => line.startsWith("+") && !line.startsWith("+++")).length,
      deletions: change.patch.split("\n").filter((line) => line.startsWith("-") && !line.startsWith("---")).length,
    }));

    expect(patchCounts).toEqual(snapshot.changes.map((change) => ({
      additions: change.additions,
      deletions: change.deletions,
    })));
    expect(changeRow).toMatchObject({
      files: snapshot.changes.length,
      additions: patchCounts.reduce((total, count) => total + count.additions, 0),
      deletions: patchCounts.reduce((total, count) => total + count.deletions, 0),
      paths: snapshot.changes.map((change) => change.path),
    });
    expect(snapshot.taskBrief.successCriteria.every((criterion) => (
      criterion.evidenceCommandDigest === snapshot.verification.commandDigest
      && criterion.evidenceWorkspaceDigest === snapshot.verification.workspaceDigest
    ))).toBe(true);
  });
});
