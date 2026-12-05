import type { ApprovalScope } from "@ohyusu/longo-app-client/client";
import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { useCallback, useEffect, useRef, useState } from "react";
import type { WorkbenchActions } from "./workbench-actions";

interface Receipt<T> {
  readonly scope: string;
  readonly value: T;
}

/** UI request lifetime only. Java projection decides whether an interaction is still pending. */
function usePendingReceipt<T>(scope: string, applicable: (value: T) => boolean) {
  const [receipt, setReceipt] = useState<Receipt<T>>();
  const current = useRef<Receipt<T> | undefined>(undefined);
  const context = useRef({ scope, applicable });
  context.current = { scope, applicable };
  const visible = receipt?.scope === scope && applicable(receipt.value) ? receipt : undefined;
  useEffect(() => {
    if (receipt !== undefined && visible === undefined) {
      if (current.current === receipt) current.current = undefined;
      setReceipt((previous) => previous === receipt ? undefined : previous);
    }
  }, [receipt, visible]);
  useEffect(() => () => { current.current = undefined; }, []);

  const execute = useCallback(async (value: T, action: () => Promise<boolean>) => {
    const { scope: owner, applicable: stillApplicable } = context.current;
    const previous = current.current;
    if (previous?.scope === owner && stillApplicable(previous.value)) return false;
    const pending = { scope: owner, value };
    current.current = pending;
    setReceipt(pending);
    let accepted = false;
    try {
      accepted = await action();
    } catch {
      // The action owner reports errors. A transport failure only releases this exact UI receipt.
    }
    if (!accepted && current.current === pending) {
      current.current = undefined;
      setReceipt((previousReceipt) => previousReceipt === pending ? undefined : previousReceipt);
    }
    return accepted;
  }, []);
  return { pending: visible?.value, execute };
}

export function useWorkbenchInteractions(
  projection: ProjectionSnapshot,
  actions: Pick<WorkbenchActions, "approve" | "deny" | "answerQuestion" | "cancelRun">,
  reconcileComposer: (rowId: string) => Promise<boolean>,
) {
  const session = projection.selectedSessionId;
  const approval = usePendingReceipt<{ readonly approvalId: string; readonly action: "deny" | ApprovalScope }>(
    session, (value) => projection.pendingApprovals.some((row) => row.approvalId === value.approvalId),
  );
  const question = usePendingReceipt<string>(session,
    (id) => projection.pendingQuestions.some((row) => row.interactionId === id));
  const recovery = usePendingReceipt<string>(session, () =>
    !["running", "cancelling", "waiting-for-approval", "waiting-for-question"].includes(projection.phase)
    && projection.committedRows.some((row) => row.kind === "recovery" && row.status === "available"
      || row.kind === "unknown" && row.reconcileAvailable));
  const cancellation = usePendingReceipt<boolean>(JSON.stringify([session, projection.usage.runId]), () =>
    ["running", "waiting-for-approval", "waiting-for-question"].includes(projection.phase));

  const approve = useCallback((approvalId: string, scope: ApprovalScope, reason: string) =>
    approval.execute({ approvalId, action: scope }, () => actions.approve(approvalId, scope, reason)),
  [actions, approval.execute]);
  const deny = useCallback((approvalId: string, reason: string) =>
    approval.execute({ approvalId, action: "deny" }, () => actions.deny(approvalId, reason)),
  [actions, approval.execute]);
  const answerQuestion = useCallback(async (interactionId: string, answer: string) => {
    await question.execute(interactionId, () => actions.answerQuestion(interactionId, answer));
  }, [actions, question.execute]);
  const reconcile = useCallback((rowId: string) =>
    recovery.execute(rowId, () => reconcileComposer(rowId)), [reconcileComposer, recovery.execute]);
  const cancelRun = useCallback(() => cancellation.execute(true, () => actions.cancelRun()),
    [actions, cancellation.execute]);

  return {
    approve, deny, answerQuestion, reconcile, cancelRun,
    approvalDecision: approval.pending,
    submittingQuestionId: question.pending ?? "",
    reconcilingRowId: recovery.pending ?? "",
    cancelPending: cancellation.pending ?? false,
  };
}
