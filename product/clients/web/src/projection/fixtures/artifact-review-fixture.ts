import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { createDeliveryReadyFixture } from "./workbench-fixture";

/** A distinct ready-for-review task used to prove task-local projection switching. */
export function createArtifactReviewFixture(): ProjectionSnapshot {
  const base = createDeliveryReadyFixture();
  const viewerPath = "product/clients/typescript/src/artifact-viewer.ts";
  const cachePath = "product/clients/web/src/product/review/artifact-page-cache.ts";
  return {
    ...base,
    taskBrief: {
      sessionId: base.selectedSessionId,
      revision: 2,
      objective: "审查 Artifact 分页边界，确认大输出只按需进入 Renderer。",
      successCriteria: [
        criterion("artifact-page", "32 MiB 输出始终通过 ArtifactRef 分页读取"),
        criterion("artifact-review", "审查界面保持有界 DOM 与稳定滚动"),
      ],
      constraints: [],
      updatedAt: "2026-08-15T06:40:00Z",
    },
    committedRows: base.committedRows.map((row) => {
      switch (row.kind) {
        case "user-prompt":
          return { ...row, text: "审查 Artifact 分页边界，并验证大输出不会整体进入 Renderer。" };
        case "assistant":
          return row.phase === "commentary"
            ? { ...row, markdown: "我会核对 `ArtifactRef` 的分页路径、缓存边界和大输出浏览器测试。" }
            : { ...row, markdown: "Artifact 分页边界已收紧；后续检查覆盖了当前改动，可以开始审查。" };
        case "work-group": {
          const { labelCopy: _groupLabelCopy, ...group } = row;
          return {
            ...group,
            label: "核对 Artifact 分页链路",
            operations: row.operations.map((operation, index) => {
              const { labelCopy: _operationLabelCopy, ...presentation } = operation;
              return index === 0
                ? { ...presentation, label: "读取 artifact-viewer.ts", primaryPath: viewerPath }
                : index === 1
                  ? { ...presentation, label: "搜索 ArtifactRef 分页入口", primaryPath: "" }
                  : { ...presentation, label: "读取 artifact-page-cache.ts", primaryPath: cachePath };
            }),
          };
        }
        case "change":
          return {
            ...row,
            additions: 8,
            deletions: 2,
            paths: [viewerPath, cachePath],
          };
        case "command":
          return {
            ...row,
            command: "bun test artifact-viewer artifact-page-cache",
            summary: "24 passed · 1 failed",
            summaryCopy: {
              key: "timeline.fact.tests",
              variables: { passed: 24, failed: 1 },
            },
          };
        case "verification":
          return {
            ...row,
            summary: "Artifact 分页与大输出浏览器检查已通过，可以审查和交付。",
          };
        default:
          return row;
      }
    }),
    changes: [
      {
        ...base.changes[0]!,
        path: viewerPath,
        additions: 4,
        deletions: 1,
        patch: `diff --git a/${viewerPath} b/${viewerPath}\n--- a/${viewerPath}\n+++ b/${viewerPath}\n@@ -41,1 +41,4 @@ export class ArtifactViewer {\n-  return readAll(reference);\n+  return readPage(reference, {\n+    offset: cursor,\n+    limit: PAGE_BYTES,\n+  });\n`,
      },
      {
        ...base.changes[1]!,
        path: cachePath,
        additions: 4,
        deletions: 1,
        patch: `diff --git a/${cachePath} b/${cachePath}\n--- a/${cachePath}\n+++ b/${cachePath}\n@@ -27,1 +27,4 @@ export function retainArtifactPage(page) {\n-  pages.set(page.uri, page);\n+  pages.set(page.cacheKey, page);\n+  while (pages.size > MAX_RETAINED_PAGES) {\n+    pages.delete(pages.keys().next().value);\n+  }\n`,
      },
    ],
    verification: {
      ...base.verification,
      summary: "Artifact 分页、缓存上限与大输出浏览器检查均已通过",
      authoritativeSummary: "Artifact paging, cache bounds, and large-output browser checks passed",
      attempts: base.verification.attempts.map((attempt) => ({
        ...attempt,
        command: "bun test artifact-viewer artifact-page-cache",
      })),
    },
  };
}

function criterion(
  id: string,
  text: string,
): ProjectionSnapshot["taskBrief"]["successCriteria"][number] {
  return {
    id,
    text,
    evidenceBinding: "CURRENT_VERIFICATION",
    evidenceStatus: "VERIFIED",
    evidenceReasonCode: "code.completed",
    evidenceRunId: "run-1",
    evidenceOccurredAt: "2026-08-15T08:14:00Z",
    evidenceCommandDigest: "f".repeat(64),
    evidenceWorkspaceDigest: "e".repeat(64),
  };
}
