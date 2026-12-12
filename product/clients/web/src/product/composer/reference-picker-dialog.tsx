import type { PromptReference } from "@ohyusu/longo-app-client/prompt";
import { AlertTriangle, File, Folder, Plus, Search, Sparkles } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { Dialog } from "@/foundation/ui/dialog";
import { DiagnosticDisclosure } from "@/product/errors/diagnostic-disclosure";
import { boundedTechnicalEvidence, technicalFailureEvidence } from "@/product/errors/technical-evidence";
import { useProductI18n } from "@/product/i18n/product-i18n";

export interface WorkspaceReferenceSearchView {
  readonly references: readonly PromptReference[];
  readonly coverage: "COMPLETE" | "PARTIAL";
  readonly totalMatches: number;
  readonly truncated: boolean;
  readonly truncationReasons: readonly string[];
}

export interface WorkspaceFilePreviewView {
  readonly referenceId: string;
  readonly path: string;
  readonly sha256: string;
  readonly totalBytes: number;
  readonly startLine: number;
  readonly endLine: number;
  readonly totalLines: number;
  readonly truncated: boolean;
  readonly content: string;
}

export type ReferenceSearchScope = "all" | "workspace" | "skill";

type CatalogPromptReference = Extract<
  PromptReference,
  { readonly type: "file" | "directory" | "skill" }
>;

