import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";

export type ReviewDomain = "changes" | "files" | "verification" | "evidence";

export function reviewDomain(tab: string): ReviewDomain {
  if (tab === "files") return "files";
  if (tab === "verification") return "verification";
  if (tab === "evidence" || tab === "output") return "evidence";
  return "changes";
}

export function evidenceTab(tab: string): "evidence" | "output" {
  return tab === "output" ? "output" : "evidence";
}

export function defaultTabForDomain(domain: string): ReviewDomain {
  if (domain === "files") return "files";
  if (domain === "verification") return "verification";
  if (domain === "evidence") return "evidence";
  return "changes";
}

export function verificationTabTone(
  status: ProjectionSnapshot["verification"]["status"],
): "positive" | "warning" | "danger" | undefined {
  if (status === "idle" || status === "unverified") return undefined;
  if (status === "passed") return "positive";
  if (status === "failed") return "danger";
  return "warning";
}
