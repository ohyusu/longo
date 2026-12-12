import {
  AppProtocolViolation, LongoSessionClient, assertSessionOfferFits, requireSessionObservation, secureRandomUuid, acceptedSessionLookup, readSessionOutputs,
  sessionObject, sessionText, sessionOpaque, readSessionModelProgressPreview, readSessionPauseState, readSessionPauseSupport,
  type OriginalSessionCommand, type SessionAuthorityInfo, type SessionCommandResult,
  type SessionDocument, type SessionTargetParams, type TurnTargetParams, type SessionModelProgressPreview,
  type SessionPauseState, type SessionPauseCauseRef, type SessionPauseSupport,
  type SessionWorkspaceReviewResult, type SessionDeliveryPreviewResult, type SessionDeliveryCommitParams, type SessionDeliveryCommitResult,
} from "@ohyusu/longo-app-client/client";

import { withSessionJournalLock, type SessionIntentStorage } from "./session-journal-storage";
import { parseDeliveries, parseTaskReference, mergeDeliveries, sameDelivery, taskReference } from "./session-task-reference";
export type { SessionIntentStorage } from "./session-journal-storage";

/** Per-browser outstanding offer bound; it does not replace authority command admission. */
export const SESSION_CONTROL_OFFER_LIMIT = 8;

export interface SessionCommandCard {
  readonly original: OriginalSessionCommand;
  readonly result?: SessionCommandResult;
  readonly accepted?: SessionCommandResult;
  readonly lookup?: SessionDocument;
  readonly diagnostic?: string;
  readonly diagnosticObservation?: { readonly source: "BROWSER_LOOKUP"; readonly observedAt: string };
  readonly retired?: boolean;
}
export interface SessionOutputView { readonly reference: SessionDocument; readonly content?: SessionDocument; readonly unavailable?: string; }
export interface SessionOperationReview { readonly interaction: SessionDocument; readonly view: SessionDocument; }
export interface SessionControlState {
  readonly authority: SessionAuthorityInfo;
  readonly parentScope: string;
  readonly submissionReadiness: "UNAVAILABLE" | "READY" | "NOT_READY" | "WAITING_FOR_CAPACITY" | "UNKNOWN";
  readonly commands: readonly SessionCommandCard[];
  readonly instructionDraft: string;
  readonly selection?: TurnTargetParams | SessionTargetParams;
  readonly snapshot?: SessionDocument;
  readonly turn?: SessionDocument;
  /** Only the original pause-state read can establish the gate, causes and source. */
  readonly pauseState?: SessionPauseState;
  readonly pauseSupport: SessionPauseSupport;
  readonly pauseRefreshing: boolean;
  readonly pauseDiagnostic?: string;
  /** Transient text only; not stored with accepted intents or committed outputs. */
  readonly modelProgress?: SessionModelProgressPreview;
  readonly outputs: readonly SessionOutputView[];
  readonly refreshing: boolean;
  readonly interactions: readonly SessionDocument[];
  readonly reviews: readonly SessionOperationReview[];
  readonly workspaceReview?: SessionWorkspaceReviewResult;
  readonly deliveryPreview?: SessionDeliveryPreviewResult;
  readonly deliveryResult?: SessionDeliveryCommitResult;
  readonly deliveryIntents: readonly SessionDeliveryCommitParams[];
  readonly busy: boolean;
  readonly controlsInFlight: readonly OriginalSessionCommand[];
  readonly diagnostic?: string;
}

interface SessionContentRead {
  readonly selected: TurnTargetParams | SessionTargetParams;
  readonly generation: number;
  readonly observed: SessionDocument;
  readonly references: readonly SessionDocument[];
  readonly outputs: readonly SessionOutputView[];
}
interface SessionWorkRetirement {
  readonly original: OriginalSessionCommand;
  readonly accepted: SessionCommandResult;
  readonly observed: SessionCommandCard;
  readonly failure: SessionJournalCapacityError;
}

