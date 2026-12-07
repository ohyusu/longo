import { defaultRangeExtractor, useVirtualizer } from "@tanstack/react-virtual";
import { ArrowDown } from "lucide-react";
import {
  memo,
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type MouseEvent,
  type ReactNode,
} from "react";
import { Button } from "../ui/button";

const END_THRESHOLD_PX = 128;

interface DisclosureAnchorAdjustment {
  readonly anchor: HTMLElement;
  readonly top: number;
  remainingFrames: number;
  frame: number;
}

interface HistoryPrependAnchorAdjustment {
  readonly key: string;
  readonly offset: number;
  loading: boolean;
  settledAt: number | undefined;
  stableSince: number | undefined;
  frame: number;
}

const HISTORY_ANCHOR_STABLE_MS = 500;
const HISTORY_ANCHOR_MAX_MS = 3_000;

// Measurements and scroll offsets can update while a visible row keeps its
// item, index and renderer. Keep that row's React subtree out of range updates.
function MeasuredRow<T>({ item, index, rowKey, renderRow, measure }: {
  readonly item: T;
  readonly index: number;
  readonly rowKey: string;
  readonly renderRow: (item: T) => ReactNode;
  readonly measure: (element: HTMLDivElement | null) => void;
}) {
  return (
    <div
      ref={measure}
      data-index={index}
      data-timeline-key={rowKey}
      className="absolute left-0 top-0 w-full"
      style={{ contain: "layout style" }}
    >
      {renderRow(item)}
    </div>
  );
}

const MemoizedMeasuredRow = memo(MeasuredRow) as typeof MeasuredRow;

