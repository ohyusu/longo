import { createEmptyPromptDraft, promptDraftToSubmission } from "@ohyusu/longo-app-client/prompt";
import { Sha256Accumulator } from "@ohyusu/longo-app-client/client";
import { bindComposerAdmission, retainedComposerAdmission } from "@/app/bootstrap/prepared-composer-admission";
import {
  appendReviewCommentToDraft,
  DEFAULT_PRODUCT_PREFERENCES,
  hasPreparedVerificationRequest,
  isPreparedVerificationRun,
  normalizeProductPreferences,
  preparedVerificationIdentity,
  productApprovalPolicy,
  productCollaborationMode,
  productDraftExecutionEnvironment,
  productDraftModelProfileId,
  productSubmissionId,
  productSubmissionModelProfileId,
  productSubmissionSessionId,
  reusableProductSubmissionId,
  reviewCommentsInDraft,
  removeReviewCommentFromDraft,
  withoutProductDraftControls,
  withPreparedVerificationIdentity,
  withProductApprovalPolicy,
  withProductCollaborationMode,
  withProductDraftExecutionEnvironment,
  withProductDraftModelProfileId,
  withProductSubmissionId,
  withProductSubmissionIdentity,
} from "@/product/state/product-state";
import { describe, expect, test } from "vitest";

