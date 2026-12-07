import { PatchDiff, WorkerPoolContextProvider } from "@pierre/diffs/react";
import { getFiletypeFromFileName, preloadHighlighter, type FileDiffMetadata, type SelectedLineRange } from "@pierre/diffs";
import DiffWorker from "@pierre/diffs/worker/worker.js?worker";
import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import type {
  DiffLineAnnotationView,
  DiffLineRange,
  DiffLineSide,
} from "./diff-view";
import {
  PIERRE_AST_CACHE_ENTRIES,
  PIERRE_DIFF_WORKERS,
  PIERRE_MAX_TOKENIZED_LINES,
  shouldUsePierreWorker,
} from "./pierre-worker-budget";

const ACCESSIBLE_DIFF_THEMES = {
  dark: "github-dark-high-contrast",
  light: "github-light-high-contrast",
} as const;

export default function PierreDiffRenderer({
  patch,
  pendingFallback,
  className,
  commentLabel,
  annotation,
  selectedLines,
  onSelectedLinesChange,
}: {
  readonly patch: string;
  readonly pendingFallback: ReactNode;
  readonly className?: string;
  readonly commentLabel?: string;
  readonly annotation?: DiffLineAnnotationView;
  readonly selectedLines?: DiffLineRange | null;
  readonly onSelectedLinesChange?: (range: DiffLineRange | null) => void;
}) {
  const container = useRef<HTMLDivElement>(null);
  const [rendered, setRendered] = useState(false);
  const [highlightError, setHighlightError] = useState<Error>();
  const theme = useResolvedDiffTheme();
  const poolOptions = useMemo(() => ({
    workerFactory: () => new DiffWorker(),
    poolSize: PIERRE_DIFF_WORKERS,
    totalASTLRUCacheSize: PIERRE_AST_CACHE_ENTRIES,
  }), []);
  const highlighterOptions = useMemo(() => ({
    theme: ACCESSIBLE_DIFF_THEMES,
    lineDiffType: "word-alt" as const,
    tokenizeMaxLineLength: 2_000,
    maxLineDiffLength: 2_000,
    langs: ["java", "typescript", "tsx", "json", "xml", "yaml", "shellscript"],
  }), []);
  const pierreSelection = selectedLines === undefined
    ? undefined
    : selectedLines === null
      ? null
      : toPierreSelection(selectedLines);
  const interactive = onSelectedLinesChange !== undefined && selectedLines == null;
  const onLineSelected = useCallback((range: SelectedLineRange | null) => {
    onSelectedLinesChange?.(range === null
      ? null
      : fromPierreSelection(normalizePierreSelection(container.current, range)));
  }, [onSelectedLinesChange]);
  const useWorker = shouldUsePierreWorker(patch);
  const markRendered = useCallback((
    node: HTMLElement,
    instance: { fileDiff: FileDiffMetadata | undefined; rerender(): void },
    phase: string,
  ) => {
    if (phase === "unmount") return;
    const hasLines = () => node.shadowRoot?.querySelector("[data-line]") != null;
    if (hasLines()) {
      setRendered(true);
      return;
    }
    if (phase !== "mount" || useWorker || instance.fileDiff === undefined) return;
    // A cold local highlighter can hydrate an empty <pre> before its grammar is ready.
    const language = instance.fileDiff.lang ?? getFiletypeFromFileName(instance.fileDiff.name);
    void preloadHighlighter({ themes: Object.values(ACCESSIBLE_DIFF_THEMES), langs: [language] })
      .then(() => {
        if (node.isConnected && !hasLines()) instance.rerender();
      })
      .catch((cause: unknown) => {
        if (node.isConnected) setHighlightError(cause instanceof Error ? cause : new Error(String(cause)));
      });
  }, [useWorker]);
  if (highlightError !== undefined) throw highlightError;

  const diff = (
    <PatchDiff
      patch={patch}
      disableWorkerPool={!useWorker}
      {...(annotation === undefined ? {} : {
        lineAnnotations: [{
          side: toPierreSide(annotation.side),
          lineNumber: annotation.line,
          metadata: annotation,
        }],
        renderAnnotation: () => annotation.content,
      })}
      {...(className === undefined ? {} : { className })}
      {...(pierreSelection === undefined ? {} : { selectedLines: pierreSelection })}
      {...(!interactive || commentLabel === undefined ? {} : {
        renderGutterUtility: (getHoveredLine) => (
          <button
            type="button"
            aria-label={commentLabel}
            title={commentLabel}
            className="relative left-7 z-10 flex size-5 items-center justify-center rounded bg-[var(--primary)] text-sm leading-none text-[var(--primary-foreground)] shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
            onClick={(event) => {
              event.preventDefault();
              event.stopPropagation();
              const hovered = getHoveredLine();
              if (hovered === undefined) return;
              onSelectedLinesChange({
                startLine: hovered.lineNumber,
                startSide: fromPierreSide(hovered.side),
                endLine: hovered.lineNumber,
                endSide: fromPierreSide(hovered.side),
              });
            }}
          >+</button>
        ),
      })}
      style={{ colorScheme: theme }}
      options={{
        theme: ACCESSIBLE_DIFF_THEMES,
        themeType: theme,
        unsafeCSS: accessibleDiffCSS(theme),
        diffStyle: "unified",
        overflow: "scroll",
        lineDiffType: "word-alt",
        // Longo owns the file navigation and locale. Pierre's
        // default header duplicates that path, while line-info currently
        // emits English-only copy ("unmodified lines") inside its shadow
        // tree. Keep the mature renderer, not its competing product chrome.
        disableFileHeader: true,
        hunkSeparators: "simple",
        stickyHeader: false,
        tokenizeMaxLength: PIERRE_MAX_TOKENIZED_LINES,
        tokenizeMaxLineLength: 2_000,
        maxLineDiffLength: 2_000,
        lineHoverHighlight: interactive ? "number" : "disabled",
        enableLineSelection: interactive,
        enableGutterUtility: interactive,
        onPostRender: markRendered,
        ...(!interactive || onSelectedLinesChange === undefined ? {} : {
          onLineSelected,
        }),
      }}
    />
  );

  return (
    <div
      ref={container}
      data-longo-diff-theme={theme}
      data-longo-diff-settled={rendered ? "enhanced" : "authoritative-fallback"}
      className="min-w-0"
    >
      {!rendered ? pendingFallback : null}
      {useWorker ? (
        <WorkerPoolContextProvider
          poolOptions={poolOptions}
          highlighterOptions={highlighterOptions}
        >
          {diff}
        </WorkerPoolContextProvider>
      ) : diff}
    </div>
  );
}

