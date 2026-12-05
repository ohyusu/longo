import { randomUUID } from "node:crypto";
import {
  closeSync,
  chmodSync,
  existsSync,
  lstatSync,
  mkdirSync,
  openSync,
  readFileSync,
  renameSync,
  fsyncSync,
  unlinkSync,
  writeFileSync,
} from "node:fs";
import { basename, dirname, join } from "node:path";

const STATE_VERSION = 1;
const MAX_STATE_BYTES = 4_096;
const MIN_VISIBLE_EDGE = 80;
const MIN_WINDOW_WIDTH = 960;
const MIN_WINDOW_HEIGHT = 640;
const TARGET_WINDOW_WIDTH = 1_440;
const TARGET_WINDOW_HEIGHT = 920;
const WORK_AREA_MARGIN = 32;

export interface DesktopRectangle {
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly height: number;
}

export interface DesktopWindowState extends DesktopRectangle {
  readonly maximized: boolean;
}

/**
 * Read only presentation state that still intersects a currently attached
 * display. Agent, Session, workspace, and protocol state never enter here.
 */
export function readDesktopWindowState(
  stateFile: string,
  workAreas: readonly DesktopRectangle[],
): DesktopWindowState | undefined {
  try {
    const stat = lstatSync(stateFile);
    if (!stat.isFile() || stat.isSymbolicLink() || stat.size > MAX_STATE_BYTES) return undefined;
    const decoded: unknown = JSON.parse(readFileSync(stateFile, "utf8"));
    if (!isPersistedState(decoded)) return undefined;
    const state = Object.freeze({
      x: decoded.x,
      y: decoded.y,
      width: decoded.width,
      height: decoded.height,
      maximized: decoded.maximized,
    });
    const area = bestWorkArea(state, workAreas);
    return area === undefined ? undefined : fitInsideWorkArea(state, area);
  } catch {
    return undefined;
  }
}

/** Produces a calm first window that is wholly reachable on the selected display. */
export function defaultDesktopWindowBounds(workArea: DesktopRectangle): DesktopRectangle {
  if (!isRectangle(workArea)) throw new Error("Desktop default window requires one valid work area");
  const width = fitDefaultDimension(
    workArea.width,
    TARGET_WINDOW_WIDTH,
    MIN_WINDOW_WIDTH,
  );
  const height = fitDefaultDimension(
    workArea.height,
    TARGET_WINDOW_HEIGHT,
    MIN_WINDOW_HEIGHT,
  );
  return Object.freeze({
    x: Math.round(workArea.x + (workArea.width - width) / 2),
    y: Math.round(workArea.y + (workArea.height - height) / 2),
    width,
    height,
  });
}

/** Atomically persist bounded native window presentation state. */
export function writeDesktopWindowState(
  stateFile: string,
  state: DesktopWindowState,
): void {
  if (!isWindowState(state)) throw new Error("Desktop window state is invalid");
  const directory = dirname(stateFile);
  mkdirSync(directory, { recursive: true, mode: 0o700 });
  const temporary = join(directory, `.${basename(stateFile)}.${String(process.pid)}.${randomUUID()}.tmp`);
  let descriptor: number | undefined;
  try {
    descriptor = openSync(temporary, "wx", 0o600);
    writeFileSync(descriptor, `${JSON.stringify({ version: STATE_VERSION, ...state })}\n`, "utf8");
    fsyncSync(descriptor);
    closeSync(descriptor);
    descriptor = undefined;
    renameSync(temporary, stateFile);
    if (process.platform !== "win32") chmodSync(stateFile, 0o600);
  } finally {
    if (descriptor !== undefined) closeSync(descriptor);
    if (existsSync(temporary)) unlinkSync(temporary);
  }
}

function bestWorkArea(
  window: DesktopRectangle,
  workAreas: readonly DesktopRectangle[],
): DesktopRectangle | undefined {
  let best: DesktopRectangle | undefined;
  let bestOverlap = 0;
  for (const area of workAreas) {
    if (!isRectangle(area) || area.width < MIN_WINDOW_WIDTH || area.height < MIN_WINDOW_HEIGHT) continue;
    const overlapWidth = Math.min(window.x + window.width, area.x + area.width)
      - Math.max(window.x, area.x);
    const overlapHeight = Math.min(window.y + window.height, area.y + area.height)
      - Math.max(window.y, area.y);
    if (overlapWidth < MIN_VISIBLE_EDGE || overlapHeight < MIN_VISIBLE_EDGE) continue;
    const overlap = overlapWidth * overlapHeight;
    if (overlap > bestOverlap) {
      best = area;
      bestOverlap = overlap;
    }
  }
  return best;
}

function fitInsideWorkArea(state: DesktopWindowState, area: DesktopRectangle): DesktopWindowState {
  const width = Math.min(state.width, area.width);
  const height = Math.min(state.height, area.height);
  return Object.freeze({
    x: clamp(state.x, area.x, area.x + area.width - width),
    y: clamp(state.y, area.y, area.y + area.height - height),
    width,
    height,
    maximized: state.maximized,
  });
}

function fitDefaultDimension(available: number, target: number, minimum: number): number {
  if (available <= minimum) return available;
  return Math.min(target, Math.max(minimum, available - WORK_AREA_MARGIN));
}

function clamp(value: number, minimum: number, maximum: number): number {
  return Math.min(Math.max(value, minimum), maximum);
}

function isRectangle(value: DesktopRectangle): boolean {
  return finiteInteger(value.x) && finiteInteger(value.y)
    && finiteInteger(value.width) && value.width > 0
    && finiteInteger(value.height) && value.height > 0;
}

function isPersistedState(value: unknown): value is DesktopWindowState & { readonly version: 1 } {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const record = value as Readonly<Record<string, unknown>>;
  return Object.keys(record).length === 6
    && record.version === STATE_VERSION
    && isWindowState(record);
}

function isWindowState(value: Readonly<Record<string, unknown>> | DesktopWindowState): boolean {
  const record = value as Readonly<Record<string, unknown>>;
  return finiteInteger(record.x)
    && finiteInteger(record.y)
    && finiteInteger(record.width)
    && finiteInteger(record.height)
    && (record.width as number) >= 960
    && (record.width as number) <= 16_384
    && (record.height as number) >= 640
    && (record.height as number) <= 16_384
    && typeof record.maximized === "boolean";
}

function finiteInteger(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value);
}
