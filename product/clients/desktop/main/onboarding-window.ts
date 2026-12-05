export interface DesktopWorkArea {
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly height: number;
}

export interface OnboardingWindowBounds extends DesktopWorkArea {
  readonly minWidth: number;
  readonly minHeight: number;
}

const TARGET_WIDTH = 680;
const TARGET_HEIGHT = 800;
const MINIMUM_WIDTH = 560;
const MINIMUM_HEIGHT = 600;
const WORK_AREA_MARGIN = 32;

/** Keeps the complete first-run decision surface inside the selected display work area. */
export function onboardingWindowBounds(workArea: DesktopWorkArea): OnboardingWindowBounds {
  if (![workArea.x, workArea.y, workArea.width, workArea.height].every(Number.isFinite)
    || workArea.width < 1 || workArea.height < 1) {
    throw new Error("Desktop onboarding requires one finite positive display work area");
  }
  const width = fittedDimension(workArea.width, TARGET_WIDTH, MINIMUM_WIDTH);
  const height = fittedDimension(workArea.height, TARGET_HEIGHT, MINIMUM_HEIGHT);
  return Object.freeze({
    x: Math.round(workArea.x + (workArea.width - width) / 2),
    y: Math.round(workArea.y + (workArea.height - height) / 2),
    width,
    height,
    minWidth: Math.min(MINIMUM_WIDTH, width),
    minHeight: Math.min(MINIMUM_HEIGHT, height),
  });
}

function fittedDimension(available: number, target: number, minimum: number): number {
  if (available <= minimum) return Math.floor(available);
  return Math.floor(Math.min(target, Math.max(minimum, available - WORK_AREA_MARGIN)));
}