/** Browser intent retention is a projection. Every observation and explicit retry goes to the original authority. */
export class SessionControlStore {
  private state: SessionControlState;
  private readonly listeners = new Set<() => void>();
  // Unsent edits live only in this workbench. The command journal retains offered originals.
  private readonly instructionDrafts = new Map<string, { owner: SessionTargetParams | TurnTargetParams; text: string; commandKey?: string }>();
  private readonly storageKey: string;
  private storedCommandJournal: string | null;
  private readonly deliveryStorageKey: string;
  private readonly controlOffers = new Map<string, { readonly original: OriginalSessionCommand; readonly pending: Promise<void> }>();
  private refreshInFlight: Promise<void> | undefined;
  private recoveryInFlight: Promise<void> | undefined;
  private contentInFlight: Promise<void> | undefined;
  private modelProgressInFlight: Promise<void> | undefined;
  private pauseRead: { readonly generation: number; readonly epoch: number; readonly selected: TurnTargetParams; readonly pending: Promise<void> } | undefined;
  private pauseObservationEpoch = 0;
  private observationLifetime = 0;
  private contentRead: SessionContentRead | undefined;
  private observationGeneration = 0;
  private refreshGeneration = -1;
  private referenceOpenGeneration = 0;
  constructor(private readonly client: LongoSessionClient, authority: SessionAuthorityInfo, parentScope: string,
    private readonly storage: SessionIntentStorage, private readonly navigate: (ref: TurnTargetParams | SessionTargetParams) => void) {
    this.storageKey = `compileflow.original-session-intents.v1.${sessionOpaque(parentScope)}`;
    this.deliveryStorageKey = `compileflow.original-session-deliveries.v1.${sessionOpaque(parentScope)}`;
    const deliveries = storage.getItem(this.deliveryStorageKey);
    const deliveryIntents = deliveries === null ? [] : parseDeliveries(deliveries);
    this.storedCommandJournal = storage.getItem(this.storageKey);
    const commands = this.storedCommandJournal === null ? [] : parseJournal(this.storedCommandJournal);
    this.state = { authority, parentScope, submissionReadiness: "UNAVAILABLE", commands, instructionDraft: "", outputs: [], refreshing: false, pauseRefreshing: false, pauseSupport: "UNKNOWN", interactions: [], reviews: [], deliveryIntents, busy: false, controlsInFlight: [] };
  }
  getSnapshot = (): SessionControlState => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => this.listeners.delete(listener); };
  private publish(change: Partial<SessionControlState>): void {
    const selection = change.selection;
    this.state = { ...this.state, ...change, ...(selection === undefined ? {} : {
      instructionDraft: this.instructionDrafts.get(instructionSlot(selection))?.text ?? "",
    }) };
    this.listeners.forEach(listener => listener());
  }
  async select(ref: TurnTargetParams | SessionTargetParams): Promise<void> {
    try {
      sessionOpaque(ref.scope); sessionOpaque(ref.sessionId); if ("turnId" in ref) sessionOpaque(ref.turnId);
      if (this.state.busy) throw new Error("Wait for the current Session operation");
      this.clearObservations();
      this.publish({ selection: { ...ref } }); this.navigate(ref); await this.refresh();
    } catch (cause) { this.publish({ diagnostic: message(cause) }); }
  }
  exportReference(): string | undefined {
    if (!this.state.selection || !this.refreshDeliveryJournal()) return undefined;
    return taskReference(this.state.selection, this.state.deliveryIntents);
  }
  private refreshDeliveryJournal = (): boolean => {
    try {
      const deliveryIntents = this.readOriginalDeliveries();
      if (deliveryIntents.length !== this.state.deliveryIntents.length
        || deliveryIntents.some((item, index) => item !== this.state.deliveryIntents[index])) this.publish({ deliveryIntents });
      return true;
    } catch (cause) {
      this.publish({ diagnostic: message(cause) });
      return false;
    }
  };
  async openReference(text: string): Promise<void> {
    const selection = this.state.selection;
    let generation = this.referenceOpenGeneration;
    const current = () => generation === this.referenceOpenGeneration && this.state.selection === selection;
    try {
      if (this.state.busy) throw new Error("Wait for the current Session operation");
      const { ref, deliveryIntents: incoming } = parseTaskReference(text);
      const inspect = () => {
        const stored = this.readOriginalDeliveries();
        const merged = mergeDeliveries(stored, incoming);
        return { needsWrite: merged.length !== stored.length,
          deliveryIntents: merged };
      };
      let observed = inspect();
      generation = ++this.referenceOpenGeneration;
      if (observed.needsWrite) {
        const imported = await withSessionJournalLock(this.storage, this.deliveryStorageKey, () => {
          if (this.state.busy || !current()) return undefined;
          const latest = inspect();
          // A competing tab may have persisted the same originals while we waited.
          if (latest.needsWrite) this.storage.setItem(this.deliveryStorageKey, JSON.stringify(latest.deliveryIntents));
          return latest;
        });
        if (imported === undefined || !current()) return;
        observed = imported;
      }
      this.publish({ deliveryIntents: observed.deliveryIntents });
      if (!this.state.busy && current()) await this.select(ref);
    } catch (cause) { if (current()) this.publish({ diagnostic: message(cause) }); }
  }
  /** Explicit refresh keeps its content wait; periodic observation only waits for authority facts. */
  async refresh(): Promise<void> {
    await this.refreshObservation();
    await this.contentInFlight;
  }
  /** One bounded independent read. A prior selection or pre-offer response cannot restore a stale gate. */
  async refreshPauseState(): Promise<void> {
    const selected = this.state.selection;
    if (selected === undefined || !("turnId" in selected) || this.state.pauseSupport === "UNSUPPORTED") return;
    if (this.pauseRead !== undefined) return this.pauseRead.pending;
    const generation = this.observationGeneration, epoch = this.pauseObservationEpoch;
    const lifetime = this.observationLifetime;
    const current = () => this.state.selection === selected && generation === this.observationGeneration && epoch === this.pauseObservationEpoch;
    const pending = Promise.resolve().then(async () => {
      try {
        if (!current()) return;
        if (this.state.pauseSupport !== "SUPPORTED") {
          const pauseSupport = readSessionPauseSupport({ scope: selected.scope, sessionId: selected.sessionId },
            await this.client.creationReceipt({ scope: selected.scope, sessionId: selected.sessionId }));
          if (!current()) return;
          this.publish({ pauseSupport });
          if (pauseSupport !== "SUPPORTED") { this.clearPauseObservation(); return; }
        }
        if (!current()) return;
        const pauseState = readSessionPauseState(selected, await this.client.pauseState(selected));
        if (!current()) return;
        const { pauseDiagnostic: _diagnostic, ...rest } = this.state; this.state = rest;
        this.publish({ pauseState });
        // Observing this original cause proves its pause control applied; it does not prove source settlement.
        const paused = (card: SessionCommandCard) => {
          if (card.retired || card.original.method !== "turn/pause" || card.accepted === undefined) return false;
          const result = sessionObject(sessionObject(card.accepted.declaration.receipt).result);
          return pauseState.activeCauses.some(cause => stable(cause) === stable(result.causeRef));
        };
        if (this.state.commands.some(paused)) {
          try {
            await this.editCommandJournal(() => {
              if (current()) this.saveCommands(this.state.commands.map(card => paused(card) ? { ...card, retired: true } : card));
            });
          } catch (storageFailure) {
            if (current()) this.publish({ pauseDiagnostic: message(storageFailure) });
          }
        }
      } catch (cause) {
        if (current()) { this.clearPauseObservation(); this.publish({ pauseDiagnostic: message(cause) }); }
      }
    }).finally(() => {
      if (this.pauseRead?.pending === pending) this.pauseRead = undefined;
      this.publish({ pauseRefreshing: this.pauseRead !== undefined });
      // A target change or control offer may need a replacement read, but a stopped
      // observer must not dispatch one after its last in-flight request settles.
      if (lifetime === this.observationLifetime && !current() && this.state.selection !== undefined
        && "turnId" in this.state.selection) void this.refreshPauseState();
    });
    this.pauseRead = { generation, epoch, selected, pending };
    this.publish({ pauseRefreshing: true });
    return pending;
  }
  private clearPauseObservation(): void {
    const { pauseState: _pauseState, pauseDiagnostic: _pauseDiagnostic, ...rest } = this.state;
    this.state = rest; this.publish({});
  }
  /** Publish one complete fixed-cut reference view without waiting for content materialization. */
  private async refreshObservation(): Promise<void> {
    if (this.refreshInFlight !== undefined) {
      const requested = this.observationGeneration; const running = this.refreshGeneration;
      await this.refreshInFlight;
      if (requested === this.observationGeneration && requested !== running) return this.refreshObservation();
      return;
    }
    const selected = this.state.selection;
    if (selected === undefined) return;
    const generation = this.observationGeneration; this.refreshGeneration = generation;
    if (this.pauseRead === undefined) void this.refreshPauseState();
    const current = () => this.state.selection === selected && generation === this.observationGeneration;
    const work = async () => {
      this.publish({ refreshing: true });
      try {
        if (!current()) return;
        const snapshot = requireSessionObservation(await this.client.snapshot({ scope: selected.scope, sessionId: selected.sessionId }));
        if (!current()) return;
        const readiness = await this.client.workspaceReadiness({ scope: selected.scope, sessionId: selected.sessionId });
        if (!current()) return;
        const failure = readiness.preparationFailure[0];
        let diagnostic = readiness.state === "WAITING_FOR_CAPACITY"
          ? "Workspace preparation is queued until a slot becomes available. Refresh to check progress. No submission was sent."
          : failure === undefined ? undefined : failure.reasonCode === "VOLUME_SPACE_BUDGET_EXCEEDED"
          ? "Workspace preparation failed because available disk space is below the required reserve. No submission was sent."
          : "Workspace preparation failed. Review the recorded preparation failure before continuing. No submission was sent.";
        let observed: SessionDocument | undefined;
        const interactions: SessionDocument[] = [];
        let outputs: readonly SessionOutputView[] = [];
        let references: readonly SessionDocument[] = [];
        if ("turnId" in selected) {
          observed = requireSessionObservation(await this.client.turn(selected));
          if (!current()) return;
          const progress = sessionObject(sessionObject(observed.turn).progress);
          const refs = progress.interactionRefs;
          if (Array.isArray(refs)) for (const value of refs) {
            if (!current()) return;
            const ref = sessionObject(value); const turnRef = sessionObject(ref.turnRef); const session = sessionObject(turnRef.sessionRef);
            interactions.push(requireSessionObservation(await this.client.interaction({ scope: sessionText(session.scope),
              sessionId: sessionText(session.sessionId), turnId: sessionText(turnRef.turnId), interactionId: sessionText(ref.interactionId) })));
          }
          if (!current()) return;
          references = await readSessionOutputs(this.client, observed, current);
          if (!current()) return;
          const previous = sameOutputPrefix(this.state.turn, observed)
            ? new Map(this.state.outputs.map(view => [JSON.stringify(view.reference), view])) : new Map<string, SessionOutputView>();
          outputs = references.map(reference => previous.get(JSON.stringify(reference)) ?? { reference });
          if (!current()) return;
          if (progress.state === "TERMINAL") {
            // Local history maintenance cannot invalidate the authority's readable terminal observation.
            try { await this.retireTurn(selected); }
            catch (storageFailure) { diagnostic ??= message(storageFailure); }
          }
        }
        if (!current()) return;
        const { diagnostic: _diagnostic, turn: _turn, ...rest } = this.state;
        this.state = rest;
        // Keep a reviewed proposal only when the exact authority revision and material still match.
        const reviews = this.state.reviews.flatMap(review => {
          const match = matchingInteraction(interactions, review.interaction);
          return match === undefined ? [] : [{ interaction: match, view: review.view }];
        });
        this.publish({ snapshot, ...(observed === undefined ? {} : { turn: observed }), outputs, interactions, reviews,
          submissionReadiness: readiness.state, ...(diagnostic === undefined ? {} : { diagnostic }) });
        if (!current()) return;
        this.queueContent(selected, generation, observed, references, outputs);
        this.queueModelProgress(selected, generation, observed);
      } catch (cause) {
        if (current()) { this.clearObservations(); this.publish({ diagnostic: message(cause) }); }
      }
    };
    const pending = work(); this.refreshInFlight = pending;
    try { await pending; } finally {
      if (this.refreshInFlight === pending) this.refreshInFlight = undefined;
      this.publish({ refreshing: this.refreshInFlight !== undefined || this.contentInFlight !== undefined });
    }
  }
  /** One bounded best-effort read, independent of authority facts and content. No preview is journaled. */
  private queueModelProgress(selected: TurnTargetParams | SessionTargetParams, generation: number,
    observed: SessionDocument | undefined): void {
    if (!("turnId" in selected) || observed === undefined
      || sessionObject(sessionObject(observed.turn).progress).state === "TERMINAL") {
      this.clearModelProgress(); return;
    }
    if (this.modelProgressInFlight !== undefined) return;
    const current = () => this.state.selection === selected && generation === this.observationGeneration
      && this.state.turn !== undefined && sessionObject(sessionObject(this.state.turn.turn).progress).state !== "TERMINAL";
    const work = async () => {
      try {
        const preview = readSessionModelProgressPreview(selected, await this.client.modelProgress(selected));
        if (!current()) return;
        // Each response is a complete bounded prefix. Never append it or promote observationClosed to a task outcome.
        if (preview === undefined) this.clearModelProgress();
        else this.publish({ modelProgress: preview });
      } catch {
        // Observation loss has no effect on accepted commands, the original Turn or committed outputs.
        if (current()) this.clearModelProgress();
      }
    };
    const pending = work(); this.modelProgressInFlight = pending;
    void pending.finally(() => { if (this.modelProgressInFlight === pending) this.modelProgressInFlight = undefined; });
  }
  private clearModelProgress(): void {
    if (this.state.modelProgress === undefined) return;
    const { modelProgress: _modelProgress, ...rest } = this.state;
    this.state = rest; this.publish({});
  }
  private queueContent(selected: TurnTargetParams | SessionTargetParams, generation: number,
    observed: SessionDocument | undefined, references: readonly SessionDocument[], outputs: readonly SessionOutputView[]): void {
    if (observed === undefined || references.length === 0) { this.contentRead = undefined; return; }
    const retained = this.contentRead;
    // observedAt is observation time, not a new semantic cut. Do not starve an in-progress read on every poll.
    if (retained !== undefined && retained.selected === selected && retained.generation === generation
      && sameOutputPrefix(retained.observed, observed) && stable(retained.references) === stable(references)) return;
    // One current RPC and one latest desired cut. Intermediate cuts never accumulate readers or promises.
    this.contentRead = { selected, generation, observed, references, outputs };
    if (this.contentInFlight !== undefined) return;
    const pending = Promise.resolve().then(async () => {
      try {
        while (this.contentRead !== undefined) {
          const read = this.contentRead;
          await this.materializeContent(read);
          if (this.contentRead === read) this.contentRead = undefined;
        }
      } finally {
        if (this.contentInFlight === pending) this.contentInFlight = undefined;
        this.publish({ refreshing: this.refreshInFlight !== undefined || this.contentInFlight !== undefined });
      }
    });
    this.contentInFlight = pending;
  }
  private async materializeContent(read: SessionContentRead): Promise<void> {
    const current = () => this.contentRead === read && this.state.selection === read.selected
      && this.observationGeneration === read.generation && sameOutputPrefix(this.state.turn, read.observed);
    const views = [...read.outputs]; let displayBytes = 0;
    for (const [index, reference] of read.references.entries()) {
      if (!current()) return;
      let view: SessionOutputView;
      try {
        const length = Number(sessionText(reference.byteLength));
        if (!Number.isSafeInteger(length) || length > 262144 || displayBytes + length > 1048576)
          throw new Error("Content exceeds the inline display bound; its original reference is retained");
        // The existing RPC owns settlement. Obsolete replies cannot publish or dispatch the old suffix.
        const content = requireSessionObservation(await this.client.content({ scope: read.selected.scope, sessionId: read.selected.sessionId,
          kind: sessionText(reference.kind) as "MESSAGE" | "TOOL_RESULT" | "ARTIFACT", contentRef: sessionText(reference.contentRef),
          byteLength: sessionText(reference.byteLength), maxBytes: 262144 }));
        displayBytes += length; view = { reference, content };
      } catch (cause) { view = { reference, unavailable: message(cause) }; }
      if (!current()) return;
      views[index] = view;
      // Retained bodies share the same bound with this refresh's newly read prefix.
      let inlineBytes = 0;
      for (let visible = 0; visible < views.length; visible++) {
        const candidate = views[visible]!;
        if (candidate.content === undefined) continue;
        const bytes = Number(sessionText(candidate.reference.byteLength));
        if (inlineBytes + bytes <= 1048576) inlineBytes += bytes;
        else views[visible] = { reference: candidate.reference };
      }
      this.publish({ outputs: [...views] });
    }
  }
  /** Rebuild admission from authority on mount/reconnect. Unknown commands are never offered here. */
  async recoverCommands(stopped: () => boolean = () => false): Promise<void> {
    for (const card of [...this.state.commands]) {
      if (stopped()) return;
      const current = () => !stopped() && this.state.commands.some(item => item.original === card.original && !item.retired);
      if (!current()) continue;
      try { await this.readOriginal(card.original, undefined, current); }
      catch (cause) { if (current()) this.recordLookupDiagnostic(card.original, cause); }
    }
  }
  /** Unsubscribing stops observation only; it never closes the owner or cancels work. */
  observe(intervalMs = 1500): () => void {
    const unwatch = this.storage.watch?.(this.deliveryStorageKey, this.refreshDeliveryJournal);
    if (unwatch) this.refreshDeliveryJournal();
    let stopped = false; let timer: ReturnType<typeof setTimeout> | undefined;
    let cycles = 0;
    const tick = async () => {
      // A remount must not open another recovery scan while the previous observer's RPC settles.
      if (!stopped && this.recoveryInFlight === undefined && cycles++ % 20 === 0) {
        const pending = this.recoverCommands(() => stopped);
        this.recoveryInFlight = pending;
        void pending.finally(() => { if (this.recoveryInFlight === pending) this.recoveryInFlight = undefined; });
      }
      if (!stopped) await this.refreshObservation();
      if (!stopped) timer = setTimeout(() => void tick(), intervalMs);
    };
    void tick();
    return () => {
      if (stopped) return;
      stopped = true; unwatch?.(); if (timer !== undefined) clearTimeout(timer);
      this.observationLifetime++; this.observationGeneration++; this.clearModelProgress();
    };
  }
  async reviewWorkspace(): Promise<void> {
    await this.action(async () => {
      const selected = this.state.selection;
      this.clearWorkspaceObservations();
      if (selected === undefined) throw new Error("Select a task first");
      const review = await this.client.workspaceReview({ scope: selected.scope, sessionId: selected.sessionId });
      if (this.state.selection === selected) this.publish({ workspaceReview: review });
    });
  }
  async previewDelivery(): Promise<void> {
    await this.action(async () => {
      const review = this.state.workspaceReview;
      const { deliveryPreview: _preview, deliveryResult: _result, ...rest } = this.state; this.state = rest; this.publish({});
      if (review === undefined) throw new Error("Review the current Session workspace first");
      const preview = await this.client.deliveryPreview({ scope: review.scope, sessionId: review.sessionId, reviewRef: review.reviewRef });
      if (this.state.workspaceReview === review) this.publish({ deliveryPreview: preview });
    });
  }
  async commitDelivery(message: string): Promise<void> {
    await this.action(async () => {
      const preview = this.state.deliveryPreview;
      if (preview?.outcome !== "READY" || preview.reviewRef !== this.state.workspaceReview?.reviewRef)
        throw new Error("Preview the current reviewed workspace first");
      // Only the original authority can establish which retained operations
      // are complete. Observation never retries a delivery. Do it outside the
      // browser lock, then compare the immutable original again under lock.
      const before = this.readOriginalDeliveries();
      const retired = before.length < 128 || before.some(p => p.scope === preview.scope
        && p.sessionId === preview.sessionId && p.reviewRef === preview.reviewRef)
        ? undefined : await this.completedDelivery(before);
      const { deliveryIntents, params } = await withSessionJournalLock(this.storage, this.deliveryStorageKey, () => {
        if (this.state.deliveryPreview !== preview || preview.reviewRef !== this.state.workspaceReview?.reviewRef)
          throw new Error("Preview the current reviewed workspace first");
        let originals = this.readOriginalDeliveries();
        if (originals.some(p => p.scope === preview.scope && p.sessionId === preview.sessionId && p.reviewRef === preview.reviewRef))
          return { deliveryIntents: originals, params: undefined };
        if (originals.length >= 128 && retired !== undefined) {
          originals = originals.filter((item) => !sameDelivery(item, retired));
        }
        if (originals.length >= 128) throw new Error("No confirmed delivery can be retired. Retained operations were kept.");
        const params = parseDeliveries(JSON.stringify([{ scope: preview.scope, sessionId: preview.sessionId, reviewRef: preview.reviewRef,
          operationId: secureRandomUuid(), expectedHeadOid: preview.headOid, expectedTreeOid: preview.treeOid,
          previewDigest: preview.previewDigest, message: message.trim() }]))[0]!;
        const deliveryIntents = mergeDeliveries(originals, [params]);
        this.storage.setItem(this.deliveryStorageKey, JSON.stringify(deliveryIntents));
        return { deliveryIntents, params };
      });
      this.publish({ deliveryIntents });
      if (params === undefined) throw new Error("This review already has an original delivery; observe or retry that operation");
      const result = await this.client.deliveryCommit(params);
      if (this.state.deliveryPreview === preview) this.publish({ deliveryResult: result });
    });
  }
  private readStoredDeliveries(): readonly SessionDeliveryCommitParams[] {
    const stored = this.storage.getItem(this.deliveryStorageKey);
    return stored === null ? [] : parseDeliveries(stored);
  }
  private readOriginalDeliveries(): readonly SessionDeliveryCommitParams[] {
    // Preserve object identity for active controls without resurrecting a
    // settled original retired by another tab while this page was asleep.
    const stored = this.readStoredDeliveries();
    const previous = this.state.deliveryIntents.filter((item) => stored.some((saved) =>
      saved.operationId === item.operationId || (item.scope === saved.scope && item.sessionId === saved.sessionId
        && item.reviewRef === saved.reviewRef)));
    return mergeDeliveries(previous, stored);
  }
  private async completedDelivery(originals: readonly SessionDeliveryCommitParams[]) {
    for (const original of originals) {
      try {
        const result = await this.client.deliveryReconcile(original);
        const receipt = result.receipt[0];
        if (result.deliveryComplete && receipt && result.operationId === original.operationId
          && result.scope === original.scope && result.sessionId === original.sessionId
          && result.reviewRef === original.reviewRef && receipt.operationId === original.operationId
          && receipt.parentOid === original.expectedHeadOid && receipt.treeOid === original.expectedTreeOid
          && receipt.message === original.message) return original;
      } catch {
        // Unavailable originals are never candidates for retirement.
      }
    }
    return undefined;
  }
  async reconcileDelivery(original: SessionDeliveryCommitParams): Promise<void> {
    await this.action(async () => {
      const selected = this.state.selection;
      if (!this.state.deliveryIntents.includes(original) || selected?.scope !== original.scope || selected.sessionId !== original.sessionId)
        throw new Error("Select the original delivery Session first");
      const { deliveryResult: _result, ...rest } = this.state; this.state = rest; this.publish({});
      const result = await this.client.deliveryReconcile(original);
      if (this.state.selection === selected) this.publish({ deliveryResult: result });
    });
  }
  /** Explicitly reoffers only the retained delivery; Host admission and settlement still govern execution. */
  async retryDelivery(original: SessionDeliveryCommitParams): Promise<void> {
    await this.action(async () => {
      const selected = this.state.selection;
      if (!this.state.deliveryIntents.includes(original) || selected?.scope !== original.scope || selected.sessionId !== original.sessionId)
        throw new Error("Select the original delivery Session first");
      const { deliveryResult: _result, ...rest } = this.state; this.state = rest; this.publish({});
      const result = await this.client.deliveryCommit(original);
      if (this.state.selection === selected) this.publish({ deliveryResult: result });
    });
  }
  private clearWorkspaceObservations(): void {
    const { workspaceReview: _review, deliveryPreview: _preview, deliveryResult: _result, ...rest } = this.state;
    this.state = rest; this.publish({});
  }
  async create(): Promise<void> {
    await this.send({ method: "session/create", params: { parentScope: this.state.parentScope, commandKey: secureRandomUuid(),
      intentVersion: "cfa.command-intent/1", request: this.state.authority.defaultCreateRequest, retryOriginal: false } });
  }
  /** Include hidden Sessions. The command journal cannot restore unsent edits. */
  instructionDraftOwner(): SessionTargetParams | TurnTargetParams | undefined {
    return this.instructionDrafts.values().next().value?.owner;
  }
  editInstruction(text: string): void {
    const selection = this.state.selection;
    if (selection === undefined) return;
    const slot = instructionSlot(selection);
    if (text.length === 0) this.instructionDrafts.delete(slot);
    else this.instructionDrafts.set(slot, { owner: selection, text });
    this.publish({ instructionDraft: text });
  }
  async submit(text: string): Promise<void> {
    if (this.state.submissionReadiness !== "READY") {
      this.publish({ diagnostic: "Workspace readiness has not been confirmed; no submission was sent" }); return;
    }
    const ref = this.state.selection;
    if (ref === undefined || text.length === 0) throw new Error("Select a task and enter input first");
    const request = { input: { content: [{ type: "text", text }] } };
    if (this.unresolvedSubmission(ref, request)) {
      this.publish({ diagnostic: "This original submission is already retained; look up its admission before sending again" }); return;
    }
    const commandKey = secureRandomUuid();
    const draft = this.instructionDrafts.get(instructionSlot(ref));
    if (draft?.text === text) draft.commandKey = commandKey;
    await this.send({ method: "session/submit", params: { scope: ref.scope, sessionId: ref.sessionId,
      commandKey, intentVersion: "cfa.command-intent/1", retryOriginal: false, request } });
  }
  private unresolvedSubmission(ref: SessionTargetParams, request: SessionDocument): boolean {
    return this.state.commands.some(card => card.original.method === "session/submit" && card.accepted === undefined
      && card.original.params.scope === ref.scope && card.original.params.sessionId === ref.sessionId
      && JSON.stringify(card.original.params.request) === JSON.stringify(request));
  }
  async pause(): Promise<void> {
    const selected = this.state.selection;
    if (selected === undefined || !("turnId" in selected) || this.state.pauseSupport !== "SUPPORTED" || this.state.pauseState?.gate !== "OPEN"
      || this.state.turn !== undefined && sessionObject(sessionObject(this.state.turn.turn).progress).state === "TERMINAL") return;
    await this.send({ method: "turn/pause", params: { ...selected, commandKey: secureRandomUuid(),
      intentVersion: this.state.authority.intentVersion, request: { reason: "USER_REQUESTED" }, retryOriginal: false } });
  }
  async resume(causeRef: SessionPauseCauseRef): Promise<void> {
    const selected = this.state.selection, observed = this.state.pauseState;
    if (selected === undefined || !("turnId" in selected) || observed === undefined || this.state.pauseSupport !== "SUPPORTED"
      || !["PAUSE_REQUESTED", "PAUSED"].includes(observed.gate)
      || !observed.activeCauses.some(cause => stable(cause) === stable(causeRef))
      || this.state.turn !== undefined && sessionObject(sessionObject(this.state.turn.turn).progress).state === "TERMINAL") return;
    await this.send({ method: "turn/resume", params: { ...selected, commandKey: secureRandomUuid(),
      intentVersion: this.state.authority.intentVersion, request: { causeRef }, retryOriginal: false } });
  }
  async cancel(): Promise<void> {
    const ref = this.state.selection;
    if (ref === undefined || !("turnId" in ref)) throw new Error("Select an original Turn first");
    await this.send({ method: "turn/cancel", params: { ...ref, commandKey: secureRandomUuid(),
      intentVersion: "cfa.command-intent/1", retryOriginal: false } });
  }
  async review(observation: SessionDocument): Promise<void> {
    await this.action(async () => {
      if (!this.state.interactions.includes(observation)) throw new Error("Refresh the original interaction first");
      const generation = this.observationGeneration;
      this.publish({ reviews: this.state.reviews.filter(review => review.interaction !== observation) });
      const interaction = sessionObject(observation.interaction); const ref = sessionObject(interaction.interactionRef);
      const turn = sessionObject(ref.turnRef); const session = sessionObject(turn.sessionRef);
      const view = requireSessionObservation(await this.client.preparedView({ scope: sessionText(session.scope), sessionId: sessionText(session.sessionId),
        turnId: sessionText(turn.turnId), interactionId: sessionText(ref.interactionId), expectedRevision: sessionText(interaction.revision),
        preparedCallRef: sessionText(interaction.preparedCallRef), preparedCallViewRef: sessionText(interaction.preparedCallViewRef) }));
      if (generation !== this.observationGeneration) return;
      const current = matchingInteraction(this.state.interactions, observation);
      if (current === undefined) throw new Error("Interaction selection changed; refresh before review");
      this.publish({ reviews: [...this.state.reviews.filter(review => review.interaction !== current), { interaction: current, view }] });
    });
  }
  async approve(review: SessionOperationReview): Promise<void> {
    if (!this.state.reviews.includes(review)) throw new Error("Review the original operation before approval");
    const interaction = sessionObject(review.interaction.interaction);
    if (interaction.state !== "PENDING") throw new Error("Original interaction is no longer pending");
    const ref = sessionObject(interaction.interactionRef); const turn = sessionObject(ref.turnRef); const session = sessionObject(turn.sessionRef);
    await this.send({ method: "interaction/respond", params: { scope: sessionText(session.scope), sessionId: sessionText(session.sessionId),
      turnId: sessionText(turn.turnId), interactionId: sessionText(ref.interactionId), commandKey: secureRandomUuid(),
      intentVersion: "cfa.command-intent/1", retryOriginal: false,
      request: { expectedRevision: sessionText(interaction.revision), decision: { kind: "APPROVE", preparedCallRef: sessionText(interaction.preparedCallRef) } } } });
  }
  async reject(observation: SessionDocument): Promise<void> {
    if (!this.state.interactions.includes(observation)) throw new Error("Refresh the original interaction first");
    const interaction = sessionObject(observation.interaction); const ref = sessionObject(interaction.interactionRef);
    const turn = sessionObject(ref.turnRef); const session = sessionObject(turn.sessionRef);
    await this.send({ method: "interaction/respond", params: { scope: sessionText(session.scope), sessionId: sessionText(session.sessionId),
      turnId: sessionText(turn.turnId), interactionId: sessionText(ref.interactionId), commandKey: secureRandomUuid(),
      intentVersion: "cfa.command-intent/1", retryOriginal: false,
      request: { expectedRevision: sessionText(interaction.revision), decision: { kind: "REJECT", reasonCode: "USER_REJECTED" } } } });
  }
  async retry(original: OriginalSessionCommand): Promise<void> {
    if (!this.state.commands.some(card => card.original === original)) throw new Error("Original command is not retained");
    // This explicit user operation keeps the original key and body. Readiness/admission remain server decisions.
    await this.send(original, true);
  }
  async openCommand(original: OriginalSessionCommand): Promise<void> {
    const card = this.state.commands.find(card => card.original === original);
    const target = card?.accepted === undefined ? undefined : commandTarget(card.accepted);
    if (target !== undefined) await this.select(target);
  }
  async lookup(original: OriginalSessionCommand): Promise<void> {
    const navigation = { generation: ++this.observationGeneration };
    try { await this.readOriginal(original, navigation); }
    catch (cause) {
      this.recordLookupDiagnostic(original, cause);
      if (navigation.generation === this.observationGeneration) this.publish({ diagnostic: message(cause) });
    }
  }
  private recordLookupDiagnostic(original: OriginalSessionCommand, cause: unknown): void {
    this.card(original, { diagnostic: message(cause), diagnosticObservation: { source: "BROWSER_LOOKUP", observedAt: new Date().toISOString() } });
  }
  private async readOriginal(original: OriginalSessionCommand, navigation?: { generation: number },
    stillCurrent: () => boolean = () => true): Promise<void> {
    if (!stillCurrent()) return;
    const p = original.params;
    const result = original.method === "session/create"
      ? await this.client.creationCommand({ parentScope: original.params.parentScope, commandKey: p.commandKey })
      : await this.client.command({ scope: original.params.scope, sessionId: original.params.sessionId, commandKey: p.commandKey });
    if (!stillCurrent()) return;
    const lookup = requireSessionObservation(result);
    this.card(original, { lookup });
    if (!stillCurrent()) return;
    const prior = this.state.commands.find(card => card.original === original)?.accepted;
    if (prior === undefined) return; // FOUND alone cannot bind the original actor/request body.
    const accepted = await this.editCommandJournal(() => {
      if (!stillCurrent()) return undefined;
      const current = this.state.commands.find(card => card.original === original);
      if (current?.accepted === undefined) return undefined;
      const receipt = acceptedSessionLookup(original, lookup, current.accepted);
      if (receipt === undefined) return undefined;
      const navigate = navigation !== undefined && navigation.generation === this.observationGeneration;
      this.adopt(original, receipt, navigate, current);
      if (navigate) navigation.generation = this.observationGeneration;
      if (stillCurrent() && isControl(original)) {
        const control = sessionObject(lookup.commandView).control;
        const state = control === undefined ? undefined : sessionObject(sessionObject(control).application).state;
        if (state === "APPLIED" || state === "NOT_APPLIED") this.card(original, { retired: true });
      }
      return receipt;
    });
    if (accepted === undefined || !stillCurrent()) return;
    await this.confirmCreation(original, stillCurrent);
    if (!stillCurrent()) return;
    const target = commandTarget(accepted);
    if (target !== undefined && "turnId" in target && original.method === "session/submit") {
      const turn = requireSessionObservation(await this.client.turn(target));
      if (stillCurrent() && sessionObject(sessionObject(turn.turn).progress).state === "TERMINAL")
        await this.retireTurn(target, stillCurrent);
    }
  }
  /** Runs under the command journal lock. A late receipt must not undo a newer repair or retirement. */
  private adopt(original: OriginalSessionCommand, accepted: SessionCommandResult, navigate: boolean,
    preserve?: SessionCommandCard, retired = false): void {
    const current = this.state.commands.find(card => card.original === original);
    if (current === undefined) throw new Error("This original is no longer retained. Reopen the task to observe it.");
    if (current.accepted !== undefined && stable(current.accepted.declaration.receipt) !== stable(accepted.declaration.receipt))
      throw new Error("The original immutable command receipt changed");
    if (preserve?.accepted !== undefined) accepted = preserve.accepted;
    this.card(original, { accepted, ...(original.method === "session/create" && preserve?.accepted === undefined ? { retired: false } : {}),
      ...(retired ? { retired: true } : {}) });
    if (original.method === "session/submit") {
      const slot = instructionSlot(original.params);
      if (this.instructionDrafts.get(slot)?.commandKey === original.params.commandKey) {
        this.instructionDrafts.delete(slot);
        const visible = this.state.selection !== undefined && instructionSlot(this.state.selection) === slot;
        this.publish(visible ? { instructionDraft: "" } : {});
      }
    }
    const target = commandTarget(accepted);
    if (navigate && target !== undefined) {
      this.clearObservations();
      this.publish({ selection: target }); this.navigate(target);
    }
  }
  private editCommandJournal<T>(update: () => T): Promise<T> {
    return withSessionJournalLock(this.storage, this.storageKey, () => { this.reloadCommandJournal(); return update(); });
  }
  private reloadCommandJournal(): void {
    const raw = this.storage.getItem(this.storageKey);
    if (raw === this.storedCommandJournal) return;
    const latest = raw === null ? [] : parseJournal(raw);
    const local = new Map(this.state.commands.map(card => [card.original.params.commandKey, card]));
    const commands = latest.map(saved => {
      const existing = local.get(saved.original.params.commandKey);
      if (existing === undefined) return saved;
      if (stable(existing.original) !== stable(saved.original)) throw new Error("The retained original command changed");
      // Outstanding reads and controls still hold these exact object references.
      const { accepted: _accepted, retired: _retired, ...observations } = existing;
      const accepted = saved.accepted !== undefined && stable(saved.accepted) === stable(existing.accepted)
        ? existing.accepted : saved.accepted;
      return { ...observations, ...saved, ...(accepted === undefined ? {} : { accepted }), original: existing.original };
    });
    this.storedCommandJournal = raw;
    this.publish({ commands });
  }
  private async confirmCreation(original: OriginalSessionCommand, stillCurrent: () => boolean = () => true): Promise<void> {
    if (!stillCurrent()) return;
    const accepted = this.state.commands.find(card => card.original === original)?.accepted;
    const target = accepted === undefined ? undefined : commandTarget(accepted);
    if (original.method === "session/create" && target !== undefined && accepted !== undefined && !accepted.projectionFailure) {
      const current = () => stillCurrent() && this.state.commands.find(card => card.original === original)?.accepted === accepted;
      try {
        // A receipt (including lookup after a lost ACK) is insufficient while the Host projection is unreadable.
        requireSessionObservation(await this.client.snapshot({ scope: target.scope, sessionId: target.sessionId }));
      } catch (cause) {
        if (current()) {
          try { this.card(original, { diagnostic: `Creation was accepted, but its projection could not be confirmed: ${message(cause)}` }); }
          catch (storageFailure) { this.publish({ diagnostic: message(storageFailure) }); }
        }
        return;
      }
      if (current()) {
        try { await this.editCommandJournal(() => { if (current()) this.card(original, { retired: true }); }); }
        catch (storageFailure) { if (current()) this.publish({ diagnostic: message(storageFailure) }); }
      }
    }
  }
  private async retireTurn(target: TurnTargetParams, stillCurrent: () => boolean = () => true): Promise<void> {
    const matches = (card: SessionCommandCard) => {
      const ref = card.accepted === undefined ? undefined : commandTarget(card.accepted);
      return !card.retired && card.original.method === "session/submit" && ref !== undefined && "turnId" in ref
        && ref.scope === target.scope && ref.sessionId === target.sessionId && ref.turnId === target.turnId;
    };
    if (stillCurrent() && this.state.commands.some(matches)) await this.editCommandJournal(() => {
      if (stillCurrent()) this.saveCommands(this.state.commands.map(card => matches(card) ? { ...card, retired: true } : card));
    });
  }
  private async send(command: OriginalSessionCommand, retryOriginal = false): Promise<void> {
    let acceptedOriginal: OriginalSessionCommand | undefined;
    let retirement: SessionWorkRetirement | undefined;
    const generation = this.observationGeneration, lifetime = this.observationLifetime;
    let original = command;
    const retainedControl = () => this.state.commands.find(card => sameControl(card.original, command)
      && (command.method !== "turn/pause" || !card.retired));
    const previous = !retryOriginal && isControl(command) ? retainedControl() : undefined;
    if (previous !== undefined) { original = previous.original; retryOriginal = true; }
    const work = async () => {
      // Work already queued from a current snapshot may append after another renderer releases the lock.
      if (!retryOriginal && !isControl(command) && this.storage.getItem(this.storageKey) !== this.storedCommandJournal) {
        throw new Error("Another workbench changed the retained commands. Reopen this task before sending new work.");
      }
      const offeredCard = await this.editCommandJournal(() => {
        if (!retryOriginal && isControl(command)) {
          const retained = retainedControl();
          if (retained !== undefined) { original = retained.original; retryOriginal = true; }
        }
        if (retryOriginal) {
          const retained = this.state.commands.find(card => card.original === original);
          if (retained === undefined) throw new Error("This original is no longer retained. Reopen the task to observe it.");
          return retained;
        }
        if (command.method === "session/submit" && this.unresolvedSubmission(command.params, command.params.request))
          throw new Error("This original submission is already retained; look up its admission before sending again");
        const control = isControl(command);
        const active = this.state.commands.filter(card => !card.retired && isControl(card.original) === control);
        if (active.length >= 128) throw new Error(control
          ? "Unconfirmed control capacity reached; look up or retry the original control"
          : "Unconfirmed or active work capacity reached; control commands remain available");
        original = parseRetained(JSON.stringify([command]))[0]!;
        try { assertSessionOfferFits(original); }
        catch (cause) {
          if (!(cause instanceof AppProtocolViolation) || cause.reasonCode !== "client.request-too-large") throw cause;
          throw new Error("This request is too large to send. Shorten the input and try again.");
        }
        const card: SessionCommandCard = { original };
        this.saveCommands([...this.state.commands, card]);
        return card;
      });
      try {
        if (isPauseControl(original)) { this.pauseObservationEpoch++; this.clearPauseObservation(); }
        const result = await this.client.offer(original, retryOriginal);
        this.card(original, { result });
        if (result.disposition === "ACCEPTED") {
          try {
            await this.editCommandJournal(() => {
              const current = this.state.commands.find(card => card.original === original);
              const newer = current?.accepted !== offeredCard.accepted || current?.retired !== offeredCard.retired;
              this.adopt(original, result, generation === this.observationGeneration, newer ? current : undefined);
            });
            acceptedOriginal = original;
          } catch (cause) {
            if (!(cause instanceof SessionJournalCapacityError) || isControl(original)) throw cause;
            const observed = this.state.commands.find(card => card.original === original);
            if (observed === undefined) throw cause;
            const newer = observed.accepted !== offeredCard.accepted || observed.retired !== offeredCard.retired;
            const accepted = newer && observed.accepted !== undefined ? observed.accepted : result;
            if (accepted.projectionFailure) throw cause;
            retirement = { original, accepted, observed, failure: cause };
          }
        }
      } catch (cause) {
        this.card(original, { diagnostic: `Acceptance was not confirmed: ${message(cause)}` });
        throw cause;
      }
    };
    if (isControl(original)) await this.controlAction(original, work);
    else await this.action(work);
    if (isPauseControl(original) && lifetime === this.observationLifetime) void this.refreshPauseState();
    // Projection observation must never keep the command channel occupied after the offer completes.
    if (retirement !== undefined) {
      try { await this.retireAcceptedWork(retirement, generation); }
      catch (cause) {
        const current = this.state.commands.find(card => card.original === original);
        if (current !== undefined && current.accepted === retirement.observed.accepted && current.retired === retirement.observed.retired
          && current.result === retirement.observed.result && this.storage.getItem(this.storageKey) === this.storedCommandJournal) {
          this.card(original, { diagnostic: `Acceptance was not confirmed: ${message(cause)}` });
          if (generation === this.observationGeneration) this.publish({ diagnostic: message(cause) });
        }
      }
    }
    if (acceptedOriginal !== undefined) await this.confirmCreation(acceptedOriginal);
  }
  /** A fresh accepted reply can settle a full old journal without first storing an active receipt. */
  private async retireAcceptedWork({ original, accepted, observed, failure }: SessionWorkRetirement, generation: number): Promise<void> {
    const target = commandTarget(accepted);
    if (original.method === "session/submit" && target !== undefined && "turnId" in target) {
      const turn = requireSessionObservation(await this.client.turn(target));
      if (sessionObject(sessionObject(turn.turn).progress).state !== "TERMINAL") throw failure;
    } else if (original.method === "session/create" && target !== undefined) {
      requireSessionObservation(await this.client.snapshot({ scope: target.scope, sessionId: target.sessionId }));
    } else throw failure;
    await this.editCommandJournal(() => {
      const current = this.state.commands.find(card => card.original === original);
      if (current === undefined) return; // A newer renderer may already have retired and pruned it.
      if (current.accepted !== undefined && stable(current.accepted.declaration.receipt) !== stable(accepted.declaration.receipt))
        throw new Error("The original immutable command receipt changed");
      const newer = current.accepted !== observed.accepted || current.retired !== observed.retired;
      if (original.method === "session/create" && (newer || current.result !== observed.result)) return;
      if (!newer && current.result !== observed.result) return; // A later offer owns its unpersisted observation.
      const preserve = newer ? current : undefined;
      if ((preserve?.accepted ?? accepted).projectionFailure) throw failure;
      this.adopt(original, accepted, generation === this.observationGeneration, preserve, true);
    });
  }
  private card(original: OriginalSessionCommand, update: Partial<SessionCommandCard>): void {
    const commands = this.state.commands.map(card => {
      if (card.original !== original) return card;
      const { diagnostic: _diagnostic, diagnosticObservation: _diagnosticObservation, ...confirmed } = card;
      const clearDiagnostic = (update.accepted !== undefined && !update.accepted.projectionFailure)
        || (update.lookup !== undefined && card.diagnosticObservation?.source === "BROWSER_LOOKUP")
        || update.diagnostic !== undefined;
      return { ...(clearDiagnostic ? confirmed : card), ...update };
    });
    if (update.accepted !== undefined || update.retired !== undefined) this.saveCommands(commands);
    else {
      checkActiveWorkBudget(commands);
      this.publish({ commands });
    }
  }
  private saveCommands(commands: readonly SessionCommandCard[]): void {
    const previousRetired = new Set(this.state.commands.filter(card => card.retired).map(card => card.original));
    const newlyRetired = commands.filter(card => card.retired && !previousRetired.has(card.original));
    const newSet = new Set(newlyRetired);
    commands = [...commands.filter(card => !newSet.has(card)), ...newlyRetired];
    const history = commands.filter(card => card.retired).slice(-32);
    while (history.length > 0 && JSON.stringify(history.map(journalEntry)).length > 262144) history.shift();
    let retained = commands.filter(card => !card.retired || history.includes(card));
    checkActiveWorkBudget(retained);
    let serialized = JSON.stringify(retained.map(journalEntry));
    let bytes = new TextEncoder().encode(serialized).length;
    while (bytes > 4_194_304 && history.length > 0) {
      const expired = history.shift()!;
      retained = retained.filter(card => card !== expired);
      serialized = JSON.stringify(retained.map(journalEntry));
      bytes = new TextEncoder().encode(serialized).length;
    }
    if (bytes > 4_194_304) throw new SessionJournalCapacityError("Retained command size exceeded; original intents were preserved");
    const previous = this.state.commands;
    const changed = retained.length !== previous.length || retained.some((card, i) => !sameJournalEntry(card, previous[i]!));
    if (changed) {
      // A disconnected renderer can still receive late reads after a new renderer takes control.
      // Its local observations remain displayable, but its older journal cannot replace newer work.
      if (this.storage.getItem(this.storageKey) !== this.storedCommandJournal)
        throw new Error("Another workbench changed the retained commands. Reopen this task before sending new work.");
      this.storage.setItem(this.storageKey, serialized);
      this.storedCommandJournal = serialized;
    }
    this.publish({ commands: retained });
  }
  private clearObservations(): void {
    // A failed observation retires pending reads too; readable metadata cannot reauthorize their old bodies.
    this.observationGeneration++;
    this.contentRead = undefined;
    this.pauseObservationEpoch++; this.clearPauseObservation();
    this.clearWorkspaceObservations();
    const { snapshot: _snapshot, turn: _turn, modelProgress: _modelProgress, diagnostic: _diagnostic, ...rest } = this.state;
    this.state = { ...rest, outputs: [], interactions: [], reviews: [], submissionReadiness: "UNAVAILABLE", pauseSupport: "UNKNOWN" }; this.publish({});
  }
  /** Only outstanding RPCs live here. The retained journal and authority remain the command facts. */
  private async controlAction(original: OriginalSessionCommand, work: () => Promise<void>): Promise<void> {
    const identity = controlIdentity(original);
    const running = this.controlOffers.get(identity);
    if (running !== undefined) return running.pending;
    if (this.controlOffers.size >= SESSION_CONTROL_OFFER_LIMIT) {
      this.publish({ diagnostic: "Too many outstanding control requests; observe or retry the original control after one settles" });
      return;
    }
    const generation = this.observationGeneration;
    // Register before invoking work or notifying subscribers; duplicate clicks join this exact offer.
    const pending = Promise.resolve().then(work).catch(cause => {
      if (generation === this.observationGeneration) this.publish({ diagnostic: message(cause) });
    }).finally(() => {
      if (this.controlOffers.get(identity)?.pending === pending) this.controlOffers.delete(identity);
      this.publishControls();
    });
    this.controlOffers.set(identity, { original, pending }); this.publishControls();
    await pending;
  }
  private publishControls(): void {
    this.publish({ controlsInFlight: [...this.controlOffers.values()].map(offer => offer.original) });
  }
  private async action(work: () => Promise<void>): Promise<void> {
    if (this.state.busy) throw new Error("Wait for the current Session operation");
    const generation = this.observationGeneration;
    this.publish({ busy: true });
    try { await work(); } catch (cause) {
      if (generation === this.observationGeneration) this.publish({ diagnostic: message(cause) });
    } finally { this.publish({ busy: false }); }
  }
}
function checkActiveWorkBudget(commands: readonly SessionCommandCard[]): void {
  const activeWork = commands.filter(card => !card.retired && !isControl(card.original)).map(journalEntry);
  if (new TextEncoder().encode(JSON.stringify(activeWork)).length > 3_145_728)
    throw new SessionJournalCapacityError("Retained work size exceeded; control capacity remains available");
}
class SessionJournalCapacityError extends Error {
  constructor(message: string) { super(message); this.name = "SessionJournalCapacityError"; }
}
function instructionSlot(ref: SessionTargetParams): string {
  return JSON.stringify([ref.scope, ref.sessionId]);
}