export function ReferencePickerDialog({
  open,
  onOpenChange,
  search,
  preview,
  onSelect,
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly search: (
    query: string,
    scope?: ReferenceSearchScope,
  ) => Promise<WorkspaceReferenceSearchView>;
  readonly preview: (reference: PromptReference) => Promise<WorkspaceFilePreviewView>;
  readonly onSelect: (reference: PromptReference) => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const [query, setQuery] = useState("");
  const [result, setResult] = useState<WorkspaceReferenceSearchView>(emptyResult);
  const [selected, setSelected] = useState<CatalogPromptReference>();
  const [filePreview, setFilePreview] = useState<WorkspaceFilePreviewView>();
  const [previewStatus, setPreviewStatus] = useState("");
  const [previewEvidence, setPreviewEvidence] = useState("");
  const [status, setStatus] = useState("");
  const [searching, setSearching] = useState(false);
  const generation = useRef(0);
  const previewGeneration = useRef(0);

  useEffect(() => {
    const current = ++generation.current;
    previewGeneration.current++;
    if (!open) {
      setQuery("");
      setResult(emptyResult);
      setSelected(undefined);
      setFilePreview(undefined);
      setPreviewStatus("");
      setPreviewEvidence("");
      setStatus(t("reference.prompt"));
      setSearching(false);
      return;
    }
    const exact = query.trim();
    if (exact.length === 0) {
      setResult(emptyResult);
      setSelected(undefined);
      setFilePreview(undefined);
      setPreviewStatus("");
      setPreviewEvidence("");
      setStatus(t("reference.prompt"));
      setSearching(false);
      return;
    }

    setSelected(undefined);
    setFilePreview(undefined);
    setPreviewStatus("");
    setPreviewEvidence("");
    setResult(emptyResult);
    setStatus(t("reference.searching"));
    setSearching(true);
    const timer = window.setTimeout(() => {
      void search(exact).then((found) => {
        if (current !== generation.current) return;
        setSearching(false);
        setResult(found);
        setSelected(undefined);
        setFilePreview(undefined);
        setPreviewStatus("");
        setPreviewEvidence("");
        if (found.references.length === 0) {
          setStatus(found.coverage === "PARTIAL"
            ? t("reference.partialNoResult")
            : t("reference.noResult"));
        } else {
          setStatus(t("reference.resultCount", { count: found.references.length })
            + (found.truncated ? ` · ${t("reference.atLeast", { count: found.totalMatches })} · ${t("reference.truncated")}` : "")
            + (found.coverage === "PARTIAL" ? ` · ${t("reference.partial")}` : ""));
        }
      }).catch(() => {
        if (current !== generation.current) return;
        setSearching(false);
        setStatus(t("reference.failed"));
      });
    }, 120);
    return () => {
      window.clearTimeout(timer);
      if (generation.current === current) generation.current++;
      previewGeneration.current++;
    };
  }, [open, query, search, t]);

  const inspect = (reference: CatalogPromptReference) => {
    setSelected(reference);
    setFilePreview(undefined);
    setPreviewEvidence("");
    const current = ++previewGeneration.current;
    if (reference.type === "directory") {
      setPreviewStatus(t("reference.directory"));
      return;
    }
    if (reference.type === "skill") {
      setPreviewStatus(
        `${t(reference.scope === "PROJECT" ? "reference.skill.project" : "reference.skill.user")} · ${reference.version ?? t("reference.skill.contentAddressed")}`,
      );
      return;
    }
    setPreviewStatus(t("reference.previewing"));
    void preview(reference).then((loaded) => {
      if (current !== previewGeneration.current) return;
      setFilePreview(loaded);
      setPreviewEvidence("");
      setPreviewStatus(loaded.truncated
        ? t("reference.previewBounded", { start: loaded.startLine, end: loaded.endLine, total: loaded.totalLines })
        : t("reference.previewComplete", {
            lines: new Intl.NumberFormat(i18n.locale).format(loaded.totalLines),
            bytes: new Intl.NumberFormat(i18n.locale).format(loaded.totalBytes),
          }));
    }).catch((cause) => {
      if (current !== previewGeneration.current) return;
      setPreviewStatus(cause instanceof Error
        ? t("reference.previewFailed")
        : t("reference.previewRejected"));
      setPreviewEvidence(technicalFailureEvidence(cause));
    });
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={t("reference.title")}
      description={t("reference.description")}
      closeLabel={t("dialog.close")}
      icon={<Search className="size-4" />}
    >
      <div className="grid gap-3 p-4">
        <label className="relative block">
          <Search className="pointer-events-none absolute left-3 top-2.5 size-4 text-[var(--muted-foreground)]" />
          <input
            autoFocus
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder={t("reference.placeholder")}
            maxLength={256}
            className="h-9 w-full rounded-md border bg-[var(--input)] pl-9 pr-3 text-sm outline-none focus:border-[var(--primary)]"
          />
        </label>
        <p className="m-0 text-xs text-[var(--muted-foreground)]" role="status">
          {status}
        </p>
        {result.coverage === "PARTIAL" && (
          <div className="flex gap-2 rounded-md border border-[var(--warning)]/30 bg-[var(--warning)]/5 px-2.5 py-2 text-xs text-[var(--warning)]">
            <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
            <div className="min-w-0">
              <span>{t("reference.coverageWarning")}</span>
              {result.truncationReasons.length > 0 && (
                <DiagnosticDisclosure
                  evidence={boundedTechnicalEvidence(result.truncationReasons.join("\n"))}
                  className="mt-1"
                />
              )}
            </div>
          </div>
        )}
        <div
          className="max-h-[14rem] overflow-y-auto rounded-lg border"
          role="listbox"
          aria-label={t("reference.candidates")}
          aria-busy={searching}
        >
          {result.references.map((reference) => {
            if (reference.type !== "file" && reference.type !== "directory" && reference.type !== "skill") return null;
            const Icon = reference.type === "file"
              ? File
              : reference.type === "directory" ? Folder : Sparkles;
            const active = selected?.id === reference.id;
            return (
              <button
                key={reference.id}
                type="button"
                role="option"
                aria-selected={active}
                onClick={() => inspect(reference)}
                className={`flex w-full items-start gap-3 border-b px-3 py-2.5 text-left last:border-b-0 hover:bg-[var(--accent)] focus:bg-[var(--accent)] focus:outline-none ${active ? "bg-[var(--secondary)]" : ""}`}
              >
                <Icon className="mt-0.5 size-4 shrink-0 text-[var(--primary)]" />
                <span className="min-w-0">
                  <span className="block truncate text-xs font-medium">{reference.label}</span>
                  <span className="mt-0.5 block truncate font-mono text-xs text-[var(--muted-foreground)]">
                    {reference.type === "skill"
                      ? `${t(reference.scope === "PROJECT" ? "reference.skill.project" : "reference.skill.user")} · ${reference.description ?? reference.skillId}`
                      : reference.path}
                  </span>
                </span>
              </button>
            );
          })}
        </div>
        {selected !== undefined && (
          <section className="overflow-hidden rounded-lg border bg-black/15" aria-label={t("reference.details")}>
            <div className="flex items-center gap-2 border-b px-3 py-2 text-xs">
              {selected.type === "file"
                ? <File className="size-3.5 text-[var(--primary)]" />
                : selected.type === "directory"
                  ? <Folder className="size-3.5 text-[var(--primary)]" />
                  : <Sparkles className="size-3.5 text-[var(--primary)]" />}
              <span className="min-w-0 flex-1 truncate font-mono">
                {selected.type === "skill" ? selected.skillId : selected.path}
              </span>
            </div>
            <p className="m-0 border-b px-3 py-1.5 text-xs text-[var(--muted-foreground)]" role="status">
              {previewStatus}
            </p>
            {previewEvidence.length > 0 && (
              <div className="border-b px-3 py-2">
                <DiagnosticDisclosure evidence={previewEvidence} />
              </div>
            )}
            {filePreview !== undefined && (
              <pre className="m-0 max-h-[12rem] overflow-auto p-3 text-[0.7rem] leading-5"><code>{filePreview.content}</code></pre>
            )}
            {selected.type === "skill" && (
              <p className="m-0 px-3 py-2 text-xs leading-5 text-[var(--muted-foreground)]">
                {selected.description}
              </p>
            )}
          </section>
        )}
        <div className="flex justify-end gap-2">
          <Button type="button" variant="ghost" onClick={() => onOpenChange(false)}>
            {t("reference.cancel")}
          </Button>
          <Button
            type="button"
            disabled={selected === undefined}
            onClick={() => selected !== undefined && onSelect(selected)}
          >
            <Plus className="size-3.5" />
            {t("reference.add")}
          </Button>
        </div>
      </div>
    </Dialog>
  );
}

const emptyResult: WorkspaceReferenceSearchView = {
  references: [],
  coverage: "COMPLETE",
  totalMatches: 0,
  truncated: false,
  truncationReasons: [],
};