export function AgentTimeline<T>({
  items,
  getKey,
  renderRow,
  sessionKey,
  ariaLabel,
  loadingEarlierLabel,
  backToEndLabel,
  liveAnnouncement = "",
  onLoadEarlier,
  loadingEarlier = false,
}: {
  readonly items: readonly T[];
  readonly getKey: (item: T) => string;
  readonly renderRow: (item: T) => ReactNode;
  readonly sessionKey: string;
  readonly ariaLabel: string;
  readonly loadingEarlierLabel: string;
  readonly backToEndLabel: string;
  readonly liveAnnouncement?: string;
  readonly onLoadEarlier?: () => void;
  readonly loadingEarlier?: boolean;
}) {
  const scrollRef = useRef<HTMLDivElement>(null);
  const [atEnd, setAtEnd] = useState(true);
  const atEndRef = useRef(true);
  const readerScrollTopRef = useRef(0);
  const [historyPrepending, setHistoryPrepending] = useState(false);
  const historyPrependPendingRef = useRef(false);
  const historyPrependLoadFrameRef = useRef(0);
  const historyPrependAnchorRef = useRef<HistoryPrependAnchorAdjustment | undefined>(undefined);
  const disclosureAnchorAdjustmentRef = useRef<DisclosureAnchorAdjustment | undefined>(undefined);
  const getItemKey = useCallback((index: number) => getKey(items[index]!), [items, getKey]);
  const virtualizer = useVirtualizer({
    count: items.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => 112,
    getItemKey,
    // Tail appends must not invoke key-anchor reconciliation while somebody
    // is reading history: the retained keys did not move. A true prepend and
    // a live-end reader still need end anchoring.
    anchorTo: atEndRef.current || historyPrepending ? "end" : "start",
    followOnAppend: true,
    scrollEndThreshold: END_THRESHOLD_PX,
    // Keep neighboring rows measured; a pending prepend pins its own anchor below.
    overscan: 4,
    rangeExtractor: (range) => {
      const indexes = defaultRangeExtractor(range);
      const anchorKey = historyPrependAnchorRef.current?.key;
      if (anchorKey === undefined) return indexes;
      const anchorIndex = items.findIndex((item) => getKey(item) === anchorKey);
      if (anchorIndex < 0 || indexes.includes(anchorIndex)) return indexes;
      return [...indexes, anchorIndex].sort((left, right) => left - right);
    },
    // Keep inter-row spacing in the virtual layout model. Padding it onto
    // measured rows leaves an 8px residual when a disclosure collapses.
    gap: 8,
    // React 19 rejects flushSync while dynamic measurements settle in a
    // lifecycle callback. The virtualizer remains the sole scroll owner and
    // schedules the same range update without forcing a nested render.
    useFlushSync: false,
    // ResizeObserver-driven size corrections must update item positions in
    // the same callback as scrollTop. This avoids a one-frame visual jump
    // without relying on React 19 flushSync from a lifecycle callback.
    directDomUpdates: true,
    directDomUpdatesMode: "transform",
  });
  const setContentElement = useCallback((element: HTMLDivElement | null) => {
    virtualizer.containerRef(element);
  }, [virtualizer]);
  // A disclosure wholly above the reading line owns an equal scroll
  // correction on both growth and collapse. Use geometry rather than the
  // overscanned range boundary, which may itself start above the viewport.
  // The virtualizer updates scrollOffset as it corrects measured rows. Reading
  // scrollTop between those writes would force layout once per correction.
  virtualizer.shouldAdjustScrollPositionOnItemSizeChange = (item, _delta, instance) =>
    instance.scrollOffset !== null && item.end <= instance.scrollOffset + 0.5;

  const clearDisclosureAnchorAdjustment = useCallback(() => {
    const pending = disclosureAnchorAdjustmentRef.current;
    if (pending === undefined) return;
    cancelAnimationFrame(pending.frame);
    disclosureAnchorAdjustmentRef.current = undefined;
  }, []);

  const clearHistoryPrependAnchor = useCallback(() => {
    cancelAnimationFrame(historyPrependLoadFrameRef.current);
    historyPrependLoadFrameRef.current = 0;
    const pending = historyPrependAnchorRef.current;
    if (pending !== undefined) cancelAnimationFrame(pending.frame);
    historyPrependAnchorRef.current = undefined;
    historyPrependPendingRef.current = false;
    setHistoryPrepending(false);
  }, []);

  const applyHistoryPrependAnchor = useCallback(() => {
    const pending = historyPrependAnchorRef.current;
    const scroll = scrollRef.current;
    if (pending === undefined || scroll === null) return;
    cancelAnimationFrame(pending.frame);
    const apply = () => {
      if (historyPrependAnchorRef.current !== pending) return;
      const anchor = [...scroll.querySelectorAll<HTMLElement>("[data-timeline-key]")]
        .find((row) => row.dataset.timelineKey === pending.key);
      const delta = anchor === undefined
        ? undefined
        : anchor.getBoundingClientRect().top - scroll.getBoundingClientRect().top - pending.offset;
      const now = performance.now();
      if (delta !== undefined && Math.abs(delta) >= 0.5) {
        scroll.scrollTop += delta;
        readerScrollTopRef.current = scroll.scrollTop;
        pending.stableSince = undefined;
      } else if (delta !== undefined) {
        pending.stableSince ??= now;
      }
      const stable = pending.stableSince !== undefined
        && now - pending.stableSince >= HISTORY_ANCHOR_STABLE_MS;
      const expired = pending.settledAt !== undefined
        && now - pending.settledAt >= HISTORY_ANCHOR_MAX_MS;
      if (!pending.loading && (stable || expired)) {
        clearHistoryPrependAnchor();
        return;
      }
      pending.frame = requestAnimationFrame(apply);
    };
    apply();
  }, [clearHistoryPrependAnchor]);

  const captureHistoryPrependAnchor = useCallback((): boolean => {
    const scroll = scrollRef.current;
    if (scroll === null) return false;
    const viewport = scroll.getBoundingClientRect();
    const anchor = [...scroll.querySelectorAll<HTMLElement>("[data-timeline-key]")]
      .map((row) => ({ row, rect: row.getBoundingClientRect() }))
      .filter(({ rect }) => rect.bottom > viewport.top && rect.top < viewport.bottom)
      .sort((left, right) => left.rect.top - right.rect.top)[0];
    const key = anchor?.row.dataset.timelineKey;
    if (anchor === undefined || key === undefined) return false;
    const previous = historyPrependAnchorRef.current;
    if (previous !== undefined) cancelAnimationFrame(previous.frame);
    historyPrependAnchorRef.current = {
      key,
      offset: anchor.rect.top - viewport.top,
      loading: true,
      settledAt: undefined,
      stableSince: undefined,
      frame: 0,
    };
    historyPrependPendingRef.current = true;
    setHistoryPrepending(true);
    return true;
  }, []);

  const beginHistoryPrepend = useCallback(() => {
    if (onLoadEarlier === undefined) return;
    historyPrependPendingRef.current = true;
    setHistoryPrepending(true);
    const captureThenLoad = () => {
      historyPrependLoadFrameRef.current = 0;
      if (!historyPrependPendingRef.current) return;
      if (captureHistoryPrependAnchor()) {
        onLoadEarlier();
        return;
      }
      historyPrependLoadFrameRef.current = requestAnimationFrame(captureThenLoad);
    };
    captureThenLoad();
  }, [captureHistoryPrependAnchor, onLoadEarlier]);

  const releaseSettledHistoryPrepend = useCallback(() => {
    if (historyPrependAnchorRef.current?.loading === false) clearHistoryPrependAnchor();
  }, [clearHistoryPrependAnchor]);

  const prepareDisclosureAnchorAdjustment = useCallback((event: MouseEvent<HTMLDivElement>) => {
    if (!(event.target instanceof Element)) return;
    const disclosure = event.target.closest<HTMLElement>("button[aria-expanded]");
    if (disclosure === null) return;
    const row = disclosure.closest<HTMLElement>("[data-timeline-key]");
    const scroll = scrollRef.current;
    if (row === null || scroll === null) return;
    const viewport = scroll.getBoundingClientRect();
    const initial = row.getBoundingClientRect();
    // A row intersecting the reading line grows below that line and must not
    // move it. Only a disclosure wholly above the viewport owns correction.
    if (initial.bottom > viewport.top + 0.5) return;
    clearDisclosureAnchorAdjustment();
    const anchor = [...scroll.querySelectorAll<HTMLElement>("[data-timeline-key]")]
      .filter((candidate) => candidate.getBoundingClientRect().bottom > viewport.top)
      .sort((left, right) => left.getBoundingClientRect().top - right.getBoundingClientRect().top)[0];
    if (anchor === undefined) return;
    const pending: DisclosureAnchorAdjustment = {
      anchor,
      top: anchor.getBoundingClientRect().top,
      remainingFrames: 2,
      frame: 0,
    };
    const correctBeforePaint = () => {
      if (disclosureAnchorAdjustmentRef.current !== pending || !pending.anchor.isConnected) return;
      const delta = pending.anchor.getBoundingClientRect().top - pending.top;
      if (Math.abs(delta) >= 0.5) {
        scroll.scrollTop += delta;
        readerScrollTopRef.current = scroll.scrollTop;
      }
      pending.remainingFrames -= 1;
      if (pending.remainingFrames > 0) {
        pending.frame = requestAnimationFrame(correctBeforePaint);
      } else {
        disclosureAnchorAdjustmentRef.current = undefined;
      }
    };
    disclosureAnchorAdjustmentRef.current = pending;
    pending.frame = requestAnimationFrame(correctBeforePaint);
  }, [clearDisclosureAnchorAdjustment]);

  useEffect(() => () => {
    clearDisclosureAnchorAdjustment();
    clearHistoryPrependAnchor();
  }, [clearDisclosureAnchorAdjustment, clearHistoryPrependAnchor, sessionKey]);

  useEffect(() => {
    historyPrependPendingRef.current = false;
    setHistoryPrepending(false);
    atEndRef.current = true;
    setAtEnd(true);
    let measuredFrame = 0;
    const renderFrame = requestAnimationFrame(() => {
      measuredFrame = requestAnimationFrame(() => {
        const scroll = scrollRef.current;
        if (scroll === null) return;
        // Wait for initial virtual measurement, then start the task at the
        // actual newest pixel instead of an estimated last-item boundary.
        scroll.scrollTop = scroll.scrollHeight;
        atEndRef.current = true;
        setAtEnd(true);
      });
    });
    return () => {
      cancelAnimationFrame(renderFrame);
      cancelAnimationFrame(measuredFrame);
    };
  }, [sessionKey]);

  useLayoutEffect(() => {
    if (historyPrependAnchorRef.current === undefined) return;
    applyHistoryPrependAnchor();
  }, [applyHistoryPrependAnchor, items]);

  useEffect(() => {
    if (loadingEarlier) return;
    const pending = historyPrependAnchorRef.current;
    if (pending === undefined) {
      historyPrependPendingRef.current = false;
      setHistoryPrepending(false);
      return;
    }
    pending.loading = false;
    pending.settledAt = performance.now();
    pending.stableSince = undefined;
    applyHistoryPrependAnchor();
  }, [applyHistoryPrependAnchor, loadingEarlier]);

  const readAtEnd = useCallback(() => {
    const element = scrollRef.current;
    return element === null
      || element.scrollHeight - element.scrollTop - element.clientHeight <= END_THRESHOLD_PX;
  }, []);

  const commitAtEnd = useCallback((value: boolean) => {
    atEndRef.current = value;
    setAtEnd(value);
  }, []);

  useEffect(() => {
    const scroll = scrollRef.current;
    if (scroll === null || typeof ResizeObserver === "undefined") return;
    let frame = 0;
    let viewportResizePending = false;
    let viewportReaderScrollTop = 0;
    let viewportHeight = scroll.clientHeight;
    const observer = new ResizeObserver((entries) => {
      const observedViewport = entries.some((entry) => entry.target === scroll);
      const nextViewportHeight = scroll.clientHeight;
      // ResizeObserver always delivers an initial viewport entry. That is not
      // a layout change and must not replay a stale reader offset after the
      // virtualizer has just corrected a prepend anchor.
      const viewportResized = observedViewport
        && Math.abs(nextViewportHeight - viewportHeight) >= 1;
      if (viewportResized && !viewportResizePending) {
        viewportReaderScrollTop = readerScrollTopRef.current;
      }
      viewportResizePending ||= viewportResized;
      if (observedViewport) viewportHeight = nextViewportHeight;
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => {
        // A queue, question, approval, or Composer resize changes the viewport
        // without appending a Timeline item. Preserve end anchoring only for a
        // reader who was already following live work; history readers retain
        // their exact position. Read this in the frame that performs the move:
        // a queued ResizeObserver callback may otherwise retain a stale `true`
        // after the reader has already scrolled into history.
        if (atEndRef.current) {
          // The final virtual item may already be considered aligned while its
          // streamed body has just grown. Use the measured native extent for
          // this exact follow-live case; history anchoring stays virtualized.
          scroll.scrollTop = scroll.scrollHeight;
        } else if (viewportResizePending && !historyPrependPendingRef.current) {
          // Composer and attention docks resize the Timeline viewport. Keep a
          // history reader on the exact native offset they chose; content-row
          // measurements still use the virtualizer's visual-anchor correction.
          scroll.scrollTop = viewportReaderScrollTop;
          readerScrollTopRef.current = viewportReaderScrollTop;
        }
        viewportResizePending = false;
        commitAtEnd(readAtEnd());
      });
    });
    // The scroll viewport changes when Composer/Attention surfaces appear.
    // Item and content-size changes are already owned by the virtualizer's
    // per-row observers; observing its directly updated size container here
    // would create a second ResizeObserver feedback loop.
    observer.observe(scroll);
    return () => {
      cancelAnimationFrame(frame);
      observer.disconnect();
    };
  }, [commitAtEnd, readAtEnd, sessionKey, virtualizer]);

  const updateScrollState = useCallback(() => {
    const element = scrollRef.current;
    if (historyPrependAnchorRef.current?.loading === true) captureHistoryPrependAnchor();
    const nextAtEnd = readAtEnd();
    if (element !== null && !nextAtEnd) readerScrollTopRef.current = element.scrollTop;
    commitAtEnd(nextAtEnd);
    if (element !== null && element.scrollTop < 160 && !loadingEarlier
      && onLoadEarlier !== undefined && !historyPrependPendingRef.current) {
      // A prepend is key-anchored by TanStack Virtual. Do not let a concurrent
      // Composer/attention-dock resize replay the pre-measurement scrollTop.
      beginHistoryPrepend();
    }
  }, [
    beginHistoryPrepend,
    captureHistoryPrependAnchor,
    commitAtEnd,
    loadingEarlier,
    onLoadEarlier,
    readAtEnd,
  ]);

  const virtualItems = virtualizer.getVirtualItems();

  return (
    <div className="relative min-h-0 flex-1">
      <div className="sr-only" role="status" aria-live="polite" aria-atomic="true" data-timeline-announcement>
        {liveAnnouncement}
      </div>
      <div
        ref={scrollRef}
        role="log"
        aria-live="off"
        aria-label={ariaLabel}
        data-timeline-scroll
        onClickCapture={prepareDisclosureAnchorAdjustment}
        onPointerDown={releaseSettledHistoryPrepend}
        onTouchStart={releaseSettledHistoryPrepend}
        onWheel={releaseSettledHistoryPrepend}
        onScroll={updateScrollState}
        className="absolute inset-0 overflow-x-hidden overflow-y-auto overscroll-contain px-4 pb-8 pt-7 sm:px-8"
        style={{ contain: "strict", overflowAnchor: "none" }}
      >
        <div
          ref={setContentElement}
          className="relative mx-auto w-full max-w-[48rem]"
        >
          {virtualItems.map((virtualItem) => (
            <MemoizedMeasuredRow
              key={virtualItem.key}
              item={items[virtualItem.index]!}
              index={virtualItem.index}
              rowKey={getKey(items[virtualItem.index]!)}
              renderRow={renderRow}
              measure={virtualizer.measureElement}
            />
          ))}
        </div>
      </div>
      {loadingEarlier && (
        <div
          className="pointer-events-none absolute left-1/2 top-3 z-10 -translate-x-1/2 rounded-full border bg-[var(--surface-raised)] px-2.5 py-1 text-xs text-[var(--muted-foreground)] shadow-sm"
          role="status"
        >
          {loadingEarlierLabel}
        </div>
      )}
      {!atEnd && (
        <Button
          type="button"
          size="sm"
          className="absolute bottom-4 left-1/2 z-10 -translate-x-1/2 shadow-xl"
          onClick={() => virtualizer.scrollToEnd({ behavior: "smooth" })}
        >
          <ArrowDown aria-hidden="true" className="size-3.5" />
          {backToEndLabel}
        </Button>
      )}
    </div>
  );
}