/** Keeps semantic Diff colors readable over Pierre's tinted line backgrounds. */
function accessibleDiffCSS(theme: "light" | "dark"): string {
  const addition = theme === "light" ? "#146c43" : "#75e0a7";
  const deletion = theme === "light" ? "#b42318" : "#fda29b";
  const modified = theme === "light" ? "#175cd3" : "#84adff";
  return `:host {
    --diffs-addition-color-override: ${addition};
    --diffs-deletion-color-override: ${deletion};
    --diffs-modified-color-override: ${modified};
    --diffs-fg-number-addition-override: ${addition};
    --diffs-fg-number-deletion-override: ${deletion};
  }`;
}

export function resolvedDiffTheme(root: HTMLElement): "light" | "dark" {
  return root.dataset.theme === "light" ? "light" : "dark";
}

function useResolvedDiffTheme(): "light" | "dark" {
  const [theme, setTheme] = useState(() => resolvedDiffTheme(document.documentElement));
  useEffect(() => {
    const root = document.documentElement;
    const update = () => setTheme(resolvedDiffTheme(root));
    const observer = new MutationObserver(update);
    observer.observe(root, { attributes: true, attributeFilter: ["data-theme"] });
    update();
    return () => observer.disconnect();
  }, []);
  return theme;
}

function toPierreSide(side: DiffLineSide): "deletions" | "additions" {
  return side === "old" ? "deletions" : "additions";
}

function fromPierreSide(side: "deletions" | "additions"): DiffLineSide {
  return side === "deletions" ? "old" : "new";
}

function toPierreSelection(range: DiffLineRange): SelectedLineRange {
  return {
    start: range.startLine,
    side: toPierreSide(range.startSide),
    end: range.endLine,
    endSide: toPierreSide(range.endSide),
  };
}

function fromPierreSelection(range: SelectedLineRange): DiffLineRange {
  const startSide = fromPierreSide(range.side ?? "additions");
  return {
    startLine: range.start,
    startSide,
    endLine: range.end,
    endSide: fromPierreSide(range.endSide ?? range.side ?? "additions"),
  };
}

/** Normalizes reverse drags by Pierre's rendered row order; Java still validates authority. */
function normalizePierreSelection(
  container: HTMLDivElement | null,
  range: SelectedLineRange,
): SelectedLineRange {
  const root = pierreShadowRoot(container);
  if (root === undefined) return sameSideSelection(range);
  const diff = root.querySelector("[data-diff]");
  if (!(diff instanceof HTMLElement)) return sameSideSelection(range);
  const split = diff.dataset.diffType === "split";
  const start = diffRowIndex(root, split, range.start, range.side);
  const end = diffRowIndex(root, split, range.end, range.endSide ?? range.side);
  if (start === undefined || end === undefined) return sameSideSelection(range);
  if (start <= end) return range;
  const side = range.endSide ?? range.side;
  return {
    start: range.end,
    end: range.start,
    ...(side === undefined ? {} : { side }),
    ...(range.endSide === undefined || range.side === undefined
      ? {}
      : { endSide: range.side }),
  };
}

function sameSideSelection(range: SelectedLineRange): SelectedLineRange {
  const startSide = range.side ?? "additions";
  const endSide = range.endSide ?? startSide;
  if (startSide !== endSide || range.start <= range.end) return range;
  return {
    start: range.end,
    end: range.start,
    side: endSide,
    ...(range.endSide === undefined ? {} : { endSide: startSide }),
  };
}

function pierreShadowRoot(container: HTMLDivElement | null): ShadowRoot | undefined {
  if (container === null) return undefined;
  for (const element of container.querySelectorAll("*")) {
    const root = element.shadowRoot;
    if (root !== null && root.querySelector("[data-diff]") !== null) return root;
  }
  return undefined;
}

function diffRowIndex(
  root: ShadowRoot,
  split: boolean,
  line: number,
  side: "deletions" | "additions" | undefined,
): number | undefined {
  const rows = Array.from(
    root.querySelectorAll(`[data-line="${line}"], [data-alt-line="${line}"]`),
  ).filter((node): node is HTMLElement => node instanceof HTMLElement);
  const target = side ?? "additions";
  for (const row of rows) {
    const rowSide = row.closest("[data-deletions]") !== null
      || row.dataset.lineType === "change-deletion"
      ? "deletions"
      : "additions";
    if (rowSide !== target && Number(row.dataset.altLine) !== line) continue;
    const indexes = (row.dataset.lineIndex ?? "")
      .split(",")
      .map((value) => Number.parseInt(value, 10))
      .filter(Number.isFinite);
    if (indexes.length === 0) continue;
    return split && indexes.length === 2 ? indexes[1] : indexes[0];
  }
  return undefined;
}
