import type { AppEvent, TaskBriefReadResult } from "@ohyusu/longo-app-client";
import type { TerminalDeliveryEvidenceSeed } from "@ohyusu/longo-app-client/delivery-evidence";
import { ProjectionStore, type ProjectionCopyRef, type ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { AppProjectionController } from "./app-projection-controller";

export type ProjectionDiagnostic = {
  readonly title: string;
  readonly titleCopy?: ProjectionCopyRef;
  readonly detail: string;
  readonly detailCopy?: ProjectionCopyRef;
};

type DiagnosticSink = (diagnostic: ProjectionDiagnostic) => void;

export interface AdmissionProjection {
  readonly controller: AppProjectionController;
  readonly isSelected: () => boolean;
  readonly release: () => void;
}

interface SessionProjection {
  readonly store: ProjectionStore;
  readonly controller: AppProjectionController;
  readonly dispose: () => void;
}

type ProjectionGlobals = Pick<ProjectionSnapshot,
  | "connection"
  | "productHost"
  | "projects"
  | "sessions"
  | "archivedSessions"
  | "sessionDirectory"
>;

const DRAFT_PREFIX = "$draft:";
const DEFAULT_INACTIVE_PROJECTION_LIMIT = 8;
// Java retains transcripts and evidence, and large artifacts are paged. The
// Renderer keeps a bounded warm cache and counts JavaScript UTF-16 text
// conservatively without allocating another JSON copy to measure it.
const DEFAULT_INACTIVE_PROJECTION_TEXT_BUDGET_BYTES = 48 * 1_024 * 1_024;

/**
 * Owns one independent live projection per Session.
 *
 * Run events are routed by their Java-issued Session identity, so changing the
 * task on screen never disconnects, freezes or redirects a background task.
 * The selected controller is a stable facade for the task currently on screen.
 */
export class SessionProjectionCoordinator {
  readonly selected: AppProjectionController;
  private readonly viewStore: ProjectionStore;
  private readonly onDiagnostic: DiagnosticSink;
  private readonly scheduleVolatileCommit: (commit: () => void) => void;
  private readonly projections = new Map<string, SessionProjection>();
  private readonly pendingAdmissions = new Map<string, number>();
  private readonly measuredTextBytes = new WeakMap<ProjectionSnapshot, number>();
  private globals: ProjectionGlobals;
  private selectedKey: string;
  private readonly inactiveProjectionLimit: number;
  private readonly inactiveProjectionTextBudgetBytes: number;
  private draftSequence = 0;

  constructor(
    viewStore: ProjectionStore,
    onDiagnostic: DiagnosticSink,
    scheduleVolatileCommit: (commit: () => void) => void,
    inactiveProjectionLimit = DEFAULT_INACTIVE_PROJECTION_LIMIT,
    inactiveProjectionTextBudgetBytes = DEFAULT_INACTIVE_PROJECTION_TEXT_BUDGET_BYTES,
  ) {
    if (!Number.isInteger(inactiveProjectionLimit) || inactiveProjectionLimit < 0) {
      throw new Error("Inactive Session projection limit must be a non-negative integer");
    }
    if (!Number.isSafeInteger(inactiveProjectionTextBudgetBytes)
      || inactiveProjectionTextBudgetBytes < 0) {
      throw new Error("Inactive Session projection text budget must be a non-negative safe integer");
    }
    this.viewStore = viewStore;
    this.onDiagnostic = onDiagnostic;
    this.scheduleVolatileCommit = scheduleVolatileCommit;
    this.inactiveProjectionLimit = inactiveProjectionLimit;
    this.inactiveProjectionTextBudgetBytes = inactiveProjectionTextBudgetBytes;
    const initial = viewStore.getSnapshot();
    this.globals = projectionGlobals(initial);
    this.selectedKey = initial.selectedSessionId || this.nextDraftKey();
    this.projections.set(this.selectedKey, this.createProjection(initial));
    this.selected = dynamicController(() => this.selectedProjection().controller);
  }

  displayedSnapshot(): ProjectionSnapshot {
    return this.selectedProjection().store.getSnapshot();
  }

  applyDisplayed(update: (current: ProjectionSnapshot) => ProjectionSnapshot): void {
    this.selectedProjection().store.applyAuthoritative(update);
  }

  applySession(
    sessionId: string,
    update: (current: ProjectionSnapshot) => ProjectionSnapshot,
  ): boolean {
    const target = this.projections.get(sessionId);
    if (target === undefined) return false;
    target.store.applyAuthoritative(update);
    return true;
  }

  snapshotForSession(sessionId: string): ProjectionSnapshot | undefined {
    return this.projections.get(sessionId)?.store.getSnapshot();
  }

  activeRunIdForSession(sessionId: string): string {
    return this.projections.get(sessionId)?.controller.activeRunId() ?? "";
  }

  hasActiveRuns(): boolean {
    return [...this.projections.values()].some(
      (projection) => projection.controller.activeRunId().length > 0,
    );
  }

  /** Pins presentation to the submitted identity, never to later navigation. */
  retainAdmission(sessionId: string, fromDisplayedDraft = false): AdmissionProjection {
    if (sessionId.length === 0 || sessionId.startsWith(DRAFT_PREFIX)) {
      throw new Error("Admission projection requires an exact Session identity");
    }
    let target = this.projections.get(sessionId);
    if (fromDisplayedDraft && this.selectedKey.startsWith(DRAFT_PREFIX)) {
      if (target === undefined) {
        target = this.selectedProjection();
        this.projections.delete(this.selectedKey);
        this.selectedKey = sessionId;
        this.projections.set(sessionId, target);
      } else {
        // An exact retry belongs to this existing Session. Bind the displayed
        // draft now so a later New task or navigation owns a different view.
        this.selectSession(sessionId);
      }
    }
    target ??= this.projectionForSession(sessionId);
    this.pendingAdmissions.set(sessionId, (this.pendingAdmissions.get(sessionId) ?? 0) + 1);
    let released = false;
    return {
      controller: target.controller,
      isSelected: () => this.selectedKey === sessionId,
      release: () => {
        if (released) return;
        released = true;
        const remaining = (this.pendingAdmissions.get(sessionId) ?? 1) - 1;
        if (remaining === 0) this.pendingAdmissions.delete(sessionId);
        else this.pendingAdmissions.set(sessionId, remaining);
        this.evictInactiveProjections();
      },
    };
  }

  selectSession(sessionId: string): void {
    const displayed = this.selectedProjection();
    const existing = this.projections.get(sessionId);
    let target: SessionProjection;
    if (existing !== undefined) {
      target = existing;
    } else if (
      this.selectedKey.startsWith(DRAFT_PREFIX)
      && displayed.store.getSnapshot().selectedSessionId.length === 0
      && displayed.controller.activeRunId().length === 0
    ) {
      // An explicit navigation from an empty draft can reuse the displayed
      // projection. Catalog hydration itself never chooses a Session.
      this.projections.delete(this.selectedKey);
      this.projections.set(sessionId, displayed);
      target = displayed;
    } else {
      target = this.projectionForSession(sessionId);
    }
    this.selectedKey = sessionId;
    this.touchProjection(sessionId, target);
    this.mergeGlobals(target);
    if (target.store.getSnapshot().selectedSessionId !== sessionId) {
      target.controller.selectSession(sessionId);
    }
    this.viewStore.replaceAuthoritative(target.store.getSnapshot());
    this.evictInactiveProjections();
  }

  newTask(): void {
    const selected = this.selectedProjection();
    if (this.selectedKey.startsWith(DRAFT_PREFIX)
      && selected.store.getSnapshot().selectedSessionId.length === 0
      && selected.controller.activeRunId().length === 0) {
      selected.controller.newSession();
      this.viewStore.replaceAuthoritative(selected.store.getSnapshot());
      return;
    }
    const key = this.nextDraftKey();
    const target = this.createProjection(this.viewStore.getSnapshot());
    this.projections.set(key, target);
    this.selectedKey = key;
    this.touchProjection(key, target);
    target.controller.newSession();
    this.viewStore.replaceAuthoritative(target.store.getSnapshot());
    this.evictInactiveProjections();
  }

  removeSession(sessionId: string): void {
    const projection = this.projections.get(sessionId);
    if (projection === undefined) return;
    if (projection.controller.activeRunId().length > 0 || this.pendingAdmissions.has(sessionId)) {
      throw new Error("Cannot remove the projection of an active task");
    }
    if (this.selectedKey === sessionId) {
      throw new Error("Select another task before removing its projection");
    }
    projection.dispose();
    this.projections.delete(sessionId);
  }

  accept(event: AppEvent, delivery?: TerminalDeliveryEvidenceSeed): void {
    if (event.type === "initialized") {
      this.selectedProjection().controller.accept(event, delivery);
      return;
    }
    const target = this.projectionForEvent(event);
    const background = target !== this.selectedProjection();
    if (background && target.store.getSnapshot().sessions !== this.globals.sessions) {
      // Start the event from the current directory. The displayed task may have
      // renamed or archived this background task since its last notification.
      target.store.applyAuthoritative((current) => ({ ...current, sessions: this.globals.sessions }));
    }
    const previousSessions = target.store.getSnapshot().sessions;
    target.controller.accept(event, delivery);
    const current = target.store.getSnapshot();
    if (background && current.sessions !== previousSessions) {
      this.publishSessionSummary(event.sessionId, current);
    }
    this.evictInactiveProjections();
  }

  terminalEvidenceRejected(event: AppEvent, diagnostic: string): void {
    this.projectionForEvent(event).controller.terminalEvidenceRejected(event, diagnostic);
  }

  taskBrief(brief: TaskBriefReadResult): void {
    this.projectionForSession(brief.sessionId).controller.taskBrief(brief);
  }

  controllerForSession(sessionId: string): AppProjectionController {
    return this.projectionForSession(sessionId).controller;
  }

  existingControllerForSession(sessionId: string): AppProjectionController | undefined {
    return this.projections.get(sessionId)?.controller;
  }

  private projectionForEvent(event: AppEvent): SessionProjection {
    if (event.sessionId.length === 0) return this.selectedProjection();
    return this.projectionForSession(event.sessionId);
  }

  private projectionForSession(sessionId: string): SessionProjection {
    const existing = this.projections.get(sessionId);
    if (existing !== undefined) {
      this.touchProjection(sessionId, existing);
      return existing;
    }
    const target = this.createProjection(this.viewStore.getSnapshot());
    this.projections.set(sessionId, target);
    this.touchProjection(sessionId, target);
    target.controller.selectSession(sessionId);
    return target;
  }

  private touchProjection(key: string, projection: SessionProjection): void {
    if (this.projections.get(key) !== projection) return;
    this.projections.delete(key);
    this.projections.set(key, projection);
  }

  private evictInactiveProjections(): void {
    const inactive = [...this.projections.entries()]
      .filter(([key, projection]) =>
        key !== this.selectedKey && !this.pendingAdmissions.has(key)
        && !projection.controller.hasQueuedUserPrompt()
        && projection.controller.activeRunId().length === 0)
      .map(([key, projection]) => ({
        key,
        projection,
        textBytes: this.snapshotTextBytes(projection.store.getSnapshot()),
      }));
    let totalRetainedTextBytes = inactive.reduce((total, item) => total + item.textBytes, 0);
    let retainedCount = inactive.length;
    for (const item of inactive) {
      if (retainedCount <= this.inactiveProjectionLimit
        && totalRetainedTextBytes <= this.inactiveProjectionTextBudgetBytes) break;
      const { key, projection, textBytes } = item;
      projection.dispose();
      this.projections.delete(key);
      retainedCount--;
      totalRetainedTextBytes -= textBytes;
    }
  }

  private snapshotTextBytes(snapshot: ProjectionSnapshot): number {
    // Store publications replace the immutable snapshot. Only the same snapshot
    // can reuse its measurement, and its entry disappears when the snapshot does.
    const measured = this.measuredTextBytes.get(snapshot);
    if (measured !== undefined) return measured;
    const bytes = retainedTextBytes(snapshot);
    this.measuredTextBytes.set(snapshot, bytes);
    return bytes;
  }

  private createProjection(seed: ProjectionSnapshot): SessionProjection {
    const store = new ProjectionStore(withProjectionGlobals(seed, this.globals), {
      scheduleVolatileCommit: this.scheduleVolatileCommit,
    });
    const controller = new AppProjectionController(store, this.onDiagnostic);
    let projection: SessionProjection;
    const dispose = store.subscribe(() => {
      if (this.projections.get(this.selectedKey) === projection) {
        const snapshot = store.getSnapshot();
        this.globals = projectionGlobals(snapshot);
        this.viewStore.replaceAuthoritative(snapshot);
      }
    });
    projection = { store, controller, dispose };
    return projection;
  }

  private publishSessionSummary(sessionId: string, source: ProjectionSnapshot): void {
    if (sessionId.length === 0) return;
    const summary = source.sessions.find((session) => session.id === sessionId);
    if (summary === undefined) return;
    this.globals = {
      ...this.globals,
      sessions: this.globals.sessions.some((session) => session.id === sessionId)
        ? this.globals.sessions.map((session) => session.id === sessionId ? summary : session)
        : [summary, ...this.globals.sessions],
    };
    const selected = this.selectedProjection();
    if (selected.store.getSnapshot() !== source) this.mergeGlobals(selected);
  }

  private mergeGlobals(target: SessionProjection): void {
    target.store.applyAuthoritative((current) => withProjectionGlobals(current, this.globals));
  }

  private selectedProjection(): SessionProjection {
    const selected = this.projections.get(this.selectedKey);
    if (selected === undefined) throw new Error("Selected Session projection is unavailable");
    return selected;
  }

  private nextDraftKey(): string {
    this.draftSequence += 1;
    return `${DRAFT_PREFIX}${this.draftSequence}`;
  }
}

function retainedTextBytes(value: unknown, seen = new WeakSet<object>()): number {
  if (typeof value === "string") return value.length * 2;
  if (value === null || typeof value !== "object" || seen.has(value)) return 0;
  seen.add(value);
  if (Array.isArray(value)) {
    return value.reduce((total, item) => total + retainedTextBytes(item, seen), 0);
  }
  return Object.values(value).reduce(
    (total, item) => total + retainedTextBytes(item, seen),
    0,
  );
}

function projectionGlobals(snapshot: ProjectionSnapshot): ProjectionGlobals {
  return {
    connection: snapshot.connection,
    productHost: snapshot.productHost,
    projects: snapshot.projects,
    sessions: snapshot.sessions,
    archivedSessions: snapshot.archivedSessions,
    sessionDirectory: snapshot.sessionDirectory,
  };
}

function withProjectionGlobals(
  snapshot: ProjectionSnapshot,
  globals: ProjectionGlobals,
): ProjectionSnapshot {
  return {
    ...snapshot,
    ...globals,
  };
}

function dynamicController(resolve: () => AppProjectionController): AppProjectionController {
  return new Proxy({} as AppProjectionController, {
    get: (_target, property) => {
      const controller = resolve();
      const value = Reflect.get(controller, property, controller) as unknown;
      return typeof value === "function" ? value.bind(controller) : value;
    },
  });
}
