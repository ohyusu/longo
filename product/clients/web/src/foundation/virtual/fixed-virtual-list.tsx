import { useVirtualizer } from "@tanstack/react-virtual";
import { useMemo, useRef, type ComponentPropsWithoutRef, type ReactNode } from "react";

export function FixedVirtualList<T>({
  items,
  getKey,
  itemSize,
  renderRow,
  maxHeight,
  initialRectHeight,
  overscan = 8,
  smallListFallbackThreshold = 64,
  className,
  style,
  ...scrollProps
}: {
  readonly items: readonly T[];
  readonly getKey: (item: T, index: number) => string | number;
  readonly itemSize: number;
  readonly renderRow: (item: T, index: number) => ReactNode;
  readonly maxHeight?: number;
  readonly initialRectHeight: number;
  readonly overscan?: number;
  readonly smallListFallbackThreshold?: number;
} & Omit<ComponentPropsWithoutRef<"div">, "children">) {
  const scrollRef = useRef<HTMLDivElement>(null);
  const virtualizer = useVirtualizer({
    count: items.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => itemSize,
    getItemKey: (index) => getKey(items[index]!, index),
    overscan,
    useFlushSync: false,
    // Keep the first paint deterministic in Storybook, tests and the Desktop
    // renderer while ResizeObserver is still settling.
    initialRect: { width: 256, height: initialRectHeight },
  });
  const constrainedHeight = useMemo(
    () => maxHeight === undefined ? undefined : Math.min(items.length * itemSize, maxHeight),
    [itemSize, items.length, maxHeight],
  );
  const measuredItems = virtualizer.getVirtualItems();
  // Small lists should remain useful in SSR/jsdom and on the first frame. The
  // bounded fallback is deliberately unavailable to large-project reviews.
  const rows = measuredItems.length === 0 && items.length <= smallListFallbackThreshold
    ? items.map((item, index) => ({ key: getKey(item, index), index, start: index * itemSize }))
    : measuredItems;

  return (
    <div
      {...scrollProps}
      ref={scrollRef}
      className={className}
      style={{ ...style, ...(constrainedHeight === undefined ? {} : { height: constrainedHeight }) }}
    >
      <div
        className="relative w-full"
        style={{ height: Math.max(virtualizer.getTotalSize(), items.length * itemSize) }}
      >
        {rows.map((row) => (
          <div
            key={row.key}
            ref={virtualizer.measureElement}
            data-index={row.index}
            className="absolute left-0 top-0 w-full"
            style={{ height: itemSize, transform: `translateY(${row.start}px)` }}
          >
            {renderRow(items[row.index]!, row.index)}
          </div>
        ))}
      </div>
    </div>
  );
}
