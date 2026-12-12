import type {
  PromptReference,
} from "@ohyusu/longo-app-client/prompt";
import type { ChangeFileView } from "@ohyusu/longo-app-client/projection";
import { AlertTriangle, ExternalLink, File, Folder, FolderSearch, LoaderCircle, Plus, Search } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import type { WorkspaceFileLink } from "@/foundation/markdown/workspace-file-link";
import { Button } from "@/foundation/ui/button";
import { DiagnosticCopyAction } from "@/product/errors/diagnostic-copy-action";
import { technicalFailureEvidence } from "@/product/errors/technical-evidence";
import type {
  WorkspaceFilePreviewView,
  WorkspaceReferenceSearchView,
} from "@/product/composer/reference-picker-dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";

type WorkspaceReference = Extract<PromptReference, { readonly type: "file" | "directory" }>;

export function WorkspaceFilesView({
  changes,
  search,
  preview,
  fileTarget,
  openFile,
  onOpenChange,
  onAddReference,
  onRevealPath,
  onOpenExternalEditor,
}: {
  readonly changes: readonly ChangeFileView[];
  readonly search: (query: string, scope: "workspace") => Promise<WorkspaceReferenceSearchView>;
  readonly preview: (reference: PromptReference) => Promise<WorkspaceFilePreviewView>;
  readonly fileTarget?: WorkspaceFileLink;
  readonly openFile?: (target: WorkspaceFileLink) => Promise<WorkspaceFilePreviewView>;
  readonly onOpenChange: (path: string) => void;
  readonly onAddReference?: (reference: PromptReference) => void;
  readonly onRevealPath?: (path: string) => Promise<void>;
  readonly onOpenExternalEditor?: (path: string) => Promise<void>;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const [query, setQuery] = useState("");
  const [result, setResult] = useState<WorkspaceReferenceSearchView>(emptySearch);
  const [searchState, setSearchState] = useState<"idle" | "loading" | "ready" | "failed">("idle");
  const [selected, setSelected] = useState<WorkspaceReference>();
  const [filePreview, setFilePreview] = useState<WorkspaceFilePreviewView>();
  const [previewState, setPreviewState] = useState<"idle" | "loading" | "ready" | "failed">("idle");
  const [addedReferenceId, setAddedReferenceId] = useState("");
  const [revealState, setRevealState] = useState<"idle" | "loading" | "success" | "failed">("idle");
  const [revealFailure, setRevealFailure] = useState("");
  const [revealFailureEvidence, setRevealFailureEvidence] = useState("");
  const [openState, setOpenState] = useState<"idle" | "loading" | "success" | "failed">("idle");
  const [openFailure, setOpenFailure] = useState("");
  const [openFailureEvidence, setOpenFailureEvidence] = useState("");
  const searchGeneration = useRef(0);
  const previewGeneration = useRef(0);
  const [activeTarget, setActiveTarget] = useState<WorkspaceFileLink>();

  const resetPreview = useCallback(() => {
    previewGeneration.current++;
    setSelected(undefined);
    setFilePreview(undefined);
    setPreviewState("idle");
    setAddedReferenceId("");
    setRevealState("idle");
    setRevealFailure("");
    setRevealFailureEvidence("");
    setOpenState("idle");
    setOpenFailure("");
    setOpenFailureEvidence("");
  }, []);

  useEffect(() => () => {
    searchGeneration.current++;
    previewGeneration.current++;
  }, []);

  useEffect(() => {
    const exact = query.trim();
    const current = ++searchGeneration.current;
    if (exact.length === 0) {
      setResult(emptySearch);
      setSearchState("idle");
      return;
    }
    resetPreview();
    setResult(emptySearch);
    setSearchState("loading");
    const timer = window.setTimeout(() => {
      void search(exact, "workspace").then((found) => {
        if (current !== searchGeneration.current) return;
        setResult({
          ...found,
          references: found.references.filter((reference) =>
            reference.type === "file" || reference.type === "directory"),
        });
        setSearchState("ready");
      }).catch(() => {
        if (current !== searchGeneration.current) return;
        setResult(emptySearch);
        setSearchState("failed");
      });
    }, 120);
    return () => {
      window.clearTimeout(timer);
      searchGeneration.current++;
    };
  }, [query, resetPreview, search]);

  const openTarget = useCallback((target: WorkspaceFileLink) => {
    if (openFile === undefined) return;
    resetPreview();
    setActiveTarget(target);
    setQuery("");
    setPreviewState("loading");
    const current = previewGeneration.current;
    void openFile(target).then((loaded) => {
      if (current !== previewGeneration.current) return;
      setSelected({ type: "file", id: loaded.referenceId, path: loaded.path,
        label: loaded.path.split("/").at(-1) ?? loaded.path });
      setFilePreview(loaded);
      setPreviewState("ready");
    }).catch(() => {
      if (current === previewGeneration.current) setPreviewState("failed");
    });
  }, [openFile, resetPreview]);

  useEffect(() => {
    if (fileTarget !== undefined) openTarget(fileTarget);
    return () => { previewGeneration.current++; };
  }, [fileTarget, openTarget]);

  const inspect = (reference: WorkspaceReference) => {
    setActiveTarget(undefined);
    setSelected(reference);
    setAddedReferenceId("");
    setFilePreview(undefined);
    setRevealState("idle");
    setRevealFailure("");
    setRevealFailureEvidence("");
    setOpenState("idle");
    setOpenFailure("");
    setOpenFailureEvidence("");
    const current = ++previewGeneration.current;
    if (reference.type === "directory") {
      setPreviewState("idle");
      return;
    }
    setPreviewState("loading");
    void preview(reference).then((loaded) => {
      if (current !== previewGeneration.current) return;
      setFilePreview(loaded);
      setPreviewState("ready");
    }).catch(() => {
      if (current !== previewGeneration.current) return;
      setPreviewState("failed");
    });
  };

  const references = result.references.filter((reference): reference is WorkspaceReference =>
    reference.type === "file" || reference.type === "directory");
  return (
    <div className="flex min-h-full flex-col" data-workspace-files-view>
      <div className="shrink-0 border-b p-3">
        <label className="relative block">
          <Search className="pointer-events-none absolute left-3 top-2.5 size-4 text-[var(--muted-foreground)]" />
          <input
            value={query}
            onChange={(event) => {
              resetPreview();
              setActiveTarget(undefined);
              setQuery(event.target.value);
            }}
            placeholder={t("review.files.searchPlaceholder")}
            aria-label={t("review.files.search")}
            maxLength={256}
            className="h-9 w-full rounded-md border bg-[var(--input)] pl-9 pr-3 text-sm outline-none focus:border-[var(--primary)]"
          />
        </label>
        <p className="mb-0 mt-2 text-xs leading-5 text-[var(--muted-foreground)]" role="status">
          {searchStatus(searchState, references.length, result, i18n)}
        </p>
      </div>

      {query.trim().length === 0 && activeTarget === undefined ? (
        <div className="min-h-0 flex-1 overflow-auto p-3">
          <p className="m-0 text-xs font-semibold uppercase tracking-[0.11em]">
            {t("review.files.changed")}
          </p>
          <p className="mb-3 mt-1 text-xs leading-5 text-[var(--muted-foreground)]">
            {t("review.files.searchHelp")}
          </p>
          {changes.length === 0 ? (
            <p className="m-0 rounded-lg border bg-[var(--card)] p-3 text-xs text-[var(--muted-foreground)]">
              {t("review.files.noChanged")}
            </p>
          ) : changes.map((change) => (
            <button
              key={change.path}
              type="button"
              onClick={() => onOpenChange(change.path)}
              className="mb-1 flex w-full items-center gap-2 rounded-md border px-2.5 py-2 text-left text-xs outline-none hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
            >
              <File className="size-3.5 shrink-0 text-[var(--primary)]" />
              <span className="min-w-0 flex-1 truncate">{change.path}</span>
            </button>
          ))}
        </div>
      ) : (
        <div className="flex min-h-0 flex-1 flex-col">
          {result.coverage === "PARTIAL" || result.truncated ? (
            <div className="flex shrink-0 gap-2 border-b border-[var(--warning)]/25 bg-[var(--warning)]/5 px-3 py-2 text-xs text-[var(--warning)]">
              <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
              <span>{t("review.files.partial")}</span>
            </div>
          ) : null}
          <div className="max-h-[13rem] shrink-0 overflow-y-auto border-b" role="listbox" aria-label={t("review.files.results")}>
            {references.map((reference) => {
              const Icon = reference.type === "directory" ? Folder : File;
              return (
                <button
                  key={reference.id}
                  type="button"
                  role="option"
                  aria-selected={selected?.id === reference.id}
                  onClick={() => inspect(reference)}
                  className={`flex w-full items-start gap-2.5 border-b px-3 py-2 text-left outline-none last:border-b-0 hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)] ${selected?.id === reference.id ? "bg-[var(--secondary)]" : ""}`}
                >
                  <Icon className="mt-0.5 size-3.5 shrink-0 text-[var(--primary)]" />
                  <span className="min-w-0 flex-1">
                    <span className="block truncate text-xs font-medium">{reference.label}</span>
                    <span className="mt-0.5 block truncate font-mono text-xs text-[var(--muted-foreground)]">{reference.path}</span>
                  </span>
                </button>
              );
            })}
          </div>
          {selected !== undefined || activeTarget !== undefined ? (
            <section className="flex min-h-0 flex-1 flex-col" aria-label={t("review.files.preview")}>
              <div className="flex shrink-0 items-center gap-2 border-b px-3 py-2">
                <span className="min-w-0 flex-1 truncate font-mono text-xs">{selected?.path ?? activeTarget?.path}</span>
                {onOpenExternalEditor !== undefined && selected?.type === "file" ? (
                  <Button
                    variant="ghost"
                    size="icon"
                    disabled={openState === "loading" || revealState === "loading"}
                    aria-label={t("review.files.openLocationPath", { path: selected.path })}
                    title={t("review.files.openExternal")}
                    onClick={() => {
                      setOpenState("loading");
                      setOpenFailure("");
                      setOpenFailureEvidence("");
                      setRevealState("idle");
                      const current = previewGeneration.current;
                      void onOpenExternalEditor(selected.path).then(() => {
                        if (current !== previewGeneration.current) return;
                        setOpenState("success");
                      }).catch((cause: unknown) => {
                        if (current !== previewGeneration.current) return;
                        setOpenState("failed");
                        setOpenFailure(t("review.files.openExternalFailed"));
                        setOpenFailureEvidence(technicalFailureEvidence(cause));
                      });
                    }}
                  >
                    {openState === "loading"
                      ? <LoaderCircle className="size-3.5 animate-spin" />
                      : <ExternalLink className="size-3.5" />}
                  </Button>
                ) : null}
                {onRevealPath !== undefined && selected !== undefined ? (
                  <Button
                    variant="ghost"
                    size="icon"
                    disabled={revealState === "loading"}
                    aria-label={t("review.files.revealPath", { path: selected.path })}
                    title={t("review.files.reveal")}
                    onClick={() => {
                      setRevealState("loading");
                      setRevealFailure("");
                      setRevealFailureEvidence("");
                      setOpenState("idle");
                      const current = previewGeneration.current;
                      void onRevealPath(selected.path).then(() => {
                        if (current !== previewGeneration.current) return;
                        setRevealState("success");
                      }).catch((cause: unknown) => {
                        if (current !== previewGeneration.current) return;
                        setRevealState("failed");
                        setRevealFailure(t("review.files.revealFailed"));
                        setRevealFailureEvidence(technicalFailureEvidence(cause));
                      });
                    }}
                  >
                    {revealState === "loading"
                      ? <LoaderCircle className="size-3.5 animate-spin" />
                      : <FolderSearch className="size-3.5" />}
                  </Button>
                ) : null}
                {selected !== undefined && onAddReference !== undefined ? <Button
                  size="sm"
                  onClick={() => {
                    onAddReference(selected);
                    setAddedReferenceId(selected.id);
                  }}
                >
                  <Plus className="size-3.5" />
                  {addedReferenceId === selected.id
                    ? t("review.files.added")
                    : t("review.files.addContext")}
                </Button> : null}
              </div>
              {revealState !== "idle" ? (
                <div
                  className={`m-0 shrink-0 border-b px-3 py-1.5 text-[0.65rem] ${revealState === "failed" ? "text-[var(--warning)]" : "text-[var(--muted-foreground)]"}`}
                  role="status"
                >
                  <span>{revealState === "loading"
                    ? t("review.files.revealing")
                    : revealState === "success"
                      ? t("review.files.revealed")
                      : revealFailure}</span>
                  {revealState === "failed" && revealFailureEvidence.length > 0
                    ? <DiagnosticCopyAction evidence={revealFailureEvidence} className="ml-2 inline-flex" /> : null}
                </div>
              ) : null}
              {openState !== "idle" ? (
                <div
                  className={`m-0 shrink-0 border-b px-3 py-1.5 text-[0.65rem] ${openState === "failed" ? "text-[var(--warning)]" : "text-[var(--muted-foreground)]"}`}
                  role="status"
                >
                  <span>{openState === "loading"
                    ? t("review.files.openingExternal")
                    : openState === "success"
                      ? t("review.files.openedExternal")
                      : openFailure}</span>
                  {openState === "failed" && openFailureEvidence.length > 0
                    ? <DiagnosticCopyAction evidence={openFailureEvidence} className="ml-2 inline-flex" /> : null}
                </div>
              ) : null}
              {selected?.type === "directory" ? (
                <p className="m-0 p-3 text-xs leading-5 text-[var(--muted-foreground)]">{t("reference.directory")}</p>
              ) : previewState === "loading" ? (
                <div className="flex items-center gap-2 p-3 text-xs text-[var(--muted-foreground)]">
                  <LoaderCircle className="size-3.5 animate-spin" />
                  {t("reference.previewing")}
                </div>
              ) : previewState === "failed" ? (
                <div className="p-3 text-xs text-[var(--warning)]" role="status">
                  <p>{t("reference.previewRejected")}</p>
                  <Button variant="secondary" onClick={() => {
                    if (activeTarget !== undefined) openTarget(activeTarget);
                    else if (selected !== undefined) inspect(selected);
                  }}>{t("reference.previewRetry")}</Button>
                </div>
              ) : filePreview !== undefined ? (
                filePreview.startLine > filePreview.totalLines && activeTarget !== undefined ? (
                  <div className="p-3 text-xs text-[var(--muted-foreground)]" role="status">
                    <p>{t("reference.lineMissing", { line: activeTarget.startLine, total: filePreview.totalLines })}</p>
                    <Button variant="secondary" onClick={() => openTarget({ ...activeTarget, startLine: 1 })}>
                      {t("reference.previewFromStart")}
                    </Button>
                  </div>
                ) : <>
                  <p className="m-0 shrink-0 border-b px-3 py-1.5 text-[0.65rem] text-[var(--muted-foreground)]">
                    {filePreview.truncated
                      ? t("reference.previewBounded", { start: filePreview.startLine, end: filePreview.endLine, total: filePreview.totalLines })
                      : t("reference.previewComplete", { lines: filePreview.totalLines, bytes: filePreview.totalBytes })}
                  </p>
                  <pre className="m-0 min-h-0 flex-1 overflow-auto whitespace-pre-wrap break-words p-3 font-mono text-[0.68rem] leading-5"><code>{filePreview.content}</code></pre>
                </>
              ) : null}
            </section>
          ) : null}
        </div>
      )}
    </div>
  );
}

function searchStatus(
  state: "idle" | "loading" | "ready" | "failed",
  count: number,
  result: WorkspaceReferenceSearchView,
  i18n: ReturnType<typeof useProductI18n>,
): string {
  if (state === "idle") return "";
  if (state === "loading") return i18n.t("reference.searching");
  if (state === "failed") return i18n.t("reference.failed");
  if (count === 0) return result.coverage === "PARTIAL"
    ? i18n.t("reference.partialNoResult")
    : i18n.t("reference.noResult");
  return i18n.t("reference.resultCount", { count });
}

const emptySearch: WorkspaceReferenceSearchView = {
  references: [],
  coverage: "COMPLETE",
  totalMatches: 0,
  truncated: false,
  truncationReasons: [],
};