describe("product draft controls", () => {
  test("keeps Project and Task navigation above the usable desktop width floor", () => {
    const narrow = {
      ...DEFAULT_PRODUCT_PREFERENCES,
      sessionWidth: 160,
    };
    expect(normalizeProductPreferences(narrow)).toEqual({
      ...narrow,
      sessionWidth: 280,
    });
    expect(normalizeProductPreferences(DEFAULT_PRODUCT_PREFERENCES))
      .toBe(DEFAULT_PRODUCT_PREFERENCES);
  });

  test("defaults permissions safely and keeps the task choice out of the submitted prompt", () => {
    expect(productApprovalPolicy(createEmptyPromptDraft())).toBe("request-approval");
    const prepared = withProductSubmissionIdentity(
      createEmptyPromptDraft(),
      "msg_permission",
      "session_permission",
      "profile_permission",
    );
    const assisted = withProductApprovalPolicy(prepared, "auto-review");
    const completeAccess = withProductApprovalPolicy(assisted, "full-access");

    expect(productApprovalPolicy(assisted)).toBe("auto-review");
    expect(productApprovalPolicy(completeAccess)).toBe("full-access");
    expect(productSubmissionId(completeAccess)).toBe("");
    expect(productSubmissionSessionId(completeAccess)).toBe("");
    expect(productSubmissionModelProfileId(completeAccess)).toBe("");
    expect(withoutProductDraftControls(completeAccess).metadata).toEqual({});
  });

  test("keeps collaboration mode UI-only and invalidates an admission identity when it changes", () => {
    const admitted = withProductSubmissionIdentity(createEmptyPromptDraft(),
      "msg_plan", "session_plan", "profile_plan");
    const planning = withProductCollaborationMode(admitted, "plan");

    expect(productCollaborationMode(createEmptyPromptDraft())).toBe("default");
    expect(productCollaborationMode(planning)).toBe("plan");
    expect(productSubmissionId(planning)).toBe("");
    expect(productSubmissionSessionId(planning)).toBe("");
    expect(withoutProductDraftControls(planning).metadata).toEqual({});
    expect(productCollaborationMode(withProductCollaborationMode(planning, "default"))).toBe("default");
  });

  test("persists a retry identity without leaking it into the Product prompt", () => {
    const draft = withProductSubmissionIdentity({
      ...createEmptyPromptDraft(),
      parts: [{ type: "text", text: "Keep the public API stable" }],
      metadata: { source: "composer" },
    }, "msg_retry_1", "session_retry_1", "profile_flash");

    expect(productSubmissionId(draft)).toBe("msg_retry_1");
    expect(productSubmissionSessionId(draft)).toBe("session_retry_1");
    expect(productSubmissionModelProfileId(draft)).toBe("profile_flash");
    expect(reusableProductSubmissionId(draft)).toBe("msg_retry_1");
    expect(withoutProductDraftControls(draft).metadata).toEqual({ source: "composer" });
  });

  test("persists the next-Run model choice without leaking it into the prompt", () => {
    const admitted = withProductSubmissionIdentity({
      ...createEmptyPromptDraft(),
      metadata: { source: "composer" },
    }, "msg_old", "session_old", "profile-flash");
    const selected = withProductDraftModelProfileId(admitted, "profile-pro");

    expect(productDraftModelProfileId(selected)).toBe("profile-pro");
    expect(productSubmissionId(selected)).toBe("");
    expect(productSubmissionSessionId(selected)).toBe("");
    expect(productSubmissionModelProfileId(selected)).toBe("");
    expect(withoutProductDraftControls(selected).metadata).toEqual({ source: "composer" });
    expect(withProductDraftModelProfileId(selected, "profile-pro")).toBe(selected);
  });

  test("persists only the Java worktree identity and never leaks execution controls into the prompt", () => {
    const admitted = withProductSubmissionIdentity(createEmptyPromptDraft(),
      "msg_local", "session_local", "profile-flash");
    const selected = withProductDraftExecutionEnvironment(admitted, { kind: "worktree" });
    const resolved = withProductDraftExecutionEnvironment(selected, {
      kind: "worktree",
      sessionId: "session_worktree",
    });

    expect(productDraftExecutionEnvironment(selected)).toEqual({ kind: "worktree" });
    expect(productDraftExecutionEnvironment(resolved)).toEqual({
      kind: "worktree",
      sessionId: "session_worktree",
    });
    expect(productSubmissionId(selected)).toBe("");
    expect(withoutProductDraftControls(resolved).metadata).toEqual({});
    expect(JSON.stringify(resolved)).not.toContain("workspacePath");
    expect(productDraftExecutionEnvironment(withProductDraftExecutionEnvironment(
      resolved,
      { kind: "local" },
    ))).toEqual({ kind: "local" });
  });

  test("keeps a damaged worktree reservation fail-closed instead of falling back to Local", () => {
    const invalidSessionIds = [" session_with_space", "x".repeat(161)];

    for (const sessionId of invalidSessionIds) {
      const recovered = {
        ...createEmptyPromptDraft(),
        metadata: {
          "compileflow.product.draftExecutionEnvironment": "worktree",
          "compileflow.product.draftExecutionSessionId": sessionId,
        },
      };

      expect(productDraftExecutionEnvironment(recovered)).toEqual({ kind: "worktree" });
    }
  });

  test("reuses an input id only for the exact canonical submitted content", () => {
    const prepared = withProductSubmissionIdentity({
      ...createEmptyPromptDraft(),
      parts: [{ type: "text", text: "Run the exact checks" }],
    }, "msg_bound", "session_bound", "profile_bound");

    expect(reusableProductSubmissionId(prepared)).toBe("msg_bound");
    expect(reusableProductSubmissionId({
      ...prepared,
      parts: [...prepared.parts, { type: "text", text: " against the latest change" }],
    })).toBe("");
    expect(reusableProductSubmissionId(withProductSubmissionId(
      prepared,
      "msg_unbound_after_edit",
    ))).toBe("");
  });

  test("retains the exact admission after Product State reorders metadata keys", () => {
    const admission = {
      method: "run/steer" as const,
      runId: "run_original",
    };
    const prepared = bindComposerAdmission({
      ...createEmptyPromptDraft(),
      parts: [{ type: "text", text: "Keep the same request" }],
      metadata: { source: "composer", purpose: "review" },
    }, "msg_reordered", "session_reordered", "profile_reordered", admission);
    const restored = {
      ...prepared,
      metadata: Object.fromEntries(Object.entries(prepared.metadata).reverse()),
    };

    expect(reusableProductSubmissionId(restored)).toBe("msg_reordered");
    expect(retainedComposerAdmission(restored)).toEqual(admission);
    const changed = { ...restored, metadata: { ...restored.metadata, purpose: "release" } };
    expect(reusableProductSubmissionId(changed)).toBe("");
    expect(retainedComposerAdmission(changed)).toBeUndefined();
  });

  test("accepts an unchanged retry digest retained before canonical key ordering", () => {
    const prepared = withProductSubmissionIdentity({
      ...createEmptyPromptDraft(),
      parts: [{ type: "text", text: "Preserve the retained request" }],
      metadata: { source: "composer", purpose: "review" },
    }, "msg_legacy_digest", "session_legacy_digest", "profile_legacy_digest");
    const legacyDigest = new Sha256Accumulator();
    legacyDigest.update(JSON.stringify(promptDraftToSubmission(withoutProductDraftControls(prepared))));
    const retained = {
      ...prepared,
      metadata: {
        ...prepared.metadata,
        "compileflow.product.submissionContentDigest": legacyDigest.digestHex(),
      },
    };

    expect(reusableProductSubmissionId(retained)).toBe("msg_legacy_digest");
    expect(reusableProductSubmissionId({
      ...retained, parts: [{ type: "text", text: "A different request" }],
    })).toBe("");
  });

  test("invalidates the retained Session whenever edited content receives a new input identity", () => {
    const prepared = withProductSubmissionIdentity(
      createEmptyPromptDraft(),
      "msg_before_edit",
      "session_before_edit",
      "profile_before_edit",
    );
    const edited = withProductSubmissionId(prepared, "msg_after_edit");

    expect(productSubmissionId(edited)).toBe("msg_after_edit");
    expect(productSubmissionSessionId(edited)).toBe("");
    expect(productSubmissionModelProfileId(edited)).toBe("");
  });

  test("keeps a prepared verification action UI-only and clears it on explicit editing", () => {
    const prepared = withPreparedVerificationIdentity({
      ...createEmptyPromptDraft(),
      parts: [{ type: "text", text: "Run the exact checks" }],
      metadata: { source: "review" },
    }, "session-1:run-2");

    expect(preparedVerificationIdentity(prepared)).toBe("session-1:run-2");
    expect(isPreparedVerificationRun(prepared, "session-1", "run-2")).toBe(true);
    expect(isPreparedVerificationRun(prepared, "session-1", "run-other")).toBe(false);
    expect(hasPreparedVerificationRequest(prepared, "session-1")).toBe(true);
    expect(hasPreparedVerificationRequest(prepared, "session-other")).toBe(false);
    expect(withoutProductDraftControls(prepared).metadata).toEqual({ source: "review" });
    expect(preparedVerificationIdentity(withPreparedVerificationIdentity(prepared))).toBe("");
  });

  test("keeps exact Review comments inside the task-scoped Composer draft", () => {
    const first = {
      type: "review-comment" as const,
      id: "review-1",
      label: "Main.java:new line 2",
      runId: "run-1",
      patchDigest: "a".repeat(64),
      file: "Main.java",
      side: "new" as const,
      line: 2,
      text: "Keep the return value configurable.",
    };
    const second = { ...first, id: "review-2", line: 3, text: "Add the boundary check." };
    const existing = {
      ...createEmptyPromptDraft(),
      parts: [{ type: "text" as const, text: "Preserve the public API." }],
    };
    const withFirst = appendReviewCommentToDraft(existing, first, "Please address these review comments:");
    expect(removeReviewCommentFromDraft(withFirst, first.id, "请按以下审查意见修改：")).toEqual(existing);
    expect(withoutProductDraftControls(withFirst).metadata).toEqual(existing.metadata);
    const withBoth = appendReviewCommentToDraft(withFirst, second, "Please address these review comments:");
    const replaced = appendReviewCommentToDraft(
      withBoth,
      { ...first, text: "Keep this configurable and documented." },
      "Please address these review comments:",
    );

    expect(reviewCommentsInDraft(replaced)).toEqual([
      { ...first, text: "Keep this configurable and documented." },
      second,
    ]);
    expect(replaced.parts.filter((part) => part.type === "text"
      && part.text === "Please address these review comments:")).toHaveLength(1);
    expect(replaced.parts[0]).toEqual(existing.parts[0]);

    const normalized = {
      ...replaced,
      parts: [
        { type: "text" as const, text: "Preserve the public API.\n\nPlease address these review comments:" },
        { type: "reference" as const, reference: replaced.parts.find((part) => part.type === "reference")!.reference },
      ],
    };
    expect(removeReviewCommentFromDraft(
      normalized,
      "review-1",
      "Please address these review comments:",
    ).parts).toEqual([{ type: "text", text: "Preserve the public API." }]);

    const insertedParts = appendReviewCommentToDraft(existing, first, "Please address these review comments:");
    expect(removeReviewCommentFromDraft(
      insertedParts,
      "review-1",
      "Please address these review comments:",
    ).parts).toEqual(existing.parts);
  });
});
