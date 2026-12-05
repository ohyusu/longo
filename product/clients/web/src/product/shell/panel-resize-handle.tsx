import { useEffect, useRef, useState } from "react";
import { cx } from "@/foundation/ui/cx";

const KEYBOARD_STEP = 16;

export function PanelResizeHandle({
  label,
  value,
  min,
  max,
  direction,
  onChange,
}: {
  readonly label: string;
  readonly value: number;
  readonly min: number;
  readonly max: number;
  /** Whether moving the separator right grows (+1) or shrinks (-1) the pane. */
  readonly direction: 1 | -1;
  readonly onChange: (value: number) => void;
}) {
  const [dragging, setDragging] = useState(false);
  const origin = useRef(0);
  const base = useRef(value);
  const latest = useRef(0);
  const frame = useRef<number | undefined>(undefined);

  useEffect(() => () => {
    if (frame.current !== undefined) cancelAnimationFrame(frame.current);
  }, []);

  const resizeFromPointer = () => {
    frame.current = undefined;
    onChange(clamp(base.current + (latest.current - origin.current) * direction, min, max));
  };

  return (
    <div
      role="separator"
      aria-label={label}
      aria-orientation="vertical"
      aria-valuemin={min}
      aria-valuemax={max}
      aria-valuenow={value}
      tabIndex={0}
      data-dragging={dragging || undefined}
      className={cx(
        "group relative z-30 w-px shrink-0 outline-none max-[1099px]:hidden",
        "focus-visible:[&>span]:bg-[var(--ring)]",
      )}
      onPointerDown={(event) => {
        if (event.button !== 0) return;
        event.preventDefault();
        event.currentTarget.setPointerCapture(event.pointerId);
        origin.current = event.clientX;
        latest.current = event.clientX;
        base.current = value;
        setDragging(true);
      }}
      onPointerMove={(event) => {
        if (!event.currentTarget.hasPointerCapture(event.pointerId)) return;
        latest.current = event.clientX;
        frame.current ??= requestAnimationFrame(resizeFromPointer);
      }}
      onPointerUp={(event) => {
        if (!event.currentTarget.hasPointerCapture(event.pointerId)) return;
        latest.current = event.clientX;
        event.currentTarget.releasePointerCapture(event.pointerId);
        if (frame.current !== undefined) cancelAnimationFrame(frame.current);
        resizeFromPointer();
        setDragging(false);
      }}
      onPointerCancel={(event) => {
        if (event.currentTarget.hasPointerCapture(event.pointerId)) {
          event.currentTarget.releasePointerCapture(event.pointerId);
        }
        if (frame.current !== undefined) cancelAnimationFrame(frame.current);
        frame.current = undefined;
        setDragging(false);
      }}
      onKeyDown={(event) => {
        let next: number | undefined;
        if (event.key === "ArrowLeft") next = value - KEYBOARD_STEP * direction;
        if (event.key === "ArrowRight") next = value + KEYBOARD_STEP * direction;
        if (event.key === "Home") next = min;
        if (event.key === "End") next = max;
        if (next === undefined) return;
        event.preventDefault();
        onChange(clamp(next, min, max));
      }}
    >
      <span
        aria-hidden="true"
        className={cx(
          "absolute inset-y-0 left-[-4px] w-2 cursor-col-resize touch-none transition-colors",
          "after:absolute after:inset-y-0 after:left-[3px] after:w-px after:bg-transparent",
          "hover:after:bg-[var(--primary)] group-data-[dragging]:after:bg-[var(--primary)]",
        )}
      />
    </div>
  );
}

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, Math.round(value)));
}
