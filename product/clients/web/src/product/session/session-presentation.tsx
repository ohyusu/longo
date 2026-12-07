import type { SessionView } from "@ohyusu/longo-app-client/projection";
import {
  CircleAlert,
  CircleCheck,
  CircleHelp,
  CircleStop,
  CircleX,
  History,
  ListChecks,
  LoaderCircle,
  ShieldAlert,
} from "lucide-react";
import type { ProductI18n } from "@/product/i18n/product-i18n";
import { cx } from "@/foundation/ui/cx";

interface ProjectIdentity {
  readonly path: string;
  readonly name: string;
}

/**
 * Project names are directory basenames and are therefore not unique. Match
 * mainstream IDE recent-project lists by adding only the shortest parent-path
 * suffix needed to distinguish equal visible names.
 */
export function projectLocationQualifiers(projects: readonly ProjectIdentity[]): ReadonlyMap<string, string> {
  const groups = new Map<string, ProjectIdentity[]>();
  for (const project of projects) {
    const key = project.name.normalize("NFKC").toLocaleLowerCase();
    const group = groups.get(key) ?? [];
    if (!group.some((candidate) => workspacePathKey(candidate.path) === workspacePathKey(project.path))) group.push(project);
    groups.set(key, group);
  }
  const qualifiers = new Map<string, string>();
  for (const group of groups.values()) {
    if (group.length < 2) continue;
    for (const project of group) {
      const parents = parentSegments(project.path);
      let depth = 1;
      for (; depth < parents.length; depth += 1) {
        const suffix = parentSuffix(parents, depth);
        if (group.every((other) => workspacePathKey(other.path) === workspacePathKey(project.path)
          || parentSuffix(parentSegments(other.path), depth) !== suffix)) break;
      }
      const suffix = parentSuffix(parents, depth);
      qualifiers.set(workspacePathKey(project.path), depth < parents.length ? `…/${suffix}` : suffix || project.path);
    }
  }
  return qualifiers;
}

