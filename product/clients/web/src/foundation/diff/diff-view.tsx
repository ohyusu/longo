import {
  Component,
  lazy,
  Suspense,
  type ErrorInfo,
  type ReactNode,
} from "react";

const PierreDiffRenderer = lazy(() => import("./pierre-diff-renderer"));

export type DiffLineSide = "old" | "new";

/** Product-neutral line identity exposed by the owned Diff wrapper. */
export interface DiffLineRange {
  readonly startLine: number;
  readonly startSide: DiffLineSide;
  readonly endLine: number;
  readonly endSide: DiffLineSide;
}

/** One source-owned React annotation anchored to an exact rendered Diff line. */
export interface DiffLineAnnotationView {
  readonly line: number;
  readonly side: DiffLineSide;
  readonly content: ReactNode;
}

export function DiffView({
  patch,
  className,
  emptyLabel,
  loadingLabel,
  fallbackLabel,
  commentLabel,
  annotation,
  selectedLines,
  onSelectedLinesChange,
}: {
  readonly patch: string;
  readonly className?: string;
  readonly emptyLabel: string;
  readonly loadingLabel: string;
  readonly fallbackLabel: string;
  readonly commentLabel?: string;
  readonly annotation?: DiffLineAnnotationView;
  readonly selectedLines?: DiffLineRange | null;
  readonly onSelectedLinesChange?: (range: DiffLineRange | null) => void;
}) {
  if (patch.trim().length === 0) {
    return <div className="p-4 text-sm text-[var(--muted-foreground)]">{emptyLabel}</div>;
  }
  return (
    <DiffErrorBoundary patch={patch} fallbackLabel={fallbackLabel}>
      <Suspense fallback={<PlainDiff patch={patch} label={loadingLabel} />}>
        <PierreDiffRenderer
          key={patch}
          patch={patch}
          pendingFallback={<PlainDiff patch={patch} label={loadingLabel} />}
          {...(commentLabel === undefined ? {} : { commentLabel })}
          {...(annotation === undefined ? {} : { annotation })}
          {...(selectedLines === undefined ? {} : { selectedLines })}
          {...(onSelectedLinesChange === undefined ? {} : { onSelectedLinesChange })}
          {...(className === undefined ? {} : { className })}
        />
      </Suspense>
    </DiffErrorBoundary>
  );
}

class DiffErrorBoundary extends Component<
  { readonly patch: string; readonly fallbackLabel: string; readonly children: ReactNode },
  { readonly failed: boolean }
> {
  override state = { failed: false };

  static getDerivedStateFromError(): { readonly failed: boolean } {
    return { failed: true };
  }

  override componentDidCatch(error: Error, info: ErrorInfo): void {
    console.error("Pierre diff rendering failed; using bounded plain fallback", error, info);
  }

  override render(): ReactNode {
    if (this.state.failed) {
      return <PlainDiff patch={this.props.patch} label={this.props.fallbackLabel} />;
    }
    return this.props.children;
  }
}

function PlainDiff({ patch, label }: { readonly patch: string; readonly label: string }) {
  return (
    <div>
      <p className="border-b px-4 py-2 text-xs text-[var(--muted-foreground)]">{label}</p>
      <pre className="m-0 overflow-auto p-4 font-mono text-xs leading-5 text-[var(--muted-foreground)]">
        {patch}
      </pre>
    </div>
  );
}
