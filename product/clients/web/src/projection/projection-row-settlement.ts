import type {
  OperationPresentation,
  TimelineRow,
} from "@ohyusu/longo-app-client/projection";

/**
 * Settle the exact Tool occurrence as soon as its authoritative UNKNOWN event
 * arrives. The later Run terminal may enrich evidence, but must not be needed
 * to stop a spinner or an approval execution state.
 */
export function settleToolCallUnknown(
  rows: readonly TimelineRow[],
  runId: string,
  toolCallId: string,
  approvalId?: string,
): readonly TimelineRow[] {
  return rows.map((row) => {
    if (row.runId !== runId) return row;
    if (approvalId !== undefined && row.kind === "approval" && row.approvalId === approvalId) {
      return { ...row, executionStatus: "unknown" as const };
    }
    if (toolCallId.length === 0 || row.kind !== "work-group") return row;
    let matched = false;
    const operations = row.operations.map((operation) => {
      if (operation.id !== toolCallId) return operation;
      matched = true;
      return settleOperationUnknown(operation);
    });
    if (!matched) return row;
    return {
      ...row,
      status: operations.some((operation) => operation.status === "active")
        ? ("active" as const)
        : ("complete" as const),
      operations,
    };
  });
}

/**
 * A terminal Run cannot leave transient work controls or spinners behind.
 * Tool execution that was already observed is conservatively UNKNOWN; work
 * that was still waiting for approval or an answer is known not to have run.
 */
export function settleTransientRows(
  rows: readonly TimelineRow[],
  runId: string,
  terminalStatus: string,
): readonly TimelineRow[] {
  const cancelled = terminalStatus === "CANCELLED";
  return rows.map((row) => {
    if (row.runId !== runId) return row;
    switch (row.kind) {
      case "work-group":
        if (row.status !== "active") return row;
        return {
          ...row,
          status: "complete" as const,
          operations: row.operations.map((operation) =>
            operation.status === "active"
              ? settleOperationUnknown(operation)
              : operation,
          ),
        };
      case "approval":
        if (row.status === "pending") {
          return {
            ...row,
            status: cancelled ? ("cancelled" as const) : ("expired" as const),
            executionStatus: "not-run" as const,
          };
        }
        if (row.executionStatus === "waiting") {
          return { ...row, executionStatus: "not-run" as const };
        }
        if (row.executionStatus === "running") {
          return { ...row, executionStatus: "unknown" as const };
        }
        return row;
      case "question":
        return row.status === "pending"
          ? {
              ...row,
              status: cancelled ? ("cancelled" as const) : ("expired" as const),
            }
          : row;
      case "change":
        return row.status === "active"
          ? { ...row, status: "unknown" as const }
          : row;
      case "command":
        return row.status === "running"
          ? {
              ...row,
              status: "unknown" as const,
              ...(row.summaryCopy?.key === "timeline.operation.active"
                ? {
                    summary: "",
                    summaryCopy: { key: "timeline.status.unknown" },
                  }
                : {}),
            }
          : row;
      case "verification":
        return row.status === "running"
          ? { ...row, status: "partial" as const }
          : row;
      default:
        return row;
    }
  });
}

function settleOperationUnknown(
  operation: OperationPresentation,
): OperationPresentation {
  return {
    ...operation,
    status: "unknown",
    ...(operation.summaryCopy?.key === "timeline.operation.active"
      ? {
          summary: "",
          summaryCopy: { key: "timeline.status.unknown" },
        }
      : {}),
  };
}