function matchingInteraction(interactions: readonly SessionDocument[], observed: SessionDocument): SessionDocument | undefined {
  const material = stable(observed.interaction);
  return interactions.find(current => stable(current.interaction) === material);
}

/** Same ReadCut.samePrefix projection, never permission to skip a current content read. */
function sameOutputPrefix(previous: SessionDocument | undefined, observed: SessionDocument): boolean {
  if (previous === undefined || observed.apiVersion === undefined || previous.apiVersion !== observed.apiVersion
    || previous.readCut === undefined || observed.readCut === undefined) return false;
  const left = sessionObject(previous.readCut), right = sessionObject(observed.readCut);
  return ["scope", "revision", "viewRef"].every(key => typeof left[key] === "string" && left[key] === right[key]);
}
function message(cause: unknown): string {
  return (cause instanceof Error || cause instanceof DOMException ? cause.message : "Session request unavailable").slice(0, 512);
}
function parseRetained(text: string): OriginalSessionCommand[] {
  if (text.length > 4_194_304) throw new Error("Retained command size exceeded");
  const value: unknown = JSON.parse(text);
  if (!Array.isArray(value) || value.length > 288) throw new Error("Invalid original command journal");
  return value.map(raw => {
    const value = sessionObject(raw); const p = sessionObject(value.params); const method = sessionText(value.method);
    if (!["session/create", "session/submit", "turn/cancel", "turn/pause", "turn/resume", "interaction/respond"].includes(method)
      || p.intentVersion !== "cfa.command-intent/1" || p.retryOriginal !== false) throw new Error("Invalid original command journal");
    sessionOpaque(p.commandKey);
    if (method === "session/create") sessionOpaque(p.parentScope);
    else { sessionOpaque(p.scope); sessionOpaque(p.sessionId); }
    if (["turn/cancel", "turn/pause", "turn/resume", "interaction/respond"].includes(method)) sessionOpaque(p.turnId);
    if (method === "interaction/respond") sessionOpaque(p.interactionId);
    if (method !== "turn/cancel") sessionObject(p.request);
    const expected = method === "session/create" ? ["parentScope", "commandKey", "intentVersion", "request", "retryOriginal"]
      : method === "session/submit" ? ["scope", "sessionId", "commandKey", "intentVersion", "request", "retryOriginal"]
      : method === "turn/cancel" ? ["scope", "sessionId", "turnId", "commandKey", "intentVersion", "retryOriginal"]
      : method === "turn/pause" || method === "turn/resume" ? ["scope", "sessionId", "turnId", "commandKey", "intentVersion", "request", "retryOriginal"]
      : ["scope", "sessionId", "turnId", "interactionId", "commandKey", "intentVersion", "request", "retryOriginal"];
    if (Object.keys(value).sort().join(",") !== "method,params" || Object.keys(p).sort().join(",") !== expected.sort().join(","))
      throw new Error("Invalid original command journal");
    freeze(value);
    return value as unknown as OriginalSessionCommand;
  });
}

