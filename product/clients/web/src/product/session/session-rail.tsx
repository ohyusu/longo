import type { ProjectView, SessionView } from "@ohyusu/longo-app-client/projection";
import type { RecentWorkspaceView } from "@ohyusu/longo-app-client/platform";
import { Archive, ArchiveRestore, GitBranch, LoaderCircle, MessageSquarePlus, MoreHorizontal, Plus, Search, Settings, X } from "lucide-react";
import { Suspense, useEffect, useMemo, useRef, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { EmptyState } from "@/foundation/ui/empty-state";
import { DeferredActionMenu } from "@/product/loading/deferred-action-menu";
import { createDeferredDialog } from "@/product/loading/deferred-dialog";
import { reasoningEffortLabel, useProductI18n } from "@/product/i18n/product-i18n";
import { productModelLabel } from "@/product/model/model-profile-presentation";
import { ProjectNavigation } from "./project-switcher";
import type { ProjectTaskSearchPageView } from "@/projection/app-projection-controller";
import {
  projectLocationQualifiers,
  sessionBranchLabel,
  SessionStatus,
  sessionStatusLabel,
  sessionStatusToneClass,
  sessionUpdatedLabel,
  workspacePathKey,
  type CurrentTaskAttention,
} from "./session-presentation";

export { sessionUpdatedLabel } from "./session-presentation";

const DeferredSessionDeleteDialog = createDeferredDialog(() => import("./session-delete-dialog")
  .then((module) => module.SessionDeleteDialog));
const DeferredSessionRenameDialog = createDeferredDialog(() => import("./session-rename-dialog")
  .then((module) => module.SessionRenameDialog));

export function SessionRail({
  sessions,
  archivedSessions = [],
  activeSessionTotal,
  archivedSessionTotal,
  activeSessionsHaveMore = false,
  archivedSessionsHaveMore = false,
  sessionDirectoryLoading = false,
  onLoadMoreSessions,
  onSearchProjectTasks,
  selectedSessionId,
  selectedSessionAttention,
  switchingSessionId = "",
  onSelect,
  onPrefetch,
  onNew,
  onRename,
  onFork,
  onArchive,
  onRestoreAndSelect,
  onDelete,
  forkDisabled = false,
  archiveDisabled = false,
  deleteDisabled = false,
  searchOpen,
  searchLabel,
  onSearchOpenChange,
  project,
  recentProjects = [],
  projects = [],
  onOpenRecentProject,
  onSwitchProject,
  onNewWorktree,
  worktreeCreating = false,
  projectSwitchDisabled = false,
  projectTransitioning = false,
  onOpenSettings,
  presentation = "panel",
}: {
  readonly sessions: readonly SessionView[];
  readonly archivedSessions?: readonly SessionView[];
  readonly activeSessionTotal?: number;
  readonly archivedSessionTotal?: number;
  readonly activeSessionsHaveMore?: boolean;
  readonly archivedSessionsHaveMore?: boolean;
  readonly sessionDirectoryLoading?: boolean;
  readonly onLoadMoreSessions?: (archived: boolean) => Promise<void>;
  readonly onSearchProjectTasks?: (query: string, archived: boolean) => Promise<ProjectTaskSearchPageView>;
  readonly selectedSessionId: string;
  readonly selectedSessionAttention?: CurrentTaskAttention;
  readonly switchingSessionId?: string;
  readonly onSelect: (sessionId: string) => void;
  readonly onPrefetch?: (sessionId: string) => void;
  readonly onNew: () => void;
  readonly onRename?: (sessionId: string, title: string) => Promise<boolean>;
  readonly onFork?: (sessionId: string) => Promise<boolean>;
  readonly onArchive?: (sessionId: string, archived: boolean) => Promise<boolean>;
  readonly onRestoreAndSelect?: (sessionId: string) => Promise<boolean>;
  readonly onDelete?: (sessionId: string) => Promise<boolean>;
  readonly forkDisabled?: boolean;
  readonly archiveDisabled?: boolean | ((session: SessionView) => boolean);
  readonly deleteDisabled?: boolean | ((session: SessionView) => boolean);
  readonly searchOpen: boolean;
  readonly searchLabel?: string;
  readonly onSearchOpenChange: (open: boolean) => void;
  readonly project: {
    readonly name: string;
    readonly repository: string;
    readonly branch: string;
    readonly dirty?: boolean;
  };
  readonly recentProjects?: readonly RecentWorkspaceView[];
  readonly projects?: readonly ProjectView[];
  readonly onOpenRecentProject?: (path: string, sessionId?: string) => Promise<boolean>;
  readonly onSwitchProject?: () => void;
  readonly onNewWorktree?: () => void;
  readonly worktreeCreating?: boolean;
  readonly projectSwitchDisabled?: boolean;
  readonly projectTransitioning?: boolean;
  readonly onOpenSettings?: () => void;
  readonly presentation?: "panel" | "sheet";
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const [query, setQuery] = useState("");
  const [archivedSearchOpen, setArchivedSearchOpen] = useState(false);
  const [renameTarget, setRenameTarget] = useState<SessionView>();
  const [showArchived, setShowArchived] = useState(false);
  const [archivePending, setArchivePending] = useState("");
  const [deleteTarget, setDeleteTarget] = useState<SessionView>();
  const [searchRestorePending, setSearchRestorePending] = useState("");
  const [forkPending, setForkPending] = useState("");
  const [activeSearchKey, setActiveSearchKey] = useState("");
  const [authoritativeSearch, setAuthoritativeSearch] = useState<{
    readonly query: string;
    readonly matches: readonly TaskSearchResult[];
    readonly totalMatches: number;
    readonly truncated: boolean;
    readonly status: "idle" | "loading" | "ready" | "failed";
  }>({ query: "", matches: [], totalMatches: 0, truncated: false, status: "idle" });
  const searchInput = useRef<HTMLInputElement>(null);
  const searchGeneration = useRef(0);
  const collection = showArchived ? archivedSessions : sessions;
  const collectionTotal = showArchived
    ? archivedSessionTotal ?? archivedSessions.length
    : activeSessionTotal ?? sessions.length;
  const collectionHasMore = showArchived ? archivedSessionsHaveMore : activeSessionsHaveMore;
  const effectiveSearchOpen = showArchived ? archivedSearchOpen : searchOpen;
  const visibleSessions = useMemo(() => {
    const normalized = query.trim().toLocaleLowerCase();
    if (normalized.length === 0) return collection;
    return collection.filter((session) => [
      session.title,
      session.repository,
      session.branch,
      session.model,
    ].some((value) => value.toLocaleLowerCase().includes(normalized)));
  }, [collection, query]);
  const localSearchResults = useMemo(() => {
    const normalized = query.trim().toLocaleLowerCase();
    if (normalized.length === 0) return [];
    const candidates: TaskSearchResult[] = collection.map((session) => ({
      key: `${project.repository}\u0000${session.id}`,
      workspacePath: project.repository,
      projectName: project.name,
      current: true,
      session,
    }));
    if (!showArchived && onOpenRecentProject !== undefined) {
      for (const candidate of projects) {
        if (candidate.workspacePath === project.repository) continue;
        for (const session of candidate.sessions) {
          candidates.push({
            key: `${candidate.workspacePath}\u0000${session.id}`,
            workspacePath: candidate.workspacePath,
            projectName: candidate.name,
            current: false,
            session,
          });
        }
      }
    }
    return candidates.filter((candidate) => [
      candidate.projectName,
      candidate.workspacePath,
      candidate.session.title,
      candidate.session.repository,
      candidate.session.branch,
      candidate.session.model,
    ].some((value) => value.toLocaleLowerCase().includes(normalized)));
  }, [collection, onOpenRecentProject, project.name, project.repository, projects, query, showArchived]);
  const globalSearchResults = onSearchProjectTasks !== undefined
    ? authoritativeSearch.query === query.trim() ? authoritativeSearch.matches : []
    : localSearchResults;
  const globalSearchLocationQualifiers = useMemo(() => projectLocationQualifiers(
    globalSearchResults.map((candidate) => ({ path: candidate.workspacePath, name: candidate.projectName })),
  ), [globalSearchResults]);
  const globalSearchActive = effectiveSearchOpen && query.trim().length > 0;
  useEffect(() => {
    const normalized = query.trim();
    if (!effectiveSearchOpen || normalized.length === 0 || onSearchProjectTasks === undefined) {
      searchGeneration.current += 1;
      setAuthoritativeSearch({ query: "", matches: [], totalMatches: 0, truncated: false, status: "idle" });
      return;
    }
    const generation = searchGeneration.current + 1;
    searchGeneration.current = generation;
    setAuthoritativeSearch({ query: normalized, matches: [], totalMatches: 0, truncated: false, status: "loading" });
    const timer = window.setTimeout(() => {
      void onSearchProjectTasks(normalized, showArchived).then((result) => {
        if (searchGeneration.current !== generation) return;
        setAuthoritativeSearch({
          query: normalized,
          matches: result.matches.map((candidate) => ({
            ...candidate,
            key: `${candidate.workspacePath}\u0000${candidate.session.id}`,
          })),
          totalMatches: result.totalMatches,
          truncated: result.truncated,
          status: "ready",
        });
      }, () => {
        if (searchGeneration.current !== generation) return;
        setAuthoritativeSearch({
          query: normalized,
          matches: [],
          totalMatches: 0,
          truncated: false,
          status: "failed",
        });
      });
    }, 150);
    return () => window.clearTimeout(timer);
  }, [effectiveSearchOpen, onSearchProjectTasks, query, showArchived]);
  useEffect(() => {
    if (effectiveSearchOpen) searchInput.current?.focus();
    else setQuery("");
  }, [effectiveSearchOpen]);
  useEffect(() => {
    if (!globalSearchResults.some((candidate) => candidate.key === activeSearchKey)) {
      setActiveSearchKey(globalSearchResults[0]?.key ?? "");
    }
  }, [activeSearchKey, globalSearchResults]);

  async function openSearchResult(candidate: TaskSearchResult): Promise<void> {
    if (showArchived) {
      if (!candidate.current || onRestoreAndSelect === undefined || searchRestorePending.length > 0) return;
      setSearchRestorePending(candidate.session.id);
      try {
        if (!await onRestoreAndSelect(candidate.session.id)) return;
        setShowArchived(false);
        setArchivedSearchOpen(false);
        onSearchOpenChange(false);
      } finally {
        setSearchRestorePending("");
      }
      return;
    }
    if (candidate.current) {
      onSelect(candidate.session.id);
      onSearchOpenChange(false);
      return;
    }
    if (onOpenRecentProject === undefined || projectSwitchDisabled || projectTransitioning) return;
    void onOpenRecentProject(candidate.workspacePath, candidate.session.id).then((accepted) => {
      if (accepted) onSearchOpenChange(false);
    });
  }

  return (
    <aside
      className={cx(
        "flex min-h-0 flex-col bg-[var(--sidebar)]",
        presentation === "panel"
          ? "w-[var(--session-width)] border-r max-[960px]:hidden"
          : "w-full",
      )}
      aria-label={t("work.navigation")}
    >
      <div data-session-chrome className="flex h-[var(--header-height)] shrink-0 items-center justify-between px-3.5">
        <span className="flex min-w-0 items-center gap-2.5">
          <span data-brand-mark aria-hidden="true" className="grid size-7 shrink-0 place-items-center rounded-[0.55rem] bg-[var(--foreground)] text-[0.65rem] font-bold text-[var(--background)] shadow-[var(--shadow-1)]">{t("product.monogram")}</span>
          <span className="truncate text-[0.9375rem] font-semibold tracking-[-0.025em]">{t("product.name")}</span>
        </span>
        <div className="flex gap-1">
          <Button
            variant={showArchived ? "secondary" : "ghost"}
            size="icon"
            aria-label={t(showArchived ? "session.archive.showActive" : "session.archive.showArchived")}
            aria-pressed={showArchived}
            onClick={() => {
              setShowArchived((current) => !current);
              setArchivedSearchOpen(false);
              onSearchOpenChange(false);
            }}
          >
            {showArchived
              ? <ArchiveRestore aria-hidden="true" className="size-3.5" />
              : <Archive aria-hidden="true" className="size-3.5" />}
          </Button>
          <Button
            variant="ghost"
            size="icon"
            aria-label={effectiveSearchOpen
              ? t("session.search.close")
              : showArchived ? t("session.search") : searchLabel ?? t("session.search")}
            aria-expanded={effectiveSearchOpen}
            onClick={() => {
              if (showArchived) setArchivedSearchOpen(!effectiveSearchOpen);
              else onSearchOpenChange(!effectiveSearchOpen);
            }}
          >
            {effectiveSearchOpen
              ? <X aria-hidden="true" className="size-3.5" />
              : <Search aria-hidden="true" className="size-3.5" />}
          </Button>
        </div>
      </div>
      <div className="shrink-0 px-2.5 pb-2 pt-2.5">
        <Button
          variant="ghost"
          className="h-10 w-full justify-start gap-2.5 px-2.5 text-sm font-semibold text-[var(--foreground)] hover:bg-[var(--accent)]"
          aria-label={t("session.new")}
          onClick={onNew}
        >
          <Plus aria-hidden="true" className="size-4" />
          {t("session.new")}
        </Button>
      </div>
      {effectiveSearchOpen && (
        <div className="shrink-0 border-b border-[var(--border)]/60 p-2">
          <div className="flex h-8 items-center gap-2 rounded-[var(--radius)] border border-[var(--border)]/70 bg-[var(--input)] px-2 transition-colors focus-within:border-[var(--border-strong)] focus-within:ring-2 focus-within:ring-[var(--brand)]/15">
            <Search aria-hidden="true" className="size-3.5 shrink-0 text-[var(--muted-foreground)]" />
            <input
              ref={searchInput}
              value={query}
              onChange={(event) => setQuery(event.target.value)}
              onKeyDown={(event) => {
                if (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
                if (event.key === "Escape") {
                  event.preventDefault();
                  if (showArchived) setArchivedSearchOpen(false);
                  else onSearchOpenChange(false);
                  return;
                }
                if (!globalSearchActive || globalSearchResults.length === 0) return;
                const currentIndex = Math.max(0,
                  globalSearchResults.findIndex((candidate) => candidate.key === activeSearchKey));
                if (event.key === "ArrowDown" || event.key === "ArrowUp") {
                  event.preventDefault();
                  const delta = event.key === "ArrowDown" ? 1 : -1;
                  const next = (currentIndex + delta + globalSearchResults.length) % globalSearchResults.length;
                  setActiveSearchKey(globalSearchResults[next]!.key);
                  const result = document.getElementById(
                    `task-search-${searchResultDomId(globalSearchResults[next]!.key)}`,
                  );
                  if (result !== null && "scrollIntoView" in result) result.scrollIntoView({ block: "nearest" });
                  return;
                }
                if (event.key === "Enter") {
                  event.preventDefault();
                  const candidate = globalSearchResults[currentIndex];
                  if (candidate !== undefined) void openSearchResult(candidate);
                }
              }}
              aria-label={t("session.search")}
              aria-controls={globalSearchActive ? "global-task-search-results" : undefined}
              aria-activedescendant={globalSearchActive && activeSearchKey.length > 0
                ? `task-search-${searchResultDomId(activeSearchKey)}`
                : undefined}
              aria-autocomplete="list"
              placeholder={t("session.search.placeholder")}
              className="min-w-0 flex-1 border-0 bg-transparent text-xs outline-none placeholder:text-[var(--muted-foreground)]"
            />
          </div>
        </div>
      )}
      <div className="min-h-0 flex-1 overflow-y-auto px-2.5 pb-3 pt-0.5">
        {globalSearchActive ? (
          authoritativeSearch.status === "loading" && onSearchProjectTasks !== undefined ? (
            <div role="status" className="flex items-center justify-center gap-2 px-3 py-8 text-xs text-[var(--muted-foreground)]">
              <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin" />
              {t("session.search.loading")}
            </div>
          ) : authoritativeSearch.status === "failed" && onSearchProjectTasks !== undefined ? (
            <EmptyState
              compact
              icon={<Search />}
              title={t("session.search.failedTitle")}
              description={t("session.search.failedDescription")}
            />
          ) : globalSearchResults.length === 0 ? (
            <EmptyState
              compact
              icon={<Search />}
              title={t("session.search.emptyTitle")}
              description={t("session.search.emptyDescription")}
            />
          ) : (
            <section id="global-task-search-results" role="listbox" aria-label={t("session.search")}>
              <h2 className="mb-1 px-2.5 pt-1 text-xs font-medium text-[var(--muted-foreground)]">
                {authoritativeSearch.truncated
                  ? t("session.search.resultsTruncated", {
                      count: globalSearchResults.length,
                      total: authoritativeSearch.totalMatches,
                    })
                  : t("session.search.results", { count: globalSearchResults.length })}
              </h2>
              {globalSearchResults.map((candidate) => (
                <button
                  key={candidate.key}
                  id={`task-search-${searchResultDomId(candidate.key)}`}
                  type="button"
                  role="option"
                  aria-selected={candidate.key === activeSearchKey}
                  disabled={(showArchived && (!candidate.current || onRestoreAndSelect === undefined))
                    || searchRestorePending.length > 0
                    || (!showArchived && !candidate.current && (projectSwitchDisabled || projectTransitioning))}
                  aria-busy={searchRestorePending === candidate.session.id}
                  className={cx(
                    "mb-0.5 flex min-h-12 w-full items-start gap-2.5 rounded-[var(--radius)] px-2.5 py-2 text-left outline-none transition-colors duration-150 hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]/55 disabled:opacity-50",
                    candidate.key === activeSearchKey && "bg-[var(--accent)]",
                  )}
                  onMouseEnter={() => setActiveSearchKey(candidate.key)}
                  onClick={() => void openSearchResult(candidate)}
                >
                  {searchRestorePending === candidate.session.id
                    ? <LoaderCircle aria-hidden="true" className="size-3.5 shrink-0 animate-spin text-[var(--brand)]" />
                    : <SessionStatus session={candidate.session} />}
                  <span className="min-w-0 flex-1">
                    <span className="block truncate text-sm font-medium">
                      {candidate.session.title || t("session.untitled")}
                    </span>
                    <span className="mt-1 flex min-w-0 items-center gap-1.5 text-xs text-[var(--muted-foreground)]">
                      <span className="truncate">
                        {candidate.projectName}
                        {globalSearchLocationQualifiers.has(workspacePathKey(candidate.workspacePath))
                          ? ` (${globalSearchLocationQualifiers.get(workspacePathKey(candidate.workspacePath))})`
                          : ""}
                        {sessionBranchLabel(i18n, candidate.session).length > 0
                          ? ` · ${sessionBranchLabel(i18n, candidate.session)}`
                          : ""}
                      </span>
                      {showArchived && candidate.current && (
                        <span className="shrink-0 font-medium text-[var(--foreground)]">
                          {t(searchRestorePending === candidate.session.id
                            ? "session.archive.restoring"
                            : "session.archive.restoreAndOpen")}
                        </span>
                      )}
                      <time className="ml-auto shrink-0 tabular-nums" dateTime={candidate.session.updatedAt}>
                        {sessionUpdatedLabel(i18n, candidate.session.updatedAt)}
                      </time>
                    </span>
                  </span>
                </button>
              ))}
            </section>
          )
        ) : (
        <ProjectNavigation
          project={project}
          recentProjects={recentProjects}
          projects={projects}
          disabled={projectSwitchDisabled}
          transitioning={projectTransitioning}
          {...(onOpenRecentProject === undefined ? {} : { onOpenRecent: onOpenRecentProject })}
          {...(onSwitchProject === undefined ? {} : { onBrowse: onSwitchProject })}
          {...(onNewWorktree === undefined ? {} : { onNewWorktree })}
          worktreeCreating={worktreeCreating}
        >
          {collection.length === 0 ? (
            <EmptyState
              compact
              icon={showArchived ? <Archive /> : <MessageSquarePlus />}
              title={t(showArchived ? "session.archive.emptyTitle" : "session.empty.title")}
              description={t(showArchived ? "session.archive.emptyDescription" : "session.empty.description")}
            />
          ) : visibleSessions.length === 0 ? (
            <EmptyState
              compact
              icon={<Search />}
              title={t("session.search.emptyTitle")}
              description={t("session.search.emptyDescription")}
            />
          ) : (
            <section aria-labelledby="session-list-heading">
            <h2
              id="session-list-heading"
              className="mb-1 mt-0 px-2.5 pt-1 text-[0.75rem] font-medium text-[var(--muted-foreground)]"
            >
              {collectionTotal > collection.length
                ? t(showArchived ? "session.list.archivedProgress" : "session.list.activeProgress", {
                    loaded: collection.length,
                    total: collectionTotal,
                  })
                : t(showArchived ? "session.list.archived" : "session.list.active", {
                    count: visibleSessions.length,
                  })}
            </h2>
            {visibleSessions.map((session) => {
              const sourceTaskAvailable = session.forkedFromSessionId.length > 0
                && sessions.some((candidate) => candidate.id === session.forkedFromSessionId);
              const attention = selectedSessionId === session.id ? selectedSessionAttention : undefined;
              const statusLabel = sessionStatusLabel(t, session, attention);
              const updatedLabel = sessionUpdatedLabel(i18n, session.updatedAt);
              return (
                <div
                  key={session.id}
                  data-session-id={session.id}
                  data-session-forked-from={session.forkedFromSessionId}
                  data-session-forked-from-version={session.forkedFromVersion}
                  data-session-selected={selectedSessionId === session.id}
                  data-session-continuation={session.continuation}
                  data-session-environment={session.executionEnvironment}
                  data-session-phase={session.phase}
                  data-session-outcome={session.taskOutcome}
                  data-session-thread-state={session.workThreadState}
                  data-session-switching={switchingSessionId === session.id}
                  className={cx(
                    "group relative mb-px flex w-full items-center overflow-hidden rounded-[var(--radius)] text-left transition-colors duration-150",
                    "hover:bg-[var(--accent)]/65",
                    selectedSessionId === session.id && "bg-[var(--accent)]",
                  )}
                >
                  <button
                    type="button"
                    aria-current={selectedSessionId === session.id ? "page" : undefined}
                    aria-busy={switchingSessionId === session.id || archivePending === session.id}
                    onClick={() => {
                      if (!showArchived) {
                        onSelect(session.id);
                        return;
                      }
                      // Archived rows are a direct restore-and-open affordance.
                      // Keep the menu action for users who want to restore
                      // without changing the current task, but do not make the
                      // primary row look inert in the archived view.
                      if (onRestoreAndSelect === undefined || archivePending.length > 0) return;
                      setArchivePending(session.id);
                      void onRestoreAndSelect(session.id).then((opened) => {
                        if (opened) setShowArchived(false);
                      }).catch(() => undefined).finally(() => setArchivePending(""));
                    }}
                    onFocus={() => !showArchived && onPrefetch?.(session.id)}
                    onPointerEnter={() => !showArchived && onPrefetch?.(session.id)}
                    disabled={switchingSessionId === session.id
                      || archivePending === session.id
                      || (showArchived && onRestoreAndSelect === undefined)}
                    aria-label={`${session.title || t("session.untitled")} · ${statusLabel} · ${updatedLabel}${showArchived
                      ? ` · ${t("session.archive.restoreAndOpen")}` : ""}`}
                    title={`${statusLabel} · ${session.repository} · ${sessionBranchLabel(i18n, session)} · ${session.model.length > 0
                      ? productModelLabel(session.model)
                      : t("session.model.unknown")}${session.reasoningEffort.length > 0
                        ? ` · ${reasoningEffortLabel(i18n, session.reasoningEffort)}` : ""}`}
                    className="flex min-h-11 min-w-0 flex-1 items-start gap-2.5 rounded-[var(--radius)] px-2.5 py-1.5 text-left outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]/55"
                  >
                    {switchingSessionId === session.id || archivePending === session.id
                      ? <LoaderCircle aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 animate-spin text-[var(--brand)]" />
                      : <span className="mt-0.5"><SessionStatus
                          session={session}
                          {...(attention === undefined ? {} : { attention })}
                        /></span>}
                    <span className="min-w-0 flex-1 text-left">
                      <span data-session-title className={cx(
                        "text-sm tracking-[-0.006em]",
                        selectedSessionId === session.id
                          ? "font-semibold text-[var(--foreground)]"
                          : "font-medium text-[var(--foreground)]/90",
                      )} title={session.title || t("session.untitled")}>{session.title || t("session.untitled")}</span>
                      <span className="mt-0.5 flex min-w-0 items-center gap-1.5 text-xs text-[var(--muted-foreground)]">
                        <span
                          className={cx("truncate", sessionStatusToneClass(session, attention))}
                          data-session-phase-label={session.phase}
                          data-session-status={session.phase}
                        >
                          {statusLabel}
                        </span>
                        {session.executionEnvironment === "worktree" ? (
                          <span
                            className="inline-flex shrink-0 items-center gap-0.5"
                            title={t("environment.worktreeHelp")}
                            data-session-environment-label
                          >
                            <GitBranch aria-hidden="true" className="size-3" />
                            {t("environment.worktree")}
                          </span>
                        ) : null}
                        <time
                          className="ml-auto shrink-0 tabular-nums transition-opacity group-hover:opacity-0 group-focus-within:opacity-0"
                          dateTime={session.updatedAt}
                          title={session.updatedAt}
                        >
                          {updatedLabel}
                        </time>
                      </span>
                    </span>
                  </button>
                  {(onRename !== undefined || onFork !== undefined || onArchive !== undefined || onDelete !== undefined) && (
                    <span className="absolute right-1 shrink-0 opacity-0 transition-opacity group-hover:opacity-100 group-focus-within:opacity-100">
                      <Suspense fallback={(
                        <span aria-hidden="true">
                          <Button variant="ghost" size="icon" disabled tabIndex={-1}>
                            <MoreHorizontal aria-hidden="true" className="size-4" />
                          </Button>
                        </span>
                      )}>
                        <DeferredActionMenu
                          label={t("session.actions")}
                          ariaLabel={t("session.actionsFor", { title: session.title })}
                          icon={<MoreHorizontal aria-hidden="true" className="size-4" />}
                          side="bottom"
                          disabled={archivePending.length > 0 || forkPending.length > 0}
                          options={[
                          ...(onRename !== undefined ? [{
                            id: "rename",
                            label: t("session.rename.action"),
                            onSelect: () => setRenameTarget(session),
                          }] : []),
                          ...(sourceTaskAvailable && !showArchived ? [{
                            id: "open-source",
                            label: t("session.fork.openSource"),
                            description: t("session.fork.openSourceDetail"),
                            onSelect: () => onSelect(session.forkedFromSessionId),
                          }] : []),
                          ...(onFork !== undefined && !showArchived ? [{
                            id: "fork",
                            label: t("session.fork.action"),
                            description: t("session.fork.detail"),
                            disabled: forkDisabled || !canForkSession(session),
                            onSelect: () => {
                              setForkPending(session.id);
                              void onFork(session.id).finally(() => setForkPending(""));
                            },
                          }] : []),
                          ...(onArchive !== undefined ? [{
                            id: showArchived ? "restore" : "archive",
                            label: t(showArchived ? "session.archive.restore" : "session.archive.action"),
                            description: t(showArchived ? "session.archive.restoreDetail" : "session.archive.detail"),
                            disabled: typeof archiveDisabled === "function"
                              ? archiveDisabled(session)
                              : archiveDisabled,
                            onSelect: () => {
                              setArchivePending(session.id);
                              void onArchive(session.id, !showArchived).finally(() => setArchivePending(""));
                            },
                          }] : []),
                          ...(onDelete !== undefined ? [{
                            id: "delete",
                            label: t("session.delete.action"),
                            description: t("session.delete.detail"),
                            disabled: typeof deleteDisabled === "function"
                              ? deleteDisabled(session)
                              : deleteDisabled,
                            onSelect: () => setDeleteTarget(session),
                          }] : []),
                          ]}
                        />
                      </Suspense>
                    </span>
                  )}
                </div>
              );
            })}
            {collectionHasMore && onLoadMoreSessions !== undefined && query.trim().length === 0 && (
              <button
                type="button"
                data-session-load-more
                disabled={sessionDirectoryLoading}
                className="mt-1 flex h-8 w-full items-center justify-center gap-2 rounded-[var(--radius)] px-2 text-[0.75rem] font-medium text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)] disabled:opacity-55"
                onClick={() => void onLoadMoreSessions(showArchived)}
              >
                {sessionDirectoryLoading && <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin" />}
                {t(sessionDirectoryLoading ? "session.list.loadingMore" : "session.list.loadMore")}
              </button>
            )}
            </section>
          )}
        </ProjectNavigation>
        )}
      </div>
      {onOpenSettings !== undefined && (
        <div className="shrink-0 border-t border-[var(--border)]/60 p-2">
          <button
            type="button"
            className="flex h-9 w-full items-center gap-2.5 rounded-[var(--radius)] px-2.5 text-left text-[0.8125rem] text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]/55"
            onClick={onOpenSettings}
          >
            <Settings aria-hidden="true" className="size-4" />
            {t("settings.nav")}
          </button>
        </div>
      )}
      {renameTarget !== undefined && onRename !== undefined && (
        <Suspense fallback={null}><DeferredSessionRenameDialog
          open
          title={renameTarget.title}
          onOpenChange={(open) => !open && setRenameTarget(undefined)}
          onRename={(title) => onRename(renameTarget.id, title)}
        /></Suspense>
      )}
      {deleteTarget !== undefined && onDelete !== undefined && (
        <Suspense fallback={null}><DeferredSessionDeleteDialog
          sessionId={deleteTarget.id}
          title={deleteTarget.title}
          removesWorktree={deleteTarget.executionEnvironment === "worktree"}
          onOpenChange={(open) => !open && setDeleteTarget(undefined)}
          onDelete={onDelete}
        /></Suspense>
      )}
    </aside>
  );
}

function canForkSession(session: SessionView): boolean {
  if (session.continuation !== "NORMAL") return false;
  return session.phase !== "running"
    && session.phase !== "cancelling"
    && session.phase !== "waiting-for-approval"
    && session.phase !== "waiting-for-question"
    && session.phase !== "partial"
    && session.phase !== "unknown"
    && session.phase !== "failed";
}

interface TaskSearchResult {
  readonly key: string;
  readonly workspacePath: string;
  readonly projectName: string;
  readonly current: boolean;
  readonly session: SessionView;
}

function searchResultDomId(key: string): string {
  let hash = 2166136261;
  for (let index = 0; index < key.length; index += 1) {
    hash ^= key.charCodeAt(index);
    hash = Math.imul(hash, 16777619);
  }
  return (hash >>> 0).toString(36);
}
