import type { RecentWorkspaceView } from "@ohyusu/longo-app-client/platform";
import type { ProjectView } from "@ohyusu/longo-app-client/projection";
import { ChevronDown, ChevronRight, Circle, FolderGit2, FolderOpen, LoaderCircle } from "lucide-react";
import { useEffect, useState, type ReactNode } from "react";
import { useProductI18n } from "@/product/i18n/product-i18n";
import {
  projectLocationQualifiers,
  SessionStatus,
  sessionStatusLabel,
  sessionStatusToneClass,
  sessionUpdatedLabel,
  workspacePathKey,
} from "./session-presentation";

export interface ProjectSummaryView {
  readonly name: string;
  readonly repository: string;
  readonly branch: string;
  readonly dirty?: boolean;
}

/**
 * Project is the first navigation level and tasks belong to the active project.
 * Recent projects stay visible instead of being hidden in a workspace menu;
 * opening one is still settled by the Desktop Host, never by React state.
 */
export function ProjectNavigation({
  project,
  recentProjects,
  projects,
  disabled,
  transitioning = false,
  onOpenRecent,
  onBrowse,
  onNewWorktree,
  worktreeCreating = false,
  children,
}: {
  readonly project: ProjectSummaryView;
  readonly recentProjects: readonly RecentWorkspaceView[];
  readonly disabled: boolean;
  readonly transitioning?: boolean;
  readonly projects: readonly ProjectView[];
  readonly onOpenRecent?: (path: string, sessionId?: string) => Promise<boolean>;
  readonly onBrowse?: () => void;
  readonly onNewWorktree?: () => void;
  readonly worktreeCreating?: boolean;
  readonly children: ReactNode;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const [pendingPath, setPendingPath] = useState("");
  const [currentExpanded, setCurrentExpanded] = useState(true);
  const [expandedPath, setExpandedPath] = useState("");
  const catalogByPath = new Map(projects.map((candidate) => [workspacePathKey(candidate.workspacePath), candidate]));
  // Recent workspaces are authoritative MRU hints, while the Java catalog can
  // add sessions for the same path. Keep one row per canonical path even when
  // an older Desktop state file or a reconnect delivers duplicate entries.
  const inactiveByPath = new Map<string, {
    path: string;
    name: string;
    lastOpenedAt: string;
    sessions: ProjectView["sessions"];
  }>();
  for (const candidate of recentProjects) {
    const key = workspacePathKey(candidate.path);
    if (key === workspacePathKey(project.repository) || inactiveByPath.has(key)) continue;
    inactiveByPath.set(key, {
      ...candidate,
      sessions: catalogByPath.get(key)?.sessions ?? [],
    });
  }
  for (const candidate of projects) {
    const key = workspacePathKey(candidate.workspacePath);
    if (key === workspacePathKey(project.repository) || inactiveByPath.has(key)) continue;
    inactiveByPath.set(key, {
      path: candidate.workspacePath,
      name: candidate.name,
      lastOpenedAt: candidate.updatedAt,
      sessions: candidate.sessions,
    });
  }
  const inactive = [...inactiveByPath.values()];
  const locationQualifiers = projectLocationQualifiers([
    { path: project.repository, name: project.name },
    ...inactive.map((candidate) => ({ path: candidate.path, name: candidate.name })),
  ]);
  const currentLocationQualifier = locationQualifiers.get(workspacePathKey(project.repository));
  const busy = transitioning || pendingPath.length > 0;
  const switchable = onOpenRecent !== undefined && onBrowse !== undefined;

  // Disclosure state belongs to the project that the user collapsed. Carrying
  // it across a Host-owned project switch makes the replacement project's
  // tasks look as if they disappeared.
  useEffect(() => {
    setCurrentExpanded(true);
    setPendingPath("");
  }, [project.repository]);

  return (
    <section aria-labelledby="project-navigation-heading">
      <div className="mb-1 flex h-7 items-center justify-between px-2.5">
        <h2
          id="project-navigation-heading"
          className="m-0 text-xs font-medium text-[var(--muted-foreground)]"
        >
          {t("project.heading")}
        </h2>
        {(switchable || onNewWorktree !== undefined) && <span className="flex items-center gap-0.5">
        {onNewWorktree !== undefined && (
          <button
            type="button"
            data-new-worktree
            className="grid size-7 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 disabled:cursor-not-allowed disabled:opacity-50"
            aria-label={t("worktree.newTask")}
            title={disabled ? t("header.workspaceSwitchBusy") : t("worktree.newTaskDetail")}
            disabled={disabled || busy || worktreeCreating}
            onClick={onNewWorktree}
          >
            {worktreeCreating
              ? <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin" />
              : <FolderGit2 aria-hidden="true" className="size-3.5" />}
          </button>
        )}
        {switchable && (
          <button
            type="button"
            className="grid size-7 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 disabled:cursor-not-allowed disabled:opacity-50"
            aria-label={t("project.openOther")}
            title={disabled ? t("header.workspaceSwitchBusy") : t("project.openOther")}
            disabled={disabled || busy}
            onClick={onBrowse}
          >
            {busy
              ? <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin" />
              : <FolderOpen aria-hidden="true" className="size-3.5" />}
          </button>
        )}
        </span>}
      </div>

      <div data-project-current>
        <div
          className="flex min-h-11 w-full items-center rounded-[var(--radius)] px-1 transition-colors duration-150 hover:bg-[var(--accent)]/65"
          aria-current="location"
        >
          <ProjectDisclosure
            expanded={currentExpanded}
            projectName={project.name}
            onToggle={() => setCurrentExpanded((expanded) => !expanded)}
          />
          <button
            type="button"
            className="flex min-w-0 flex-1 items-center gap-1 rounded-[var(--radius)] pr-1 text-left outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]"
            onClick={() => setCurrentExpanded((expanded) => !expanded)}
          >
            <ProjectSummary
              project={project}
              {...(currentLocationQualifier === undefined ? {} : { locationQualifier: currentLocationQualifier })}
            />
          </button>
        </div>
        {currentExpanded && (
          <div className="pb-1 pl-2 pr-1" style={{ marginLeft: 17 }}>
            {children}
          </div>
        )}
      </div>

      {inactive.length > 0 && (
        <div className="mt-0.5" aria-label={t("project.otherProjects")}>
          {inactive.slice(0, 8).map((candidate) => {
            const locationQualifier = locationQualifiers.get(workspacePathKey(candidate.path));
            const accessibleName = locationQualifier === undefined
              ? candidate.name
              : `${candidate.name} (${locationQualifier})`;
            return (
            <div key={candidate.path}>
            <div className="group flex min-h-10 w-full items-center rounded-[var(--radius)] px-1 transition-colors duration-150 hover:bg-[var(--accent)]/70">
            {candidate.sessions.length > 0
              ? <ProjectDisclosure
                  expanded={expandedPath === candidate.path}
                  projectName={accessibleName}
                  onToggle={() => setExpandedPath((current) => current === candidate.path ? "" : candidate.path)}
                />
              : <span aria-hidden="true" className="size-7 shrink-0" />}
            <button
              type="button"
              data-project-path={candidate.path}
              className="flex min-w-0 flex-1 items-center gap-1 rounded-[var(--radius)] pr-1 text-left outline-none transition-colors focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]/55 disabled:cursor-not-allowed disabled:opacity-50"
              title={candidate.path}
              disabled={switchable && (disabled || busy)}
              onClick={() => {
                if (switchable) openProject(candidate.path);
                else if (candidate.sessions.length > 0) {
                  setExpandedPath((current) => current === candidate.path ? "" : candidate.path);
                }
              }}
            >
              <span className="grid size-7 shrink-0 place-items-center text-[var(--muted-foreground)]">
                {pendingPath === candidate.path
                  ? <LoaderCircle aria-hidden="true" className="size-4 animate-spin" />
                  : <FolderGit2 aria-hidden="true" className="size-4" />}
              </span>
              <span className="min-w-0 flex-1">
                <span className="block truncate text-[0.8125rem] font-medium">{candidate.name}</span>
                {locationQualifier !== undefined && (
                  <span
                    data-project-location-qualifier
                    className="mt-0.5 block truncate text-xs text-[var(--muted-foreground)]"
                    style={{ direction: "rtl", textAlign: "left" }}
                    title={candidate.path}
                  >
                    {locationQualifier}
                  </span>
                )}
              </span>
              {!switchable && (
                <span className="mr-1 shrink-0 text-xs text-[var(--muted-foreground)]">
                  {t("project.desktopOnly")}
                </span>
              )}
            </button>
            </div>
            {expandedPath === candidate.path && candidate.sessions.length > 0 && (
              <div className="pb-1 pl-2" style={{ marginLeft: 17 }}>
                {!switchable && (
                  <p className="mb-1 px-2 py-1 text-xs leading-4 text-[var(--muted-foreground)]">
                    {t("project.desktopOnlyDetail")}
                  </p>
                )}
                {candidate.sessions.map((session) => (
                  switchable ? (
                    <button
                      key={session.id}
                      type="button"
                      data-project-session-id={session.id}
                      disabled={disabled || busy}
                      className="flex min-h-12 w-full items-start gap-2 rounded-[var(--radius)] px-2 py-2 text-left text-[0.8125rem] outline-none transition-colors duration-150 hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]/55 disabled:opacity-50"
                      title={`${candidate.name} · ${session.title}`}
                      onClick={() => openProject(candidate.path, session.id)}
                    >
                      <ProjectedTaskSummary session={session} />
                    </button>
                  ) : (
                    <div
                      key={session.id}
                      data-project-session-id={session.id}
                      aria-disabled="true"
                      className="flex min-h-12 w-full items-start gap-2 rounded-[var(--radius)] px-2 py-2 text-left text-[0.8125rem] opacity-65"
                      title={t("project.desktopOnlyDetail")}
                    >
                      <ProjectedTaskSummary session={session} />
                    </div>
                  )
                ))}
              </div>
            )}
            </div>
            );
          })}
        </div>
      )}
    </section>
  );

  function openProject(path: string, sessionId?: string): void {
    if (onOpenRecent === undefined) return;
    setPendingPath(path);
    void onOpenRecent(path, sessionId).then((accepted) => {
      if (!accepted) setPendingPath("");
    });
  }
}

function ProjectedTaskSummary({ session }: { readonly session: ProjectView["sessions"][number] }) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const title = session.title || t("session.untitled");
  return (
    <>
      <SessionStatus session={session} />
      <span className="min-w-0 flex-1 text-left">
        <span data-session-title className="text-sm font-medium" title={title}>
          {title}
        </span>
        <span className="mt-1 flex min-w-0 items-center gap-1.5 text-xs text-[var(--muted-foreground)]">
          <span
            className={`truncate ${sessionStatusToneClass(session)}`}
            data-project-session-status={session.phase}
          >
            {sessionStatusLabel(t, session)}
          </span>
          <time
            className="ml-auto shrink-0 tabular-nums"
            dateTime={session.updatedAt}
            title={session.updatedAt}
          >
            {sessionUpdatedLabel(i18n, session.updatedAt)}
          </time>
        </span>
      </span>
    </>
  );
}

