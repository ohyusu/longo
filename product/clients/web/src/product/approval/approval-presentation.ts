import type { ApprovalRow } from "@ohyusu/longo-app-client/projection";
import { projectionCopy, type ProductI18n } from "@/product/i18n/product-i18n";

const generatedApprovalReasons = new Map<string, Parameters<ProductI18n["t"]>[0]>([
  ["Denied in Longo Code", "approval.reason.denied"],
  ["Denied by the user in Longo Code", "approval.reason.denied"],
  ["用户在 Longo Code 中拒绝了此操作", "approval.reason.denied"],
  ["Approved once in Longo Code", "approval.reason.once"],
  ["Allowed once by the user in Longo Code", "approval.reason.once"],
  ["用户在 Longo Code 中仅允许本次操作", "approval.reason.once"],
  ["Approved for this Runtime Session in Longo Code", "approval.reason.session"],
  ["Allowed for this Runtime Session by the user in Longo Code", "approval.reason.session"],
  ["Allowed for the current session by the user in Longo Code", "approval.reason.session"],
  ["用户在 Longo Code 中允许本会话复用此授权", "approval.reason.session"],
  ["Approved for this canonical workspace in Longo Code", "approval.reason.project"],
  ["Allowed for this workspace by the user in Longo Code", "approval.reason.project"],
  ["用户在 Longo Code 中允许此工作区复用授权", "approval.reason.project"],
]);

export function approvalRequestTitle(row: ApprovalRow, i18n: ProductI18n): string {
  const action = row.presentation?.kind === "run-command" || row.toolName === "run_command"
    ? "runCommand"
    : row.presentation?.kind === "apply-patch" || row.toolName === "edit_file"
      || row.toolName === "write_file" || row.toolName === "apply_patch"
      ? "applyPatch"
      : "generic";
  return projectionCopy(
    i18n,
    row.titleCopy,
    i18n.t(`approval.request.${action}`),
  );
}

export function approvalSummary(row: ApprovalRow, i18n: ProductI18n): string {
  let summary: string;
  if (row.summaryCopy?.key === "approval.summary.fingerprint") {
    summary = i18n.t(row.toolName === "run_command"
      ? "approval.summary.commandRetained"
      : "approval.summary.operationRetained");
  } else if (row.presentation?.kind === "apply-patch") {
    summary = i18n.t("approval.summary.files", {
      count: row.presentation.affectedFiles,
    });
  } else if (row.presentation?.kind === "generic") {
    summary = i18n.t("approval.summary.generic", {
      bytes: i18n.t("unit.bytes", { count: row.presentation.argumentsBytes }),
    });
  } else {
    summary = projectionCopy(i18n, row.summaryCopy, row.summary);
  }
  return isRunCommand(row) ? boundedCommandPreview(summary) : summary;
}

export function approvalSummaryIsTruncated(row: ApprovalRow, i18n: ProductI18n): boolean {
  if (!isRunCommand(row)) return false;
  const summary = projectionCopy(i18n, row.summaryCopy, row.summary);
  return [...summary].length > MAX_COMMAND_PREVIEW_CHARACTERS;
}

const MAX_COMMAND_PREVIEW_CHARACTERS = 180;

function isRunCommand(row: ApprovalRow): boolean {
  return row.presentation?.kind === "run-command" || row.toolName === "run_command";
}

function boundedCommandPreview(summary: string): string {
  const characters = [...summary];
  if (characters.length <= MAX_COMMAND_PREVIEW_CHARACTERS) return summary;
  return `${characters.slice(0, MAX_COMMAND_PREVIEW_CHARACTERS).join("").trimEnd()}…`;
}

export function approvalCautions(row: ApprovalRow, i18n: ProductI18n): readonly string[] {
  if (row.presentation?.kind !== "apply-patch") return row.cautions;
  return Object.freeze([
    ...(row.presentation.hiddenFiles > 0
      ? [i18n.t("approval.caution.hiddenFiles", { count: row.presentation.hiddenFiles })]
      : []),
    ...(row.presentation.testFiles > 0
      ? [i18n.t("approval.caution.testFiles", { count: row.presentation.testFiles })]
      : []),
  ]);
}

/** Turns projection-safe execution targets into product language without losing exact details. */
export function approvalTargetLabel(row: ApprovalRow, target: string, i18n: ProductI18n): string {
  if (row.presentation?.kind !== "run-command" && row.toolName !== "run_command") return target;
  if (!target.startsWith("cwd: ")) return target;
  const path = target.slice(5);
  return path === "."
    ? i18n.t("approval.target.projectRoot")
    : i18n.t("approval.target.workingDirectory", { path });
}

/** Localizes product-generated receipt reasons while preserving exact human feedback. */
export function approvalDecisionReason(reason: string, i18n: ProductI18n): string {
  const copyKey = generatedApprovalReasons.get(reason);
  return copyKey === undefined ? reason : i18n.t(copyKey);
}
