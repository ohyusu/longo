import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import {
  createChangesReadyFixture,
  createDeliveryReadyFixture,
} from "./workbench-fixture";

/**
 * A deterministic upper-shape review fixture. It mirrors Java's bounded
 * authoritative patch evidence: many changed-file facts, but only the active
 * file carries a near-boundary patch for renderer stress.
 */
export function createLargeReviewFixture(fileCount = 2_048): ProjectionSnapshot {
  const base = createChangesReadyFixture();
  const activePatch = createLargeUnifiedPatch("src/review/module-0000/File0000.java", 4_000);
  const changes = Array.from({ length: fileCount }, (_, index) => {
    const directory = String(Math.floor(index / 100)).padStart(4, "0");
    const file = String(index).padStart(4, "0");
    const path = `src/review/module-${directory}/File${file}.java`;
    const patch = index === 0
      ? activePatch
      : `diff --git a/${path} b/${path}\n--- a/${path}\n+++ b/${path}\n@@ -1 +1 @@\n-final int value = ${index};\n+final int value = ${index + 1};\n`;
    return {
      path,
      runId: "run-large-review",
      additions: index === 0 ? 4_000 : 1,
      deletions: index === 0 ? 4_000 : 1,
      digest: index.toString(16).padStart(64, "0"),
      patchDigest: (index + fileCount).toString(16).padStart(64, "0"),
      patch,
      patchAvailable: true,
      lineCountsKnown: true,
    };
  });
  return {
    ...base,
    revision: base.revision + 1,
    changes,
    committedRows: base.committedRows.map((row) => row.kind === "change"
      ? {
          ...row,
          runId: "run-large-review",
          changeSetId: "run-large-review",
          files: fileCount,
          additions: 4_000 + fileCount - 1,
          deletions: 4_000 + fileCount - 1,
          paths: changes.map((change) => change.path),
        }
      : row),
  };
}

/** A multi-megabyte command result represented only by ArtifactRef metadata. */
export function createHugeOutputFixture(): ProjectionSnapshot {
  const base = createDeliveryReadyFixture();
  const artifact = {
    uri: `artifact://${"f".repeat(32)}`,
    label: "完整构建输出",
    mediaType: "text/plain; charset=utf-8",
    bytes: 32 * 1_024 * 1_024,
    digest: "a".repeat(64),
    stream: "stdout" as const,
    toolCallId: "tool-check-2",
    truncated: false,
  };
  return {
    ...base,
    revision: base.revision + 1,
    runArtifacts: {
      runId: "run-1",
      artifacts: [artifact],
    },
    verification: {
      ...base.verification,
      artifacts: [artifact],
    },
  };
}

function createLargeUnifiedPatch(path: string, changedLines: number): string {
  const before = Array.from(
    { length: changedLines },
    (_, index) => `-final int value_${String(index).padStart(4, "0")} = ${index};`,
  );
  const after = Array.from(
    { length: changedLines },
    (_, index) => `+final int value_${String(index).padStart(4, "0")} = ${index + 1};`,
  );
  return [
    `diff --git a/${path} b/${path}`,
    `--- a/${path}`,
    `+++ b/${path}`,
    `@@ -1,${changedLines} +1,${changedLines} @@`,
    ...before,
    ...after,
    "",
  ].join("\n");
}