/** Stable lexical identity for workspace paths received from different Hosts. */
export function workspacePathKey(path: string): string {
  const slashified = path.startsWith("/") ? path : path.replaceAll("\\", "/");
  const absolute = slashified.startsWith("/");
  const drive = slashified.match(/^[A-Za-z]:\//u)?.[0] ?? "";
  const prefix = absolute ? "/" : drive;
  const body = drive.length > 0 ? slashified.slice(drive.length) : (absolute ? slashified.slice(1) : slashified);
  const segments: string[] = [];
  for (const segment of body.split("/")) {
    if (segment.length === 0 || segment === ".") continue;
    if (segment === "..") {
      if (segments.length > 0 && segments.at(-1) !== "..") segments.pop();
      else if (!absolute) segments.push(segment);
      continue;
    }
    segments.push(segment);
  }
  const normalized = `${prefix}${segments.join("/")}`;
  if (normalized.length <= 1) return normalized;
  return normalized.replace(/\/+$/u, "");
}

/** Localizes the synthetic location used for an isolated task checkout. */
export function sessionBranchLabel(i18n: ProductI18n, session: SessionView): string {
  if (session.executionEnvironment !== "worktree") return session.branch;
  const environment = i18n.t("environment.worktree");
  return session.branch.length === 0 || session.branch.toLocaleLowerCase() === "worktree"
    ? environment
    : `${environment} · ${session.branch}`;
}

function parentSegments(path: string): readonly string[] {
  const segments = workspacePathKey(path).split("/").filter((segment) => segment.length > 0);
  return segments.slice(0, -1);
}

function parentSuffix(segments: readonly string[], depth: number): string {
  return segments.slice(-Math.max(1, depth)).join("/");
}

/** One product language for task state, shared by current and inactive projects. */
export function sessionStatusLabel(
  t: ProductI18n["t"],
  session: SessionView,
  attention?: CurrentTaskAttention,
): string {
  const { phase, continuation } = session;
  // A new active turn is newer than the retained outcome of the previous
  // terminal turn. Navigation must never keep saying "checks failed" or
  // "needs verification" while this exact task is visibly running or waiting
  // for the user.
  if (phase === "running") return t("session.phase.running");
  if (phase === "waiting-for-approval") return t("session.phase.approval");
  if (phase === "waiting-for-question") return t("session.phase.question");
  if (phase === "cancelling") return t("session.phase.cancelling");
  if (attention === "checks-failed") return t("session.attention.checksFailed");
  if (attention === "needs-checks") return t("session.attention.needsChecks");
  if (session.taskOutcome === "changes-verification-failed") return t("session.outcome.changesVerificationFailed");
  if (session.taskOutcome === "changes-need-verification") return t("session.outcome.changesNeedVerification");
  if (session.taskOutcome === "cancelled") return t("session.outcome.cancelled");
  if (!isTransientSessionPhase(phase)) {
    // UNKNOWN is a materially different user decision from an ordinary
    // interrupted run: an effect may have happened and must be reconciled.
    // Keep that distinction visible in navigation instead of flattening both
    // states into the generic recovery admission label.
    if (phase === "unknown") return t("session.phase.unknown");
    if (continuation === "RECOVERY_REQUIRED") return t("session.recoveryRequired");
    if (continuation === "RECOVERY") return t("session.recovery");
  }
  switch (phase) {
    case "answered": return t("session.outcome.answered");
    case "completed":
      if (session.taskOutcome === "answered") return t("session.outcome.answered");
      if (session.taskOutcome === "changes-ready") return t("session.outcome.changesReady");
      if (session.taskOutcome === "delivered") return t("session.outcome.delivered");
      if (session.taskOutcome === "reverted") return t("session.outcome.reverted");
      return t("session.phase.completed");
    case "partial": return t("session.phase.partial");
    case "unknown": return t("session.phase.unknown");
    case "cancelled": return t("session.outcome.cancelled");
    case "failed": return t("session.phase.failed");
    default: return t("session.phase.idle");
  }
}

function isTransientSessionPhase(phase: SessionView["phase"]): boolean {
  return phase === "running" || phase === "waiting-for-approval"
    || phase === "waiting-for-question" || phase === "cancelling";
}

export function sessionStatusNeedsLabel(session: SessionView): boolean {
  return session.continuation !== "NORMAL" || session.workThreadState !== "done";
}

export type CurrentTaskAttention = "needs-checks" | "checks-failed";

export function sessionStatusToneClass(
  session: SessionView,
  attention?: CurrentTaskAttention,
): string {
  if (isTransientSessionPhase(session.phase)) {
    return "font-medium text-[var(--primary)]";
  }
  if (attention === "needs-checks") return "font-medium text-[var(--primary)]";
  if (attention === "checks-failed") return "font-medium text-[var(--danger)]";
  return cx(
    (session.phase === "waiting-for-approval" || session.phase === "partial" || session.continuation !== "NORMAL") && "font-medium text-[var(--warning)]",
    session.phase === "failed" && "font-medium text-[var(--danger)]",
    session.phase === "unknown" && "font-medium text-[var(--unknown)]",
    (session.phase === "running" || session.phase === "cancelling") && "font-medium text-[var(--primary)]",
    (session.workThreadState === "ready-for-review" || session.taskOutcome === "changes-need-verification")
      && "font-medium text-[var(--primary)]",
  );
}

export function SessionStatus({
  session,
  attention,
}: {
  readonly session: SessionView;
  readonly attention?: CurrentTaskAttention;
}) {
  const { phase, continuation } = session;
  if (phase === "waiting-for-approval") {
    return <ShieldAlert data-session-phase={phase} data-session-attention="approval" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--warning)]" />;
  }
  if (phase === "waiting-for-question") {
    return <CircleHelp data-session-phase={phase} data-session-attention="question" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--warning)]" />;
  }
  if (phase === "running" || phase === "cancelling") {
    return <LoaderCircle data-session-phase={phase} aria-hidden="true" className="size-3.5 shrink-0 animate-spin text-[var(--brand)]" />;
  }
  if (attention === "checks-failed") {
    return <CircleX data-session-attention="checks-failed" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--danger)]" />;
  }
  if (attention === "needs-checks") {
    return <ListChecks data-session-attention="needs-checks" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--primary)]" />;
  }
  if (session.taskOutcome === "changes-verification-failed") {
    return <CircleX data-session-attention="checks-failed" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--danger)]" />;
  }
  if (session.taskOutcome === "cancelled") {
    return <CircleStop data-session-attention="cancelled" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--muted-foreground)]" />;
  }
  if (session.taskOutcome === "changes-need-verification") {
    return <ListChecks data-session-attention="review" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--primary)]" />;
  }
  if (phase === "unknown") {
    return <CircleAlert data-session-phase={phase} data-session-attention="unknown" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--unknown)]" />;
  }
  if (phase === "failed") {
    return <CircleX data-session-phase={phase} data-session-attention="failed" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--danger)]" />;
  }
  if (phase === "partial") {
    return <CircleAlert data-session-phase={phase} data-session-attention="partial" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--warning)]" />;
  }
  if (continuation !== "NORMAL") {
    return <CircleAlert data-session-phase={phase} data-session-attention="recovery" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--warning)]" />;
  }
  if (session.workThreadState === "ready-for-review") {
    return <ListChecks data-session-phase={phase} data-session-attention="review" aria-hidden="true" className="size-3.5 shrink-0 text-[var(--primary)]" />;
  }
  if (phase === "completed" || phase === "answered") {
    return <CircleCheck data-session-phase={phase} aria-hidden="true" className="size-3.5 shrink-0 text-[var(--success)]" />;
  }
  return <History data-session-phase={phase} aria-hidden="true" className="size-3.5 shrink-0 text-[var(--muted-foreground)]" />;
}

const sessionDateFormatters = new Map<ProductI18n["locale"], Intl.DateTimeFormat>();

export function sessionUpdatedLabel(
  i18n: ProductI18n,
  updatedAt: string,
  now = Date.now(),
): string {
  const timestamp = Date.parse(updatedAt);
  if (!Number.isFinite(timestamp)) return i18n.t("session.time.unknown");
  const elapsedMinutes = Math.max(0, Math.floor((now - timestamp) / 60_000));
  if (elapsedMinutes < 1) return i18n.t("session.time.now");
  if (elapsedMinutes < 60) return i18n.t("session.time.minutes", { count: elapsedMinutes });
  const elapsedHours = Math.floor(elapsedMinutes / 60);
  if (elapsedHours < 24) return i18n.t("session.time.hours", { count: elapsedHours });
  const elapsedDays = Math.floor(elapsedHours / 24);
  if (elapsedDays < 7) return i18n.t("session.time.days", { count: elapsedDays });
  let formatter = sessionDateFormatters.get(i18n.locale);
  if (formatter === undefined) {
    formatter = new Intl.DateTimeFormat(i18n.locale, { month: "short", day: "numeric" });
    sessionDateFormatters.set(i18n.locale, formatter);
  }
  return formatter.format(timestamp);
}
