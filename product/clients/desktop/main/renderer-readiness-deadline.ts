export interface DeadlineScheduler {
  schedule(callback: () => void, delayMs: number): unknown;
  cancel(handle: unknown): void;
}

const systemScheduler: DeadlineScheduler = {
  schedule(callback, delayMs) {
    const handle = setTimeout(callback, delayMs);
    handle.unref();
    return handle;
  },
  cancel(handle) {
    clearTimeout(handle as ReturnType<typeof setTimeout>);
  },
};

/**
 * Owns exactly one Renderer navigation deadline. Replacing or settling a
 * navigation invalidates callbacks that were already queued by an older one.
 */
export class RendererReadinessDeadline {
  private generation = 0;
  private active: { readonly generation: number; readonly handle: unknown } | undefined;

  constructor(private readonly scheduler: DeadlineScheduler = systemScheduler) {}

  arm(delayMs: number, onElapsed: (generation: number) => void): number {
    if (!Number.isFinite(delayMs) || delayMs <= 0) {
      throw new TypeError("Renderer readiness deadline must be positive");
    }
    this.settle();
    const generation = ++this.generation;
    const handle = this.scheduler.schedule(() => onElapsed(generation), delayMs);
    this.active = { generation, handle };
    return generation;
  }

  isCurrent(generation: number): boolean {
    return this.active?.generation === generation;
  }

  settle(generation?: number): boolean {
    const active = this.active;
    if (active === undefined || generation !== undefined && active.generation !== generation) return false;
    this.active = undefined;
    this.scheduler.cancel(active.handle);
    return true;
  }
}
