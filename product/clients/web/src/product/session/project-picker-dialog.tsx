import type { RecentWorkspaceView } from "@ohyusu/longo-app-client/platform";
import type { ProjectView } from "@ohyusu/longo-app-client/projection";
import { Check, FolderGit2, FolderOpen, LoaderCircle, Search } from "lucide-react";
import { useEffect, useMemo, useRef, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { Dialog } from "@/foundation/ui/dialog";
import { EmptyState } from "@/foundation/ui/empty-state";
import { useProductI18n } from "@/product/i18n/product-i18n";
import { sessionUpdatedLabel, workspacePathKey } from "./session-presentation";

interface ProjectPickerCandidate {
  readonly path: string;
  readonly name: string;
  readonly updatedAt: string;
  readonly recent: boolean;
}

/**
 * One project-switch surface for sidebar, command palette and native menu.
 * It owns only discovery and user intent. Electron confirms filesystem
 * authority and replaces the Java Host; React never changes workspace truth.
 */
export function ProjectPickerDialog({
  open,
  onOpenChange,
  current,
  recentProjects,
  projects,
  disabled,
  onOpenProject,
  onBrowse,
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly current: { readonly path: string; readonly name: string; readonly branch: string };
  readonly recentProjects: readonly RecentWorkspaceView[];
  readonly projects: readonly ProjectView[];
  readonly disabled: boolean;
  readonly onOpenProject: (path: string) => Promise<boolean>;
  readonly onBrowse: () => Promise<boolean>;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const [query, setQuery] = useState("");
  const [pendingPath, setPendingPath] = useState("");
  const search = useRef<HTMLInputElement>(null);
  const candidates = useMemo(
    () => projectCandidates(current.path, recentProjects, projects),
    [current.path, projects, recentProjects],
  );
  const filtered = useMemo(() => {
    const normalized = query.trim().toLocaleLowerCase();
    if (normalized.length === 0) return candidates;
    return candidates.filter((candidate) => (
      candidate.name.toLocaleLowerCase().includes(normalized)
      || candidate.path.toLocaleLowerCase().includes(normalized)
    ));
  }, [candidates, query]);
  const pending = pendingPath.length > 0;
  const busy = disabled || pending;

  useEffect(() => {
    if (!open) return;
    setQuery("");
    setPendingPath("");
  }, [open]);

  const openProject = async (candidate: ProjectPickerCandidate) => {
    if (busy) return;
    setPendingPath(candidate.path);
    const accepted = await onOpenProject(candidate.path);
    if (accepted) onOpenChange(false);
    else setPendingPath("");
  };

  const browse = async () => {
    if (busy) return;
    setPendingPath("browse");
    const accepted = await onBrowse();
    if (accepted) onOpenChange(false);
    else setPendingPath("");
  };

  return (
    <Dialog
      open={open}
      onOpenChange={(next) => !pending && onOpenChange(next)}
      title={t("project.picker.title")}
      description={t("project.picker.description")}
      closeLabel={t("common.close")}
      icon={<FolderGit2 aria-hidden="true" className="size-4" />}
      initialFocus={search}
    >
      <div className="p-4">
        {disabled && (
          <p
            className="mb-3 rounded-[var(--radius)] border border-[color-mix(in_srgb,var(--warning)_28%,var(--border))] bg-[color-mix(in_srgb,var(--warning)_7%,transparent)] px-3 py-2 text-[0.8125rem] leading-5 text-[var(--foreground)]"
            role="status"
          >
            {t("project.picker.busy")}
          </p>
        )}
        <label className="relative block">
          <Search aria-hidden="true" className="absolute left-3 top-2.5 size-4 text-[var(--muted-foreground)]" />
          <input
            ref={search}
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder={t("project.picker.search")}
            aria-label={t("project.picker.search")}
            className="h-9 w-full rounded-md border bg-[var(--input)] pl-9 pr-3 text-sm outline-none focus:ring-2 focus:ring-[var(--ring)]"
          />
        </label>

        <div className="mt-4">
          <p className="mb-1 px-2 text-xs font-medium text-[var(--muted-foreground)]">
            {t("project.picker.current")}
          </p>
          <div className="flex min-h-12 items-center gap-2.5 rounded-lg border bg-[var(--accent)] px-3 py-2">
            <FolderGit2 aria-hidden="true" className="size-4 shrink-0 text-[var(--primary)]" />
            <span className="min-w-0 flex-1">
              <span className="block truncate text-sm font-medium">{current.name}</span>
              <span className="mt-0.5 block truncate text-xs text-[var(--muted-foreground)]">
                {current.branch || current.path}
              </span>
            </span>
            <Check aria-hidden="true" className="size-4 shrink-0 text-[var(--primary)]" />
          </div>
        </div>

        <div className="mt-4">
          <p className="mb-1 px-2 text-xs font-medium text-[var(--muted-foreground)]">
            {t("project.picker.recent")}
          </p>
          {filtered.length === 0 ? (
            <EmptyState
              icon={<Search aria-hidden="true" className="size-4" />}
              title={t("project.picker.empty")}
              description={t("session.search.emptyDescription")}
              compact
            />
          ) : (
            <div>
              {filtered.map((candidate) => (
                <button
                  key={candidate.path}
                  type="button"
                  disabled={busy}
                  title={candidate.path}
                  onClick={() => void openProject(candidate)}
                  className="flex min-h-12 w-full items-center gap-2.5 rounded-lg px-3 py-2 text-left outline-none transition-colors hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)] disabled:opacity-55"
                >
                  {pendingPath === candidate.path
                    ? <LoaderCircle aria-hidden="true" className="size-4 shrink-0 animate-spin text-[var(--primary)]" />
                    : <FolderGit2 aria-hidden="true" className="size-4 shrink-0 text-[var(--muted-foreground)]" />}
                  <span className="min-w-0 flex-1">
                    <span className="block truncate text-sm font-medium">{candidate.name}</span>
                    <span className="mt-0.5 block truncate text-xs text-[var(--muted-foreground)]">{candidate.path}</span>
                  </span>
                  <span className="shrink-0 text-xs text-[var(--muted-foreground)]">
                    {candidate.recent
                      ? sessionUpdatedLabel(i18n, candidate.updatedAt)
                      : t("project.picker.confirmation")}
                  </span>
                </button>
              ))}
            </div>
          )}
        </div>

        <div className="mt-4 border-t py-2">
          <Button className="w-full" variant="ghost" disabled={busy} onClick={() => void browse()}>
            {pendingPath === "browse"
              ? <LoaderCircle aria-hidden="true" className="size-4 animate-spin" />
              : <FolderOpen aria-hidden="true" className="size-4" />}
            {t("project.picker.browse")}
          </Button>
        </div>
      </div>
    </Dialog>
  );
}

function projectCandidates(
  currentPath: string,
  recentProjects: readonly RecentWorkspaceView[],
  projects: readonly ProjectView[],
): readonly ProjectPickerCandidate[] {
  const candidates = new Map<string, ProjectPickerCandidate>();
  for (const project of recentProjects) {
    if (workspacePathKey(project.path) === workspacePathKey(currentPath)) continue;
    candidates.set(workspacePathKey(project.path), {
      path: project.path,
      name: project.name,
      updatedAt: project.lastOpenedAt,
      recent: true,
    });
  }
  for (const project of projects) {
    const key = workspacePathKey(project.workspacePath);
    if (key === workspacePathKey(currentPath) || candidates.has(key)) continue;
    candidates.set(key, {
      path: project.workspacePath,
      name: project.name,
      updatedAt: project.updatedAt,
      recent: false,
    });
  }
  return Object.freeze([...candidates.values()]);
}
