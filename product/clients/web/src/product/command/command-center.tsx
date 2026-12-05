import type { PromptReference } from "@ohyusu/longo-app-client/prompt";
import { FileCode2, Folder, LoaderCircle, Search, SquareTerminal } from "lucide-react";
import { useEffect, useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from "react";
import type { CommandDefinition } from "@/foundation/commands/command-registry";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import { Dialog } from "@/foundation/ui/dialog";
import { cx } from "@/foundation/ui/cx";
import type { WorkspaceReferenceSearchView } from "@/product/composer/reference-picker-dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";
import {
  projectLocationQualifiers,
  sessionBranchLabel,
  SessionStatus,
  sessionStatusLabel,
  sessionUpdatedLabel,
  workspacePathKey,
} from "@/product/session/session-presentation";
import type {
  ProjectTaskSearchPageView,
  ProjectTaskSearchView,
} from "@/projection/app-projection-controller";
import { displayShortcut } from "@/foundation/commands/command-palette";

type SearchState = {
  readonly query: string;
  readonly status: "idle" | "loading" | "ready" | "failed";
  readonly tasks: readonly ProjectTaskSearchView[];
  readonly references: readonly PromptReference[];
};

type CommandCenterResult =
  | { readonly key: string; readonly kind: "command"; readonly command: CommandDefinition }
  | { readonly key: string; readonly kind: "task"; readonly task: ProjectTaskSearchView; readonly enabled: boolean; readonly locationQualifier: string | undefined }
  | { readonly key: string; readonly kind: "reference"; readonly reference: PromptReference };

type CommandCenterGroup = {
  readonly key: "actions" | "tasks" | "files";
  readonly label: string;
  readonly results: readonly CommandCenterResult[];
};

const EMPTY_SEARCH: SearchState = {
  query: "",
  status: "idle",
  tasks: [],
  references: [],
};

export function CommandCenter({
  registry,
  open,
  onOpenChange,
  recentTasks,
  searchTasks,
  searchReferences,
  canOpenOtherProjects,
  onOpenTask,
  onSelectReference,
}: {
  readonly registry: CommandRegistry;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly recentTasks: readonly ProjectTaskSearchView[];
  readonly searchTasks: (query: string) => Promise<ProjectTaskSearchPageView>;
  readonly searchReferences: (query: string) => Promise<WorkspaceReferenceSearchView>;
  readonly canOpenOtherProjects: boolean;
  readonly onOpenTask: (task: ProjectTaskSearchView) => void | Promise<void>;
  readonly onSelectReference: (reference: PromptReference) => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const input = useRef<HTMLInputElement>(null);
  const generation = useRef(0);
  const [query, setQuery] = useState("");
  const [activeKey, setActiveKey] = useState("");
  const [search, setSearch] = useState<SearchState>(EMPTY_SEARCH);
  const scope = commandCenterScope(query);
  const exactQuery = commandCenterQuery(query);

  useEffect(() => {
    if (!open) {
      generation.current += 1;
      setQuery("");
      setActiveKey("");
      setSearch(EMPTY_SEARCH);
      return;
    }
    if (exactQuery.length === 0 || scope === "actions") {
      generation.current += 1;
      setSearch(EMPTY_SEARCH);
      return;
    }
    const current = ++generation.current;
    setSearch((current) => ({ ...current, query: exactQuery, status: "loading" }));
    const timer = window.setTimeout(() => {
      const taskRequest = scope === "files"
        ? Promise.resolve<ProjectTaskSearchPageView>({ matches: [], totalMatches: 0, truncated: false })
        : searchTasks(exactQuery);
      const referenceRequest = searchReferences(exactQuery);
      void Promise.allSettled([taskRequest, referenceRequest]).then(([tasks, references]) => {
        if (generation.current !== current) return;
        if (references.status === "rejected" && (scope === "files" || tasks.status === "rejected")) {
          setSearch({ query: exactQuery, status: "failed", tasks: [], references: [] });
          return;
        }
        setSearch({
          query: exactQuery,
          status: "ready",
          tasks: tasks.status === "fulfilled" ? tasks.value.matches : [],
          references: references.status === "fulfilled" ? references.value.references : [],
        });
      });
    }, 140);
    return () => window.clearTimeout(timer);
  }, [exactQuery, open, scope, searchReferences, searchTasks]);

  const groups = useMemo<readonly CommandCenterGroup[]>(() => {
    const normalized = normalizeQuery(exactQuery);
    const matchingCommands = registry.list()
      .filter((command) => command.id !== "app.commandPalette" && command.id !== "session.search")
      .filter((command) => scope !== "files" && (normalized.length === 0
        || normalizeQuery(`${command.label} ${command.id}`).includes(normalized)));
    const visibleCommands = normalized.length === 0
      ? matchingCommands.filter((command) => command.enabled()).slice(0, 5)
      : matchingCommands;
    const commands = visibleCommands
      .map((command): CommandCenterResult => ({
        key: `command:${command.id}`,
        kind: "command",
        command,
      }));
    const taskSource = normalized.length === 0 ? recentTasks : search.query === exactQuery ? search.tasks : [];
    const taskLocationQualifiers = projectLocationQualifiers(
      taskSource.map((task) => ({ path: task.workspacePath, name: task.projectName })),
    );
    const tasks = scope === "actions" || scope === "files" ? [] : taskSource.slice(0, 10).map((task): CommandCenterResult => ({
      key: `task:${task.workspacePath}\u0000${task.session.id}`,
      kind: "task",
      task,
      enabled: task.current || canOpenOtherProjects,
      locationQualifier: taskLocationQualifiers.get(workspacePathKey(task.workspacePath)),
    }));
    const references = scope === "actions" || normalized.length === 0 || search.query !== exactQuery
      ? []
      : search.references
        .filter(isWorkspaceReference)
        .slice(0, 10)
        .map((reference): CommandCenterResult => ({
          key: `reference:${reference.id}`,
          kind: "reference",
          reference,
        }));
    return [
      ...(commands.length > 0 ? [{ key: "actions" as const, label: t("commandCenter.actions"), results: commands }] : []),
      ...(tasks.length > 0 ? [{ key: "tasks" as const, label: t(normalized.length === 0 ? "commandCenter.recentTasks" : "commandCenter.tasks"), results: tasks }] : []),
      ...(references.length > 0 ? [{ key: "files" as const, label: t("commandCenter.files"), results: references }] : []),
    ];
  }, [canOpenOtherProjects, exactQuery, recentTasks, registry, scope, search.query, search.references, search.tasks, t]);
  const results = groups.flatMap((group) => group.results);
  const enabledResults = results.filter(resultEnabled);
  const active = enabledResults.find((result) => result.key === activeKey) ?? enabledResults[0];

  useEffect(() => {
    if (active !== undefined && active.key !== activeKey) setActiveKey(active.key);
  }, [active, activeKey]);

  const execute = (result: CommandCenterResult | undefined) => {
    if (result === undefined || !resultEnabled(result)) return;
    onOpenChange(false);
    queueMicrotask(() => {
      if (result.kind === "command") void registry.execute(result.command.id);
      else if (result.kind === "task") void onOpenTask(result.task);
      else onSelectReference(result.reference);
    });
  };
  const move = (direction: -1 | 1) => {
    if (enabledResults.length === 0) return;
    const current = active === undefined ? -1 : enabledResults.findIndex((result) => result.key === active.key);
    const next = direction === 1
      ? (current + 1 + enabledResults.length) % enabledResults.length
      : (current - 1 + enabledResults.length) % enabledResults.length;
    const candidate = enabledResults[next];
    if (candidate === undefined) return;
    setActiveKey(candidate.key);
    requestAnimationFrame(() => document.getElementById(commandCenterOptionId(candidate.key))
      ?.scrollIntoView({ block: "nearest" }));
  };
  const onKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      move(event.key === "ArrowDown" ? 1 : -1);
    } else if (event.key === "Enter") {
      event.preventDefault();
      execute(active);
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={t("commandCenter.title")}
      description={t("commandCenter.description")}
      closeLabel={t("dialog.close")}
      initialFocus={input}
      icon={<Search className="size-4" aria-hidden="true" />}
    >
      <div className="border-b p-3">
        <label className="flex h-10 items-center gap-2 rounded-[var(--radius)] border bg-[var(--background)] px-3 focus-within:ring-2 focus-within:ring-[var(--ring)]">
          <Search className="size-4 shrink-0 text-[var(--muted-foreground)]" aria-hidden="true" />
          <input
            ref={input}
            value={query}
            onChange={(event) => {
              setQuery(event.target.value);
              setActiveKey("");
            }}
            onKeyDown={onKeyDown}
            role="combobox"
            aria-label={t("commandCenter.search")}
            aria-expanded="true"
            aria-controls="compileflow-command-center-results"
            aria-activedescendant={active === undefined ? undefined : commandCenterOptionId(active.key)}
            aria-autocomplete="list"
            placeholder={t("commandCenter.search")}
            autoComplete="off"
            spellCheck={false}
            className="min-w-0 flex-1 border-0 bg-transparent text-sm outline-none placeholder:text-[var(--muted-foreground)]"
          />
          <kbd className="rounded border bg-[var(--secondary)] px-1.5 py-0.5 text-[0.62rem] text-[var(--muted-foreground)]">{t("commandPalette.escape")}</kbd>
        </label>
        <div className="mt-2 flex items-center gap-3 px-1 text-xs text-[var(--muted-foreground)]">
          <span><kbd className="font-mono">{t("commandCenter.actionsPrefix")}</kbd> {t("commandCenter.actionsOnly")}</span>
          <span><kbd className="font-mono">{t("commandCenter.filesPrefix")}</kbd> {t("commandCenter.filesOnly")}</span>
          {search.status === "loading" && exactQuery.length > 0 && (
            <span className="ml-auto inline-flex items-center gap-1" role="status">
              <LoaderCircle className="size-3 animate-spin" aria-hidden="true" />
              {t("commandCenter.searching")}
            </span>
          )}
        </div>
      </div>
      <div
        id="compileflow-command-center-results"
        role="listbox"
        aria-label={t("commandCenter.results")}
        aria-busy={search.status === "loading"}
        className="max-h-[min(27rem,58dvh)] overflow-y-auto p-2"
      >
        {groups.length === 0 ? (
          <p className="m-0 px-3 py-9 text-center text-sm text-[var(--muted-foreground)]">
            {search.status === "failed" ? t("commandCenter.failed") : t("commandCenter.empty")}
          </p>
        ) : groups.map((group) => (
          <section key={group.key} role="group" aria-label={group.label} className="pb-1.5 last:pb-0">
            <div aria-hidden="true" className="px-2 py-1.5 text-xs font-medium text-[var(--muted-foreground)]">
              {group.label}
            </div>
            {group.results.map((result) => (
              <CommandCenterRow
                key={result.key}
                result={result}
                active={result.key === active?.key}
                onActive={() => {
                  if (resultEnabled(result)) setActiveKey(result.key);
                }}
                onExecute={() => execute(result)}
              />
            ))}
          </section>
        ))}
      </div>
    </Dialog>
  );
}

function CommandCenterRow({
  result,
  active,
  onActive,
  onExecute,
}: {
  readonly result: CommandCenterResult;
  readonly active: boolean;
  readonly onActive: () => void;
  readonly onExecute: () => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const enabled = resultEnabled(result);
  let icon: ReactNode;
  let title: string;
  let description: string | undefined;
  let trailing: ReactNode;
  if (result.kind === "command") {
    icon = <SquareTerminal className="size-4" aria-hidden="true" />;
    title = result.command.label;
    trailing = result.command.shortcut === undefined ? undefined : (
      <kbd className="shrink-0 rounded border bg-[var(--secondary)] px-1.5 py-0.5 text-[0.62rem] text-[var(--muted-foreground)]">
        {displayShortcut(result.command.shortcut)}
      </kbd>
    );
  } else if (result.kind === "task") {
    icon = <SessionStatus session={result.task.session} />;
    title = result.task.session.title || t("session.untitled");
    const branch = sessionBranchLabel(i18n, result.task.session);
    description = `${result.task.projectName}${result.locationQualifier === undefined ? "" : ` (${result.locationQualifier})`}${branch.length > 0 ? ` · ${branch}` : ""} · ${sessionStatusLabel(t, result.task.session)}`;
    trailing = <time className="shrink-0 text-xs tabular-nums text-[var(--muted-foreground)]" dateTime={result.task.session.updatedAt}>{sessionUpdatedLabel(i18n, result.task.session.updatedAt)}</time>;
  } else {
    icon = result.reference.type === "directory"
      ? <Folder className="size-4" aria-hidden="true" />
      : <FileCode2 className="size-4" aria-hidden="true" />;
    title = result.reference.label;
    description = referenceDescription(result.reference);
    trailing = undefined;
  }
  return (
    <button
      id={commandCenterOptionId(result.key)}
      type="button"
      role="option"
      aria-label={title}
      aria-selected={active}
      aria-disabled={!enabled}
      disabled={!enabled}
      onMouseMove={onActive}
      onClick={onExecute}
      className={cx(
        "flex min-h-11 w-full items-center gap-2.5 rounded-[var(--radius)] px-2.5 py-2 text-left outline-none transition-colors",
        active && enabled ? "bg-[var(--accent)]" : "hover:bg-[var(--accent)]/55",
        !enabled && "opacity-45",
        "focus-visible:ring-2 focus-visible:ring-[var(--ring)]",
      )}
    >
      <span className="grid size-5 shrink-0 place-items-center text-[var(--muted-foreground)]">{icon}</span>
      <span className="min-w-0 flex-1">
        <span className="block truncate text-[0.8125rem] font-medium">{title}</span>
        {description !== undefined && <span className="mt-0.5 block truncate text-xs text-[var(--muted-foreground)]">{description}</span>}
        {!enabled && result.kind === "task" && (
          <span className="mt-0.5 block text-xs text-[var(--muted-foreground)]">{t("commandCenter.desktopOnly")}</span>
        )}
      </span>
      {trailing}
    </button>
  );
}

function commandCenterScope(query: string): "all" | "actions" | "files" {
  const trimmed = query.trimStart();
  if (trimmed.startsWith(">")) return "actions";
  if (trimmed.startsWith("@")) return "files";
  return "all";
}

function commandCenterQuery(query: string): string {
  const trimmed = query.trim();
  return trimmed.startsWith(">") || trimmed.startsWith("@")
    ? trimmed.slice(1).trim()
    : trimmed;
}

function normalizeQuery(value: string): string {
  return value.trim().toLocaleLowerCase().replace(/\s+/gu, " ");
}

function resultEnabled(result: CommandCenterResult): boolean {
  if (result.kind === "command") return result.command.enabled();
  if (result.kind === "task") return result.enabled;
  return true;
}

function isWorkspaceReference(reference: PromptReference): boolean {
  return reference.type === "file" || reference.type === "directory" || reference.type === "symbol";
}

function referenceDescription(reference: PromptReference): string | undefined {
  if (reference.type === "file" || reference.type === "directory" || reference.type === "symbol") {
    return reference.path;
  }
  return undefined;
}

function commandCenterOptionId(key: string): string {
  return `compileflow-command-center-${key.replaceAll(/[^a-zA-Z0-9_-]/gu, "-")}`;
}