function freeze(value: unknown, depth = 0): void {
  if (depth > 32) throw new Error("Original command nesting exceeded");
  if (typeof value !== "object" || value === null) return;
  for (const nested of Object.values(value)) freeze(nested, depth + 1);
  Object.freeze(value);
}

function isPauseControl(original: OriginalSessionCommand): boolean { return original.method === "turn/pause" || original.method === "turn/resume"; }
function isControl(original: OriginalSessionCommand): boolean { return original.method === "turn/cancel" || original.method === "interaction/respond" || isPauseControl(original); }
function commandTarget(accepted: SessionCommandResult): SessionTargetParams | TurnTargetParams | undefined {
  const result = sessionObject(sessionObject(accepted.declaration.receipt).result);
  const interaction = result.interactionRef === undefined ? undefined : sessionObject(result.interactionRef);
  const turn = result.turnRef === undefined ? (interaction === undefined ? undefined : sessionObject(interaction.turnRef)) : sessionObject(result.turnRef);
  const session = result.sessionRef === undefined ? (turn === undefined ? undefined : sessionObject(turn.sessionRef)) : sessionObject(result.sessionRef);
  return session === undefined ? undefined : { scope: sessionText(session.scope), sessionId: sessionText(session.sessionId),
    ...(turn === undefined ? {} : { turnId: sessionText(turn.turnId) }) };
}
/** Only these fields are durable. Lookup diagnostics and new reads of the same receipt are observations. */
function journalEntry({ original, accepted, retired }: SessionCommandCard): SessionCommandCard {
  return { original, ...(accepted === undefined ? {} : { accepted }), ...(retired ? { retired: true } : {}) };
}
function sameJournalEntry(card: SessionCommandCard, previous: SessionCommandCard): boolean {
  return card.original === previous.original && Boolean(card.retired) === Boolean(previous.retired)
    && (card.accepted === previous.accepted || stable(card.accepted) === stable(previous.accepted));
}
function parseJournal(text: string): SessionCommandCard[] {
  if (text.length > 4_194_304) throw new Error("Retained command size exceeded");
  const entries: unknown = JSON.parse(text);
  if (!Array.isArray(entries) || entries.length > 288) throw new Error("Invalid original command journal");
  return entries.map((raw): SessionCommandCard => {
    const entry = sessionObject(raw);
    const original = parseRetained(JSON.stringify([entry.original ?? entry]))[0]!;
    if (entry.accepted === undefined) return { original };
    const saved = sessionObject(entry.accepted);
    const observed = acceptedSessionLookup(original, { scope: saved.scope!, status: "FOUND",
      commandView: { receipt: sessionObject(saved.declaration).receipt! } }, saved as unknown as SessionCommandResult)!;
    const accepted = { ...observed, projectionFailure: sessionText(saved.projectionFailure) };
    return { original, accepted, ...(entry.retired === true && !accepted.projectionFailure ? { retired: true } : {}) };
  }).filter(card => {
    // Older clients journaled a submission before validating the wire size. Only
    // discard originals that could not fit even the shorter retry frame. A missing
    // receipt by itself never proves a command was not sent.
    if (card.accepted !== undefined || card.original.method !== "session/submit") return true;
    try { assertSessionOfferFits(card.original, true); return true; }
    catch (cause) {
      if (cause instanceof AppProtocolViolation && cause.reasonCode === "client.request-too-large") return false;
      throw cause;
    }
  });
}

function sameControl(a: OriginalSessionCommand, b: OriginalSessionCommand): boolean {
  if (!isControl(a) || a.method !== b.method) return false;
  return controlIdentity(a) === controlIdentity(b);
}
function controlIdentity(original: OriginalSessionCommand): string {
  const { commandKey: _key, retryOriginal: _retry, ...params } = original.params;
  return stable({ method: original.method, params });
}

function stable(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(stable).join(",")}]`;
  if (value !== null && typeof value === "object") return `{${Object.entries(value).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)
    .map(([key, item]) => `${JSON.stringify(key)}:${stable(item)}`).join(",")}}`;
  return JSON.stringify(value);
}
