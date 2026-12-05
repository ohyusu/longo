import type { GitDeliveryView } from "@ohyusu/longo-app-client/projection";
import { GitDeliveryDialog } from "@/product/review/git-delivery-dialog";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";

const emptyPush = (): GitDeliveryView["push"] => ({
  phase: "idle",
  operationId: "",
  preview: null,
  result: null,
  error: "",
});

const emptyPullRequest = (): GitDeliveryView["pullRequest"] => ({
  phase: "idle",
  operationId: "",
  preview: null,
  result: null,
  error: "",
});

describe("GitDeliveryDialog", () => {
  test("uses product file status labels instead of Git's internal enum letters", () => {
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        delivery={{
          phase: "settled",
          operationId: "operation-status-labels",
          preview: {
            ...localDeliveryTarget(false),
            outcome: "READY",
            sessionId: "session-1",
            runId: "run-1",
            branch: "main",
            headOid: "1".repeat(40),
            treeOid: "2".repeat(40),
            previewDigest: "3".repeat(64),
            suggestedMessage: "Update files",
            verificationKind: "",
            files: [
              { path: "src/New.java", status: "ADDED", additions: 4, deletions: 0 },
              { path: "src/Order.java", status: "MODIFIED", additions: 2, deletions: 1 },
              { path: "src/Old.java", status: "DELETED", additions: 0, deletions: 8 },
            ],
            receipt: [],
            reasonCode: "",
            explanation: "",
          },
          result: null,
          error: "",
          push: emptyPush(),
          pullRequest: emptyPullRequest(),
        }}
        onCommit={vi.fn(async () => true)}
        onRefresh={vi.fn(async () => true)}
        onReconcile={vi.fn(async () => true)}
      />,
    );

    expect(screen.getByText("新增")).toBeTruthy();
    expect(screen.getByText("修改")).toBeTruthy();
    expect(screen.getByText("删除")).toBeTruthy();
    expect(screen.queryByText(/^A$/u)).toBeNull();
    expect(screen.queryByText(/^M$/u)).toBeNull();
    expect(screen.queryByText(/^D$/u)).toBeNull();
  });

  test("recovers a prepared Worktree commit by applying it locally", async () => {
    const onCommit = vi.fn(async () => true);
    const onReconcile = vi.fn(async () => true);
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        executionEnvironment="worktree"
        delivery={{
          phase: "settled",
          operationId: "operation-worktree",
          preview: {
            ...managedDeliveryTarget(),
            outcome: "ALREADY_COMMITTED",
            sessionId: "session-worktree",
            runId: "run-worktree",
            branch: "",
            headOid: "",
            treeOid: "",
            previewDigest: "",
            suggestedMessage: "",
            verificationKind: "",
            files: [],
            receipt: [{
              operationId: "d34784d8-ae63-4f85-a44a-f6f628f1ba57",
              sessionId: "session-worktree",
              runId: "run-worktree",
              branch: "longo/task-aabbccddeeff",
              commitOid: "4".repeat(40),
              parentOid: "1".repeat(40),
              treeOid: "2".repeat(40),
              message: "Complete the Worktree task",
              committedAt: "2026-08-25T00:00:00Z",
            }],
            reasonCode: "",
            explanation: "",
          },
          result: null,
          error: "",
          push: emptyPush(),
          pullRequest: emptyPullRequest(),
        }}
        onCommit={onCommit}
        onRefresh={vi.fn(async () => true)}
        onReconcile={onReconcile}
      />,
    );

    expect(screen.getByText("隔离提交已准备好")).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "应用到本地" }));
    expect(onCommit).toHaveBeenCalledOnce();
    expect(onCommit).toHaveBeenCalledWith("Complete the Worktree task");
    expect(onReconcile).not.toHaveBeenCalled();
  });

  test.each(["NOT_STARTED", "RUNNING", "FAILED", "UNKNOWN", "UNAVAILABLE"] as const)(
    "keeps the confirmed commit visible but blocks Push when target verification is %s", async (status) => {
      const onReconcile = vi.fn(async () => true);
      const onCommit = vi.fn(async () => true);
      render(<GitDeliveryDialog open onOpenChange={vi.fn()} executionEnvironment="worktree"
        delivery={{ phase: "settled", operationId: "delivery-original", preview: null, error: "",
          push: emptyPush(), pullRequest: emptyPullRequest(), result: {
            ...managedDeliveryTarget(), outcome: "ALREADY_COMMITTED", operationId: "delivery-original",
            sessionId: "session", runId: "run", currentHeadOid: "c".repeat(40), reasonCode: "", explanation: "",
            receipt: [{ operationId: "delivery-original", sessionId: "session", runId: "run", branch: "isolated",
              parentOid: "a".repeat(40), treeOid: "b".repeat(40), commitOid: "c".repeat(40), message: "Reviewed change",
              committedAt: "2026-10-30T00:00:00Z" }],
            targetHandoff: { kind: "MANAGED", status: "CONFIRMED", targetBranch: "main",
              observedHeadOid: "c".repeat(40), observedTreeOid: "b".repeat(40), reasonCode: "", explanation: "" },
            targetVerification: { ...managedDeliveryTarget().targetVerification, status,
              attemptId: status === "NOT_STARTED" || status === "UNAVAILABLE" ? "" : "original-attempt",
              verifierSpecRef: status === "UNAVAILABLE" ? "" : "1".repeat(64),
              originalCommandDigest: status === "UNAVAILABLE" ? "" : "2".repeat(64),
              targetTreeOid: status === "UNAVAILABLE" ? "" : "b".repeat(40),
              expectedWorkspaceDigest: status === "UNAVAILABLE" ? "" : "3".repeat(64),
              observedWorkspaceDigest: "", evidenceRef: status === "FAILED" ? "4".repeat(64) : "",
              reasonCode: status === "FAILED" || status === "UNKNOWN" || status === "UNAVAILABLE" ? "target.verify" : "",
              explanation: status === "FAILED" || status === "UNKNOWN" || status === "UNAVAILABLE" ? "Private diagnostic" : "" },
          } }} onCommit={onCommit} onRefresh={vi.fn(async () => true)} onReconcile={onReconcile}
        onPreviewPush={vi.fn(async () => true)} />);
      expect(screen.getByText(/cccccccccccc/u)).toBeTruthy();
      expect(screen.queryByText("变更已应用到本地")).toBeNull();
      expect(screen.queryByRole("button", { name: "推送分支" })).toBeNull();
      expect(screen.queryByRole("button", { name: "应用到本地" })).toBeNull();
      expect(screen.queryByText("Private diagnostic")).toBeNull();
      await userEvent.click(screen.getByRole("button", { name: "核对目标交付" }));
      expect(onReconcile).toHaveBeenCalledOnce();
      expect(onCommit).not.toHaveBeenCalled();
      if (status === "NOT_STARTED") {
        await userEvent.click(screen.getByRole("button", { name: "验证目标" }));
        expect(onCommit).toHaveBeenCalledOnce();
        expect(onCommit).toHaveBeenCalledWith("Reviewed change");
      } else {
        expect(screen.queryByRole("button", { name: "验证目标" })).toBeNull();
      }
    },
  );

  test("offers an explicit return to the task after an authoritative commit", async () => {
    const onDone = vi.fn();
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        delivery={{
          phase: "settled",
          operationId: "operation-1",
          preview: null,
          result: {
            ...localDeliveryTarget(true),
            operationId: "operation-1",
            sessionId: "session-1",
            runId: "run-1",
            outcome: "COMMITTED",
            currentHeadOid: "4444444444444444",
            reasonCode: "",
            explanation: "",
            receipt: [{
              operationId: "operation-1",
              sessionId: "session-1",
              runId: "run-1",
              branch: "main",
              commitOid: "4444444444444444",
              parentOid: "1111111111111111",
              treeOid: "2222222222222222",
              message: "Complete the task",
              committedAt: "2026-08-25T00:00:00Z",
            }],
          },
          error: "",
          push: emptyPush(),
          pullRequest: emptyPullRequest(),
        }}
        onCommit={vi.fn(async () => true)}
        onRefresh={vi.fn(async () => true)}
        onReconcile={vi.fn(async () => true)}
        onDone={onDone}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "返回任务" }));
    expect(onDone).toHaveBeenCalledOnce();
  });

  test("keeps transport diagnostics collapsed and copyable", () => {
    const delivery: GitDeliveryView = {
      phase: "settled",
      operationId: "operation-1",
      preview: null,
      result: null,
      error: "git command exited with status 128",
      push: emptyPush(),
      pullRequest: emptyPullRequest(),
    };
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        delivery={delivery}
        onCommit={vi.fn(async () => false)}
        onRefresh={vi.fn(async () => false)}
        onReconcile={vi.fn(async () => false)}
      />,
    );

    expect(screen.getByText("没有收到可用的操作确认。请先核对当前提交与项目状态，再决定是否继续；可复制诊断信息用于排查。")).toBeTruthy();
    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/git command exited with status 128/u)).toBeNull();
  });

  test("keeps an UNKNOWN reason code out of the DOM and copyable", () => {
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        delivery={{
          phase: "settled",
          operationId: "operation-unknown",
          preview: null,
          result: {
            ...localDeliveryTarget(false),
            operationId: "operation-unknown",
            sessionId: "session-1",
            runId: "run-1",
            outcome: "UNKNOWN",
            currentHeadOid: "",
            reasonCode: "git.commit-outcome-unknown",
            explanation: "Confirmation was lost after dispatch",
            receipt: [],
          },
          error: "",
          push: emptyPush(),
          pullRequest: emptyPullRequest(),
        }}
        onCommit={vi.fn(async () => false)}
        onRefresh={vi.fn(async () => false)}
        onReconcile={vi.fn(async () => false)}
      />,
    );

    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/git\.commit-outcome-unknown/u)).toBeNull();
    expect(screen.queryByText(/Confirmation was lost after dispatch/u)).toBeNull();
  });

  test("confirms a non-force Push and reconciles an unknown remote outcome", async () => {
    const onPush = vi.fn(async () => true);
    const onReconcilePush = vi.fn(async () => true);
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        delivery={{
          phase: "settled",
          operationId: "operation-push",
          preview: null,
          result: null,
          error: "",
          push: {
            phase: "ready",
            operationId: "123e4567-e89b-42d3-a456-426614174009",
            preview: {
              outcome: "READY",
              sessionId: "session-1",
              runId: "run-1",
              remote: "origin",
              remoteLocation: "https://github.com/example/project.git",
              branch: "feature/retry-fix",
              remoteRef: "refs/heads/feature/retry-fix",
              localOid: "a".repeat(40),
              remoteOid: "",
              previewDigest: "b".repeat(64),
              receipt: [],
              reasonCode: "",
              explanation: "",
            },
            result: {
              outcome: "UNKNOWN",
              operationId: "123e4567-e89b-42d3-a456-426614174009",
              sessionId: "session-1",
              runId: "run-1",
              currentRemoteOid: "",
              receipt: [],
              reasonCode: "git.push-outcome-unknown",
              explanation: "Remote confirmation was lost",
            },
            error: "",
          },
          pullRequest: emptyPullRequest(),
        }}
        onCommit={vi.fn(async () => true)}
        onRefresh={vi.fn(async () => true)}
        onReconcile={vi.fn(async () => true)}
        onPush={onPush}
        onReconcilePush={onReconcilePush}
      />,
    );

    expect(screen.getByText("推送结果暂时无法确认")).toBeTruthy();
    expect(screen.queryByText(/git\.push-outcome-unknown/u)).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "核对远端" }));
    expect(onReconcilePush).toHaveBeenCalledOnce();
    expect(onPush).not.toHaveBeenCalled();
  });

  test("creates a pull request from an authoritative preview", async () => {
    const onCreatePullRequest = vi.fn(async () => true);
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        delivery={{
          phase: "settled",
          operationId: "operation-pr",
          preview: null,
          result: null,
          error: "",
          push: emptyPush(),
          pullRequest: {
            phase: "ready",
            operationId: "123e4567-e89b-42d3-a456-426614174010",
            preview: {
              outcome: "READY",
              sessionId: "session-1",
              runId: "run-1",
              host: "github.com",
              repository: "example/project",
              baseBranch: "main",
              headBranch: "feature/retry-fix",
              commitOid: "a".repeat(40),
              previousRequestNumber: 40,
              suggestedTitle: "Fix retry settlement",
              suggestedBody: "## Summary\n\n- settle retry results exactly once",
              previewDigest: "b".repeat(64),
              receipt: [],
              reasonCode: "",
              explanation: "",
            },
            result: null,
            error: "",
          },
        }}
        onCommit={vi.fn(async () => true)}
        onRefresh={vi.fn(async () => true)}
        onReconcile={vi.fn(async () => true)}
        onCreatePullRequest={onCreatePullRequest}
      />,
    );

    const user = userEvent.setup();
    const title = screen.getByRole("textbox", { name: "标题" });
    await user.clear(title);
    await user.type(title, "Prevent duplicate retry settlement");
    await user.click(screen.getByRole("checkbox", { name: "先创建为草稿" }));
    await user.click(screen.getByRole("button", { name: "创建拉取请求" }));

    expect(onCreatePullRequest).toHaveBeenCalledWith(
      "Prevent duplicate retry settlement",
      "## Summary\n\n- settle retry results exactly once",
      true,
    );
  });

  test("reconciles an unknown pull request outcome without retrying creation", async () => {
    const onCreatePullRequest = vi.fn(async () => true);
    const onReconcilePullRequest = vi.fn(async () => true);
    render(
      <GitDeliveryDialog
        open
        onOpenChange={vi.fn()}
        delivery={{
          phase: "settled",
          operationId: "operation-pr-unknown",
          preview: null,
          result: null,
          error: "",
          push: emptyPush(),
          pullRequest: {
            phase: "settled",
            operationId: "123e4567-e89b-42d3-a456-426614174011",
            preview: null,
            result: {
              outcome: "UNKNOWN",
              operationId: "123e4567-e89b-42d3-a456-426614174011",
              sessionId: "session-1",
              runId: "run-1",
              receipt: [],
              reasonCode: "git.pull-request-outcome-unknown",
              explanation: "GitHub confirmation was lost",
            },
            error: "",
          },
        }}
        onCommit={vi.fn(async () => true)}
        onRefresh={vi.fn(async () => true)}
        onReconcile={vi.fn(async () => true)}
        onCreatePullRequest={onCreatePullRequest}
        onReconcilePullRequest={onReconcilePullRequest}
      />,
    );

    expect(screen.getByText("创建结果暂时无法确认")).toBeTruthy();
    expect(screen.queryByText(/git\.pull-request-outcome-unknown/u)).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "核对 GitHub" }));
    expect(onReconcilePullRequest).toHaveBeenCalledOnce();
    expect(onCreatePullRequest).not.toHaveBeenCalled();
  });
});

function localDeliveryTarget(deliveryComplete: boolean) {
  return {
    targetHandoff: { kind: "LOCAL", status: "NOT_REQUIRED", targetBranch: "", observedHeadOid: "",
      observedTreeOid: "", reasonCode: "", explanation: "" },
    targetVerification: { status: "NOT_REQUIRED", attemptId: "", verifierSpecRef: "", originalCommandDigest: "",
      targetTreeOid: "", expectedWorkspaceDigest: "", observedWorkspaceDigest: "", evidenceRef: "",
      reasonCode: "", explanation: "" },
    deliveryComplete,
  } as const;
}

function managedDeliveryTarget() {
  return {
    ...localDeliveryTarget(false),
    targetHandoff: { kind: "MANAGED", status: "NOT_STARTED", targetBranch: "main", observedHeadOid: "",
      observedTreeOid: "", reasonCode: "", explanation: "" },
    targetVerification: { ...localDeliveryTarget(false).targetVerification, status: "NOT_STARTED" },
  } as const;
}
