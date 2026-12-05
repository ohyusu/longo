import type { TerminalDeliveryEvidenceSeed } from "@ohyusu/longo-app-client/delivery-evidence";
import type {
  ArtifactRef,
  TimelineRow,
} from "@ohyusu/longo-app-client/projection";

/** Projects bounded Java terminal evidence without assigning browser authority. */
export function projectTerminalArtifacts(
  delivery: TerminalDeliveryEvidenceSeed | undefined,
): readonly ArtifactRef[] {
  return delivery?.artifacts
    .filter((artifact) => artifact.stream !== "diff")
    .map((artifact, index) => ({
      uri: artifact.uri,
      label: `${artifact.stream ?? "output"} ${index + 1}`,
      labelCopy: {
        key: artifact.stream === "stdout"
          ? "artifact.stdoutIndexed"
          : "artifact.stderrIndexed",
        variables: { index: index + 1 },
      },
      mediaType: "text/plain; charset=utf-8",
      bytes: artifact.sizeBytes,
      digest: artifact.digest,
      stream: artifact.stream,
      ...(artifact.toolCallId.length === 0 ? {} : { toolCallId: artifact.toolCallId }),
      truncated: artifact.truncated,
    })) ?? [];
}

/** Retains output on the exact Timeline operation across later Run settlement. */
export function bindTerminalArtifacts(
  rows: readonly TimelineRow[],
  runId: string,
  artifacts: readonly ArtifactRef[],
): readonly TimelineRow[] {
  const byToolCall = new Map<string, ArtifactRef[]>();
  for (const artifact of artifacts) {
    if (artifact.toolCallId === undefined) continue;
    const current = byToolCall.get(artifact.toolCallId) ?? [];
    current.push(artifact);
    byToolCall.set(artifact.toolCallId, current);
  }
  if (byToolCall.size === 0) return rows;
  let changed = false;
  const bound = rows.map((row) => {
    if (row.runId !== runId) return row;
    if (row.kind === "work-group") {
      let operationsChanged = false;
      const operations = row.operations.map((operation) => {
        const exact = byToolCall.get(operation.id);
        if (exact === undefined) return operation;
        operationsChanged = true;
        return {
          ...operation,
          artifactRefs: mergeArtifactRefs(operation.artifactRefs, exact),
        };
      });
      if (!operationsChanged) return row;
      changed = true;
      return { ...row, operations };
    }
    if (row.kind !== "approval") return row;
    const exact = byToolCall.get(row.toolCallId);
    if (exact === undefined) return row;
    changed = true;
    return {
      ...row,
      artifactRefs: mergeArtifactRefs(row.artifactRefs ?? [], exact),
    };
  });
  return changed ? bound : rows;
}

function mergeArtifactRefs(
  current: readonly ArtifactRef[],
  additions: readonly ArtifactRef[],
): readonly ArtifactRef[] {
  const merged = new Map(current.map((artifact) => [artifact.uri, artifact]));
  for (const artifact of additions) merged.set(artifact.uri, artifact);
  return [...merged.values()];
}