function ProjectDisclosure({
  expanded,
  projectName,
  onToggle,
}: {
  readonly expanded: boolean;
  readonly projectName: string;
  readonly onToggle: () => void;
}) {
  const { t } = useProductI18n();
  return (
    <button
      type="button"
      data-project-disclosure
      className="grid size-7 shrink-0 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55"
      aria-expanded={expanded}
      aria-label={t(expanded ? "project.collapseTasks" : "project.expandTasks", { project: projectName })}
      onClick={onToggle}
    >
      {expanded
        ? <ChevronDown aria-hidden="true" className="size-3.5" />
        : <ChevronRight aria-hidden="true" className="size-3.5" />}
    </button>
  );
}

export function ProjectSummary({
  project,
  locationQualifier,
}: {
  readonly project: ProjectSummaryView;
  readonly locationQualifier?: string;
}) {
  const { t } = useProductI18n();
  return (
    <>
      <span className="grid size-7 shrink-0 place-items-center text-[var(--muted-foreground)]">
        <FolderGit2 aria-hidden="true" className="size-4" />
      </span>
      <span className="min-w-0 flex-1">
        <span className="block truncate text-sm font-semibold" title={project.repository || project.name}>{project.name}</span>
        <span className="mt-0.5 flex min-w-0 items-center gap-1 truncate text-xs text-[var(--muted-foreground)]">
          <span className="truncate">{project.branch || t("header.gitRepository")}</span>
          {locationQualifier !== undefined && (
            <>
              <span aria-hidden="true" className="shrink-0">·</span>
              <span
                className="truncate"
                data-project-location-qualifier
                style={{ direction: "rtl", textAlign: "left" }}
                title={project.repository}
              >
                {locationQualifier}
              </span>
            </>
          )}
          {project.dirty === true && (
            <span className="inline-flex shrink-0 text-[var(--warning)]" title={t("header.dirty")}>
              <Circle aria-hidden="true" className="size-1.5 fill-current" />
              <span className="sr-only">{t("header.dirty")}</span>
            </span>
          )}
        </span>
      </span>
    </>
  );
}
