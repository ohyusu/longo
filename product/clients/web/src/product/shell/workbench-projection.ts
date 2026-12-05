import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import type { NativeAttentionEvent } from "@/product/notifications/native-attention";
import type { createProductI18n } from "@/product/i18n/product-i18n";
import { isWorkspaceChangeOutcome, taskCompletionReadiness } from "@/product/review/task-completion-readiness";
import type { ProjectTaskSearchView } from "@/projection/app-projection-controller";

type TaskConcurrencyView = Pick<
  ProjectionSnapshot["sessions"][number],
  "id" | "phase" | "executionEnvironment"
>;

type ActiveTaskPhase = "running" | "cancelling" | "waiting-for-approval" | "waiting-for-question";

function isActiveTask<T extends TaskConcurrencyView>(task: T): task is T & { readonly phase: ActiveTaskPhase } {
  return task.phase === "running" || task.phase === "cancelling"
    || task.phase === "waiting-for-approval" || task.phase === "waiting-for-question";
}

export function workbenchTaskConcurrency<T extends TaskConcurrencyView>(
  sessions: readonly T[],
  selectedSessionId: string,
  targetEnvironment: "local" | "worktree",
  maxActiveRuns: number,
) {
  const activeTasks = sessions.filter(isActiveTask);
  const selectedActiveTask = activeTasks.find((task) => task.id === selectedSessionId);
  const backgroundTasks = activeTasks.filter((task) => task.id !== selectedSessionId);
  const backgroundTask = backgroundTasks.find((task) => task.phase === "waiting-for-approval")
    ?? backgroundTasks.find((task) => task.phase === "waiting-for-question")
    ?? backgroundTasks[0];
  const backgroundTaskBlocksSubmission = backgroundTasks.length > 0
    && selectedActiveTask === undefined
    && (activeTasks.length >= maxActiveRuns
      || (targetEnvironment === "local"
        && backgroundTasks.some((task) => task.executionEnvironment === "local")));
  return { activeTasks, selectedActiveTask, backgroundTask, backgroundTaskBlocksSubmission };
}

/**
 * Whether another task must own the Composer exclusively. The browser may
 * expose concurrency only inside the Java-advertised Run bound and only when
 * the target does not share the local checkout with an active task.
 */
export function backgroundTaskSubmissionBlocked(
  sessions: readonly TaskConcurrencyView[],
  selectedSessionId: string,
  targetEnvironment: "local" | "worktree",
  maxActiveRuns: number,
): boolean {
  return workbenchTaskConcurrency(
    sessions, selectedSessionId, targetEnvironment, maxActiveRuns,
  ).backgroundTaskBlocksSubmission;
}

export function taskRepositoryName(repository: string): string {
  const segments = repository.split(/[\\/]/u).filter(Boolean);
  return segments.at(-1) ?? repository;
}

export function preferredReviewTab(
  projection: ProjectionSnapshot,
): "changes" | "verification" | "evidence" {
  const selected = projection.sessions.find((session) => session.id === projection.selectedSessionId);
  const retainedChangeBoundary = projection.committedRows.some((row) =>
    row.kind === "change"
      && row.sessionId === projection.selectedSessionId
      && row.files > 0);
  if (projection.changes.length > 0 || retainedChangeBoundary
    || isWorkspaceChangeOutcome(selected?.taskOutcome)) return "changes";
  if (projection.committedRows.some((row) => row.kind === "unknown" || row.kind === "recovery")) {
    return "evidence";
  }
  if (projection.verification.attempts.length > 0
    || (projection.verification.status !== "idle"
      && projection.verification.status !== "unverified")) return "verification";
  return "evidence";
}

export function currentTaskAttention(
  readiness: ReturnType<typeof taskCompletionReadiness>,
): "needs-checks" | "checks-failed" | undefined {
  if (readiness === "blocked") return "checks-failed";
  return undefined;
}

export function recentCommandCenterTasks(
  projection: ProjectionSnapshot,
): readonly ProjectTaskSearchView[] {
  const tasks = new Map<string, ProjectTaskSearchView>();
  const currentPath = projection.productHost.workspacePath;
  const currentName = projection.productHost.workspaceName;
  for (const session of projection.sessions) {
    tasks.set(`${currentPath}\u0000${session.id}`, {
      workspacePath: currentPath,
      projectName: currentName,
      current: true,
      session,
    });
  }
  for (const project of projection.projects) {
    for (const session of project.sessions) {
      const key = `${project.workspacePath}\u0000${session.id}`;
      if (tasks.has(key)) continue;
      tasks.set(key, {
        workspacePath: project.workspacePath,
        projectName: project.name,
        current: project.workspacePath === currentPath,
        session,
      });
    }
  }
  return [...tasks.values()]
    .sort((left, right) => timestamp(right.session.updatedAt) - timestamp(left.session.updatedAt))
    .slice(0, 10);
}

function timestamp(value: string): number {
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) ? parsed : 0;
}

export function nativeAttentionCopy(
  event: NativeAttentionEvent,
  i18n: ReturnType<typeof createProductI18n>,
): { readonly title: string; readonly body: string } {
  switch (event.kind) {
    case "approval": return {
      title: i18n.t("notification.native.approval.title"),
      body: i18n.t("notification.native.approval.body", { count: event.count }),
    };
    case "question": return {
      title: i18n.t("notification.native.question.title"),
      body: i18n.t("notification.native.question.body", { count: event.count }),
    };
    case "unknown": return {
      title: i18n.t("notification.native.unknown.title"),
      body: i18n.t("notification.native.unknown.body", { count: event.count }),
    };
    case "failed": return {
      title: i18n.t("notification.native.failed.title"),
      body: i18n.t("notification.native.failed.body", { count: event.count }),
    };
    case "partial": return {
      title: i18n.t("notification.native.partial.title"),
      body: i18n.t("notification.native.partial.body", { count: event.count }),
    };
    case "completed": return {
      title: i18n.t("notification.native.completed.title"),
      body: i18n.t("notification.native.completed.body", { count: event.count }),
    };
  }
}
