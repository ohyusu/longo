import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import type { PromptDraft } from "@ohyusu/longo-app-client/prompt";
import { freshTaskContinuationSession } from "@/product/task/context-handoff";
import {
  verificationProductStatusLabel,
  verificationRelationLabel,
} from "@/projection/verification-presentation";

const MAX_BRIEF_ITEMS = 8;
const MAX_CHANGED_PATHS = 20;

/** Builds a bounded, editable handoff only from Java-projected Product facts. */
export function createContextHandoffDraft(
  projection: ProjectionSnapshot,
  locale: "zh-CN" | "en-US",
): PromptDraft | undefined {
  const selected = freshTaskContinuationSession(projection);
  if (selected === undefined) return undefined;
  const zh = locale === "zh-CN";
  const objective = bounded(projection.taskBrief.objective || selected.title, 2_000);
  const criteria = projection.taskBrief.successCriteria.slice(0, MAX_BRIEF_ITEMS)
    .map((item) => bounded(item.text, 500));
  const constraints = projection.taskBrief.constraints.slice(0, MAX_BRIEF_ITEMS)
    .map((item) => bounded(item.text, 500));
  const omittedCriteria = Math.max(0, projection.taskBrief.successCriteria.length - criteria.length);
  const omittedConstraints = Math.max(0, projection.taskBrief.constraints.length - constraints.length);
  const paths = projection.changes.slice(0, MAX_CHANGED_PATHS).map((change) => change.path);
  const omittedPaths = Math.max(0, projection.changes.length - paths.length);
  const lines = zh ? [
    "在新的上下文中继续下面的任务。这是一份可编辑的交接草稿。", "", `目标：${objective}`,
    ...section("验收条件：", criteria, omittedLine(omittedCriteria, "项", true)),
    ...section("约束：", constraints, omittedLine(omittedConstraints, "项", true)),
    ...section("当前工作区改动：", paths, omittedLine(omittedPaths, "个文件", true)),
    ...verificationLines(projection, locale), "",
    "开始修改前请重新检查当前工作区。不要假定先前的工具调用、检查或外部操作仍然有效；保留已有改动，并以当前项目状态为准。",
  ] : [
    "Continue the task below in a fresh context. This is an editable handoff draft.", "", `Objective: ${objective}`,
    ...section("Success criteria:", criteria, omittedLine(omittedCriteria, "criteria", false)),
    ...section("Constraints:", constraints, omittedLine(omittedConstraints, "constraints", false)),
    ...section("Current workspace changes:", paths, omittedLine(omittedPaths, "files", false)),
    ...verificationLines(projection, locale), "",
    "Inspect the current workspace before editing. Do not assume earlier tool calls, checks, or external side effects still hold; preserve existing changes and rely on current evidence.",
  ];
  return {
    version: 1,
    parts: [{ type: "text", text: lines.join("\n") }],
    attachments: [],
    metadata: {},
  };
}

function section(label: string, items: readonly string[], omitted: string): string[] {
  if (items.length === 0 && omitted.length === 0) return [];
  return ["", label, ...items.map((item) => `- ${item}`),
    ...(omitted.length > 0 ? [`- … ${omitted}`] : [])];
}

function omittedLine(count: number, noun: string, zh: boolean): string {
  if (count === 0) return "";
  return zh ? `另有 ${count} ${noun}未列出` : `${count} more ${noun} not shown`;
}

function verificationLines(
  projection: ProjectionSnapshot,
  locale: "zh-CN" | "en-US",
): string[] {
  const value = projection.verification;
  if (value.status === "idle" && value.summary.trim().length === 0) return [];
  const summary = bounded(value.summary, 1_000);
  const relation = !value.required && value.attempts.length > 0
    ? locale === "zh-CN" ? "未改文件" : "No file changes"
    : verificationRelationLabel(value.relation, locale);
  return ["", `${locale === "zh-CN" ? "最近检查：" : "Latest checks: "}${verificationProductStatusLabel(value, locale)} · ${relation}`,
    ...(summary.length === 0 ? [] : [`- ${summary}`])];
}

function bounded(value: string, maximum: number): string {
  const normalized = value.trim();
  return normalized.length <= maximum ? normalized : `${normalized.slice(0, maximum - 1)}…`;
}
