import {
  type SyntaxStyle,
  type TextareaRenderable,
  type TreeSitterClient,
} from "@opentui/core";
import { useKeyboard, usePaste } from "@opentui/react";
import { useRef, useState, useSyncExternalStore } from "react";
import type { TerminalUsageProjection } from "@ohyusu/longo-app-client";
import type {
  ApprovalScope,
  SessionForkModelProfile,
} from "@ohyusu/longo-app-client";
import {
  boundComposerText,
  MAX_COMPOSER_CHARACTERS,
  normalizeComposerSubmission,
  prepareComposerPasteBytes,
  singleLineComposerCommand,
} from "./composer.js";
import type {
  TerminalActivity,
  TerminalApprovalGrantPanel,
  TerminalConversationItem,
  TerminalSessionPicker,
  TerminalSnapshot,
} from "./projection.js";
import type { TerminalDeliveryEvidence } from "@ohyusu/longo-app-client/delivery-evidence";
import type { TerminalArtifactViewer } from "./artifact-viewer.js";

export interface TerminalAppController {
  readonly subscribe: (listener: () => void) => () => void;
  readonly getSnapshot: () => TerminalSnapshot;
  start(prompt: string, delivery?: "workspace-change"): Promise<boolean>;
  steer(text: string): Promise<boolean>;
  followUp(text: string): Promise<boolean>;
  respondApproval(
    outcome: "APPROVED" | "DENIED",
    scope?: ApprovalScope,
    displayedApprovalId?: string,
  ): Promise<void>;
  cancel(): Promise<void>;
  openSessionPicker(query?: string): Promise<void>;
  openSessionLineage(query?: string): Promise<void>;
  searchSessions(query: string): void;
  searchSessionCatalog(): Promise<void>;
  moveSessionSelection(delta: number): void;
  moveSessionPage(direction: -1 | 1): Promise<void>;
  chooseSession(): Promise<boolean>;
  closeSessionPicker(): void;
  newSession(): boolean;
  forkSession(profile?: SessionForkModelProfile, sourceVersion?: number): Promise<boolean>;
  recoverSession(profile?: SessionForkModelProfile): Promise<string | undefined>;
  prepareDeliveryRecovery(): string | undefined;
  refreshSessionTranscript(): Promise<boolean>;
  openArtifact(artifactIndex: number): Promise<boolean>;
  nextArtifactPage(): Promise<boolean>;
  previousArtifactPage(): boolean;
  closeArtifact(): void;
  openApprovalGrants(): Promise<void>;
  moveApprovalGrantSelection(delta: number): void;
  revokeSelectedApprovalGrant(): Promise<boolean>;
  closeApprovalGrants(): void;
}

export interface TerminalAppProps {
  readonly controller: TerminalAppController;
  readonly syntaxStyle: SyntaxStyle;
  readonly treeSitterClient?: TreeSitterClient;
  readonly onExit: () => void;
}

export function TerminalApp({ controller, syntaxStyle, treeSitterClient, onExit }: TerminalAppProps) {
  const snapshot = useSyncExternalStore(
    controller.subscribe,
    controller.getSnapshot,
    controller.getSnapshot,
  );
  const [composerValue, setComposerValue] = useState("");
  const composerValueRef = useRef("");
  const [composerEpoch, setComposerEpoch] = useState(0);
  const [composerNotice, setComposerNotice] = useState("");
  const [controlPending, setControlPending] = useState(false);

  const submitStartOrSteer = (raw: string): void => {
    const value = normalizeComposerSubmission(raw);
    if (value === undefined || controlPending || controller.getSnapshot().phase === "starting") return;
    const command = singleLineComposerCommand(value);
    if (snapshot.phase === "ready") {
      if (command === "/exit" || command === "/quit") {
        composerValueRef.current = "";
        setComposerValue("");
        onExit();
        return;
      }
      if (command === "/new") {
        composerValueRef.current = "";
        setComposerValue("");
        setComposerEpoch((current) => current + 1);
        controller.newSession();
        return;
      }
      if (command === "/recover" || command === "/recover --current-model-profile") {
        const profile = command.endsWith("--current-model-profile")
          ? "CURRENT"
          : "INHERIT";
        composerValueRef.current = "";
        setComposerValue("");
        setComposerEpoch((current) => current + 1);
        setControlPending(true);
        void controller.recoverSession(profile)
          .then((draft) => {
            if (draft !== undefined && composerValueRef.current === "") {
              composerValueRef.current = draft;
              setComposerValue(draft);
              setComposerEpoch((current) => current + 1);
            }
          })
          .finally(() => setControlPending(false));
        return;
      }
      if (command === "/verify") {
        const draft = controller.prepareDeliveryRecovery();
        composerValueRef.current = draft ?? "";
        setComposerValue(draft ?? "");
        setComposerNotice("");
        setComposerEpoch((current) => current + 1);
        return;
      }
      if (command === "/fork" || command?.startsWith("/fork ")) {
        const fork = parseForkCommand(command);
        if (fork === undefined) {
          setComposerNotice("Invalid /fork; use /fork [--at N] [--current-model-profile]");
          return;
        }
        composerValueRef.current = "";
        setComposerValue("");
        setComposerNotice("");
        setComposerEpoch((current) => current + 1);
        setControlPending(true);
        void controller.forkSession(
          fork.profile,
          fork.sourceVersion,
        )
          .finally(() => setControlPending(false));
        return;
      }
      if (command === "/history") {
        composerValueRef.current = "";
        setComposerValue("");
        setComposerEpoch((current) => current + 1);
        setControlPending(true);
        void controller.refreshSessionTranscript()
          .finally(() => setControlPending(false));
        return;
      }
      if (command === "/permissions") {
        composerValueRef.current = "";
        setComposerValue("");
        setComposerNotice("");
        setComposerEpoch((current) => current + 1);
        void controller.openApprovalGrants().catch(() => undefined);
        return;
      }
      if (command === "/branches" || command?.startsWith("/branches ")) {
        const query = command.slice("/branches".length).trim();
        composerValueRef.current = "";
        setComposerValue("");
        setComposerEpoch((current) => current + 1);
        void controller.openSessionLineage(query).catch(() => undefined);
        return;
      }
      if (command === "/resume" || command?.startsWith("/resume ")) {
        const query = command.slice("/resume".length).trim();
        composerValueRef.current = "";
        setComposerValue("");
        setComposerEpoch((current) => current + 1);
        void controller.openSessionPicker(query).catch(() => undefined);
        return;
      }
      if (command === "/artifact" || command?.startsWith("/artifact ")) {
        const artifactIndex = parseArtifactCommand(command);
        if (artifactIndex === undefined) {
          setComposerNotice("Invalid /artifact; use /artifact <positive artifact number>");
          return;
        }
        composerValueRef.current = "";
        setComposerValue("");
        setComposerNotice("");
        setComposerEpoch((current) => current + 1);
        setControlPending(true);
        void controller.openArtifact(artifactIndex)
          .finally(() => setControlPending(false));
        return;
      }
      let prompt = value;
      let delivery: "workspace-change" | undefined;
      if (command !== undefined && /^\/implement(?:[ \t]|$)/u.test(command)) {
        prompt = value.trimStart().slice("/implement".length).trimStart();
        if (!prompt) {
          setComposerNotice("Use /implement <task> to request a workspace change");
          return;
        }
        delivery = "workspace-change";
      } else if (command !== undefined) {
        setComposerNotice("Unknown command; add a newline to send literal slash-prefixed text");
        return;
      }
      setControlPending(true);
      void controller.start(prompt, delivery).then((accepted) => {
        if (accepted && composerValueRef.current === raw) {
          composerValueRef.current = "";
          setComposerValue("");
          setComposerNotice("");
          setComposerEpoch((current) => current + 1);
        }
      }).catch(() => undefined).finally(() => setControlPending(false));
      return;
    }
    if (snapshot.phase !== "running" || !snapshot.steerAvailable || controlPending) return;
    setControlPending(true);
    void controller.steer(value)
      .then((accepted) => {
        if (accepted && composerValueRef.current === raw) {
          composerValueRef.current = "";
          setComposerValue("");
          setComposerNotice("");
          setComposerEpoch((current) => current + 1);
        }
      })
      .finally(() => setControlPending(false));
  };

  const submitFollowUp = (): void => {
    const raw = composerValueRef.current;
    const value = normalizeComposerSubmission(raw);
    if (value === undefined || snapshot.phase !== "running"
      || !snapshot.followUpAvailable || controlPending) return;
    setControlPending(true);
    void controller.followUp(value)
      .then((accepted) => {
        if (accepted && composerValueRef.current === raw) {
          composerValueRef.current = "";
          setComposerValue("");
          setComposerNotice("");
          setComposerEpoch((current) => current + 1);
        }
      })
      .finally(() => setControlPending(false));
  };

  useKeyboard((key) => {
    if (key.ctrl && key.name === "c") {
      key.preventDefault();
      key.stopPropagation();
      if (snapshot.phase === "running") void controller.cancel();
      else if (snapshot.phase !== "closing" && snapshot.phase !== "closed") onExit();
      return;
    }
    if (snapshot.artifactViewer !== undefined) {
      const previous = key.name === "left" || key.name === "p";
      const next = key.name === "right" || key.name === "n";
      if (key.name === "escape" || previous || next) {
        key.preventDefault();
        key.stopPropagation();
      }
      if (key.name === "escape") controller.closeArtifact();
      if (previous) controller.previousArtifactPage();
      if (next) void controller.nextArtifactPage().catch(() => undefined);
      return;
    }
    if (snapshot.sessionPicker !== undefined) {
      if (key.ctrl && key.name === "f" && snapshot.sessionPicker.catalogSearch) {
        key.preventDefault();
        key.stopPropagation();
        void controller.searchSessionCatalog();
        return;
      }
      if (snapshot.sessionPicker.page && (key.name === "pageup" || key.name === "pagedown")) {
        key.preventDefault();
        key.stopPropagation();
        void controller.moveSessionPage(key.name === "pageup" ? -1 : 1);
        return;
      }
      if (key.name === "escape" || key.name === "up" || key.name === "down"
        || isEnterKey(key.name)) {
        key.preventDefault();
        key.stopPropagation();
      }
      if (key.name === "escape") controller.closeSessionPicker();
      if (key.name === "up") controller.moveSessionSelection(-1);
      if (key.name === "down") controller.moveSessionSelection(1);
      if (isEnterKey(key.name)) void controller.chooseSession();
      return;
    }
    if (snapshot.approvalGrants !== undefined) {
      if (key.name === "escape" || key.name === "up" || key.name === "down"
        || key.name === "r") {
        key.preventDefault();
        key.stopPropagation();
      }
      if (key.name === "escape") controller.closeApprovalGrants();
      if (key.name === "up") controller.moveApprovalGrantSelection(-1);
      if (key.name === "down") controller.moveApprovalGrantSelection(1);
      if (key.name === "r") {
        void controller.revokeSelectedApprovalGrant().catch(() => undefined);
      }
      return;
    }
    if (snapshot.approval !== undefined && snapshot.approval.submittedOutcome === undefined) {
      if (key.ctrl || key.meta || key.shift || key.option || key.super || key.hyper
        || key.repeated || key.eventType === "repeat" || key.eventType === "release") return;
      const approvalId = snapshot.approval.approvalId;
      if (key.name === "a" || key.name === "s" || key.name === "p"
        || key.name === "d" || key.name === "escape") {
        key.preventDefault();
        key.stopPropagation();
      }
      if (key.name === "a") void controller.respondApproval("APPROVED", "ONCE", approvalId).catch(() => undefined);
      if (key.name === "s" && snapshot.approval.sessionGrant !== undefined) {
        void controller.respondApproval("APPROVED", "SESSION", approvalId).catch(() => undefined);
      }
      if (key.name === "p" && snapshot.approval.projectGrant !== undefined) {
        void controller.respondApproval("APPROVED", "PROJECT", approvalId).catch(() => undefined);
      }
      if (key.name === "d" || key.name === "escape") {
        void controller.respondApproval("DENIED", "ONCE", approvalId).catch(() => undefined);
      }
      return;
    }
    if ((key.meta || key.option) && isEnterKey(key.name)
      && snapshot.phase === "running") {
      key.preventDefault();
      key.stopPropagation();
      submitFollowUp();
      return;
    }
  });

  const assistant = snapshot.authoritativeFinal || snapshot.streamingAssistant;
  const finalAdmitted = snapshot.authoritativeFinal.length > 0;
  return (
    <box width="100%" height="100%" flexDirection="column" backgroundColor="#0b1020">
      <Header snapshot={snapshot} />
      <box flexGrow={1} flexDirection="row">
        <SessionRail snapshot={snapshot} />
        <scrollbox
          id="longo-transcript"
          flexGrow={1}
          paddingLeft={2}
          paddingRight={2}
          scrollY
          stickyScroll
          stickyStart="bottom"
          focused={snapshot.approval === undefined}
        >
          {snapshot.conversation.map((item) => (
            <ConversationItemView
              key={item.id}
              item={item}
              syntaxStyle={syntaxStyle}
              {...(treeSitterClient === undefined ? {} : { treeSitterClient })}
            />
          ))}
          {snapshot.conversationTruncated ? (
            <text fg="#fbbf24">
              Older committed transcript items were omitted from this bounded view; the Java Session journal remains intact.
            </text>
          ) : null}
          {snapshot.phase === "ready" && snapshot.sessionCompletion === "INCOMPLETE" ? (
            <box flexDirection="column" marginTop={1} borderStyle="double" borderColor="#f59e0b" paddingLeft={1} paddingRight={1}>
              <text fg="#fbbf24"><strong>INCOMPLETE COMMITTED SESSION</strong></text>
              <text>{snapshot.recoveryPrepared
                ? "This recovery branch is ready. Submit your recovery instructions here, or use /recover to load the suggested draft."
                : "Use /recover to preserve this history in a new branch. The recovery draft requires your confirmation and tells the agent to inspect the workspace before any write."}</text>
            </box>
          ) : null}
          {snapshot.phase === "ready"
            && snapshot.terminalReason === "code.verification-required" ? (
            <box flexDirection="column" marginTop={1} borderStyle="double" borderColor="#f59e0b" paddingLeft={1} paddingRight={1}>
              <text fg="#fbbf24"><strong>CHANGES NEED VERIFICATION</strong></text>
              <text>Use /verify to recover the exact prior change evidence. Longo refuses before model execution if the workspace has drifted.</text>
            </box>
          ) : null}
          {snapshot.activities.map((activity) => (
            <Activity key={activity.id} activity={activity} />
          ))}
          {assistant.length > 0 ? (
            <box flexDirection="column" marginTop={1}>
              <text fg={finalAdmitted ? "#7dd3fc" : "#a5b4fc"}>
                {finalAdmitted ? "FINAL RESPONSE" : "STREAMING PREVIEW"}
              </text>
              <markdown
                content={assistant}
                syntaxStyle={syntaxStyle}
                streaming
                conceal
                internalBlockMode="top-level"
                width="100%"
                flexShrink={0}
                {...(treeSitterClient === undefined ? {} : { treeSitterClient })}
              />
              {(snapshot.authoritativeFinalTruncated || snapshot.streamingTruncated) ? (
                <text fg="#fbbf24">Display projection truncated; Runtime/client evidence remains intact.</text>
              ) : null}
            </box>
          ) : null}
          {snapshot.deliveryEvidence === undefined
            ? null
            : <DeliveryEvidenceCard evidence={snapshot.deliveryEvidence} />}
          {snapshot.terminalType.length > 0 && snapshot.sessionId.length > 0 ? (
            <box flexDirection="column" marginTop={1} borderStyle="single" borderColor="#38bdf8" paddingLeft={1} paddingRight={1}>
              <text fg="#7dd3fc">RESUME THIS SESSION</text>
              <text>{resumeCommand(snapshot.sessionId)}</text>
            </box>
          ) : null}
        </scrollbox>
      </box>
      {snapshot.artifactViewer !== undefined
        ? <ArtifactViewer viewer={snapshot.artifactViewer} />
        : snapshot.sessionPicker !== undefined
        ? <SessionPicker picker={snapshot.sessionPicker} controller={controller} />
        : snapshot.approvalGrants !== undefined
        ? <ApprovalGrantsPanel panel={snapshot.approvalGrants} />
        : snapshot.approval === undefined
        ? (
          <Composer
            key={composerEpoch}
            snapshot={snapshot}
            value={composerValue}
            notice={composerNotice}
            pending={controlPending}
            onValue={(value) => {
              composerValueRef.current = value;
              setComposerValue(value);
              if (composerNotice.length > 0) setComposerNotice("");
            }}
            onNotice={setComposerNotice}
            onSubmit={submitStartOrSteer}
          />
        )
        : <ApprovalPanel snapshot={snapshot} />}
      <Footer snapshot={snapshot} />
    </box>
  );
}

function ApprovalGrantsPanel({
  panel,
}: {
  readonly panel: TerminalApprovalGrantPanel;
}) {
  const start = Math.min(
    Math.max(0, panel.selectedIndex - 4),
    Math.max(0, panel.grants.length - 8),
  );
  const visible = panel.grants.slice(start, start + 8);
  const selected = panel.grants[panel.selectedIndex];
  return (
    <box height={14} flexDirection="column" paddingLeft={1} paddingRight={1} borderStyle="double" borderColor="#38bdf8">
      <box height={3} flexShrink={0} flexDirection="column">
        <text fg="#7dd3fc"><strong>WORKSPACE PERMISSIONS</strong> · {panel.grants.length} active</text>
        <text fg="#94a3b8" wrapMode="none" truncate>Session {safeEvidenceText(panel.sessionId)}</text>
        <text fg="#fbbf24">Session grants end with Runtime · Project grants persist only for this canonical workspace</text>
      </box>
      <box height={7} flexShrink={0} flexDirection="column">
        {visible.length === 0
          ? <text fg="#94a3b8">No reusable approval permission is active for this Session or workspace.</text>
          : visible.map((grant, offset) => {
            const index = start + offset;
            return (
              <text key={grant.scopeId} wrapMode="none" truncate fg={index === panel.selectedIndex ? "#fbbf24" : "#cbd5e1"}>
                {index === panel.selectedIndex ? "›" : " "} {grant.lifetime} · {grant.kind} · {safeEvidenceText(grant.label)} · by {safeEvidenceText(grant.actor)} · {relativeTime(grant.grantedAt)}
              </text>
            );
          })}
      </box>
      <box height={2} flexShrink={0} flexDirection="column">
        <text fg="#94a3b8" wrapMode="none" truncate>
          {selected === undefined ? "No permission selected" : `scope=${selected.scopeId} · lifetime=${selected.lifetime}`}
        </text>
        <text fg="#fef3c7" wrapMode="none" truncate>↑/↓ select · [r] revoke exactly this permission · [Esc] close</text>
      </box>
    </box>
  );
}

function ConversationItemView({
  item,
  syntaxStyle,
  treeSitterClient,
}: {
  readonly item: TerminalConversationItem;
  readonly syntaxStyle: SyntaxStyle;
  readonly treeSitterClient?: TreeSitterClient;
}) {
  const assistant = item.role === "assistant";
  return (
    <box
      flexDirection="column"
      marginTop={1}
      paddingLeft={assistant ? 0 : 1}
      paddingRight={assistant ? 0 : 1}
      {...(assistant ? {} : { borderStyle: "single" as const, borderColor: "#26345e" })}
    >
      <text fg={assistant ? "#7dd3fc" : "#cbd5e1"}>
        {assistant
          ? item.verified
            ? "VERIFIED ASSISTANT"
            : item.restored
              ? item.sourceSequence === undefined
                ? "COMMITTED ASSISTANT"
                : `COMMITTED ASSISTANT · FORK AT v${item.sourceSequence}`
              : "ASSISTANT"
          : item.restored
            ? item.sourceSequence === undefined
              ? "YOU · COMMITTED"
              : `YOU · COMMITTED v${item.sourceSequence}`
            : "YOU"}
      </text>
      <markdown
        content={item.content}
        syntaxStyle={syntaxStyle}
        streaming={false}
        conceal
        internalBlockMode="top-level"
        width="100%"
        flexShrink={0}
        {...(treeSitterClient === undefined ? {} : { treeSitterClient })}
      />
      {item.truncated ? (
        <text fg="#fbbf24">This rendered transcript item was truncated.</text>
      ) : null}
      {item.sanitized ? (
        <text fg="#fbbf24">Unsafe control or format characters were replaced before display.</text>
      ) : null}
    </box>
  );
}

function ArtifactViewer({ viewer }: { readonly viewer: TerminalArtifactViewer }) {
  const page = viewer.pages[viewer.selectedPage]!;
  const artifact = viewer.artifact;
  const fetched = `${page.fetchedOffset}-${page.fetchedEndOffset}`;
  const decoded = `${page.displayStartOffset}-${page.displayEndOffset}`;
  return (
    <box height={18} flexDirection="column" paddingLeft={1} paddingRight={1} borderStyle="double" borderColor="#38bdf8">
      <box height={4} flexShrink={0} flexDirection="column">
        <text fg="#7dd3fc" wrapMode="none" truncate>
          <strong>ARTIFACT EVIDENCE {viewer.artifactIndex}</strong> · {artifact.stream.toUpperCase()} · page {viewer.selectedPage + 1}/{viewer.pages.length} · {page.format}
        </text>
        <text fg="#94a3b8" wrapMode="none" truncate>
          {artifact.uri} · {artifact.sizeBytes} bytes · sha256 {artifact.digest}
        </text>
        <text fg={artifact.truncated || page.pendingUtf8Bytes > 0 ? "#fbbf24" : "#94a3b8"} wrapMode="none" truncate>
          fetched bytes {fetched} · displayed bytes {decoded}{page.pendingUtf8Bytes > 0 ? ` · ${page.pendingUtf8Bytes} UTF-8 boundary bytes continue on the next page` : ""}{artifact.truncated ? " · Runtime retention truncated the original stream" : ""}
        </text>
      </box>
      <scrollbox height={11} flexShrink={0} scrollY focused>
        <text wrapMode="word">{page.content || "(empty artifact)"}</text>
      </scrollbox>
      <text fg="#94a3b8">
        Esc close · ←/p previous · →/n next{page.endOfArtifact ? " · end of artifact" : ""}
      </text>
    </box>
  );
}

function SessionPicker({
  picker,
  controller,
}: {
  readonly picker: TerminalSessionPicker;
  readonly controller: TerminalAppController;
}) {
  const catalog = picker.catalogSearch;
  const identityLabels = sessionIdentityLabels(catalog?.state === "complete" ? picker.filtered : picker.sessions);
  const start = Math.min(
    Math.max(0, picker.selectedIndex - 5),
    Math.max(0, picker.filtered.length - 10),
  );
  const visible = picker.filtered.slice(start, start + 10);
  const selected = picker.filtered[picker.selectedIndex];
  const page = picker.page;
  const showPage = page !== undefined && picker.truncated;
  return (
    <box height={Math.min(18, Math.max(8, picker.filtered.length + (picker.mode === "lineage" || showPage ? 7 : 6))) + (catalog ? 1 : 0)} flexDirection="column" paddingLeft={1} paddingRight={1} borderStyle="double" borderColor="#38bdf8">
      <text fg="#7dd3fc"><strong>{picker.mode === "lineage" ? "SESSION BRANCH FAMILY" : "RESUME PROJECT SESSION"}</strong> · ↑/↓ select · Enter resume · Esc cancel</text>
      {picker.mode === "lineage" ? (
        <text fg={picker.truncated ? "#fbbf24" : "#94a3b8"}>
          {picker.sessions.length} of {picker.totalSessions} related sessions{picker.truncated ? " · bounded view; current ancestry is complete" : " · complete family"}
        </text>
      ) : null}
      {catalog ? (
        <text fg={catalog.state === "failed" || (catalog.state === "complete" && catalog.truncated) ? "#fbbf24" : "#94a3b8"}>
          {catalog.state === "loading" ? "Searching the task directory…"
            : catalog.state === "failed" ? `Directory search failed. Ctrl+F retry · ${safeEvidenceText(catalog.message)}`
            : catalog.state === "complete" && catalog.truncated && catalog.scope === "workspace"
              ? `Showing the first ${catalog.returned} of ${catalog.total} matches in this project. Narrow your search.`
            : catalog.state === "complete" && catalog.truncated ? `Showing this project's matches from the first ${catalog.returned} of ${catalog.total} catalog hits. Narrow your search.`
            : catalog.state === "complete" ? "Directory phrase search complete · current project"
            : "Ctrl+F search all pages by title, ID, provider or model"}
        </text>
      ) : null}
      {showPage ? (
        <text fg="#94a3b8">
          Page {page.cursors.length} · {picker.sessions.length} of {picker.totalSessions} sessions
          {page.loading && " · Loading…"}
          {!page.loading && page.cursors.length > 1 && " · PgUp newer"}
          {!page.loading && page.nextCursor && " · PgDn older"}
        </text>
      ) : null}
      <input
        width="100%"
        focused
        value={picker.query}
        maxLength={160}
        placeholder={showPage ? "Search this page: title, exact ID, model, mode or status" : "Search words: title, exact ID, model, mode or status"}
        onInput={controller.searchSessions.bind(controller)}
        onSubmit={() => void controller.chooseSession()}
      />
      {picker.filtered.length === 0
        ? <text fg="#94a3b8">{catalog?.state === "complete"
          ? (catalog.truncated ? "No current-project sessions in the returned matches" : "No project title, ID or profile matched this phrase")
          : showPage ? "No matching sessions on this page" : "No matching sessions"}</text>
        : visible.map((session, offset) => {
          const index = start + offset;
          const identity = identityLabels.get(session.sessionId)
            ?? shortIdentity(session.sessionId);
          return (
          <text key={session.sessionId} wrapMode="none" truncate fg={index === picker.selectedIndex ? "#fbbf24" : "#cbd5e1"}>
            {index === picker.selectedIndex ? "›" : " "} {sessionLineagePrefix(picker, session)}ID {identity} · {session.title}{session.sessionId === picker.selectedSessionId ? " · CURRENT" : ""}{session.completion === "INCOMPLETE" ? " · RECOVERY NEEDED" : ""}
          </text>
          );
        })}
      {selected === undefined ? null : (
        <text wrapMode="none" truncate fg="#7dd3fc">
          Exact session: {selected.sessionId}
        </text>
      )}
      {selected === undefined ? null : (
        <text wrapMode="none" truncate fg="#94a3b8">
          {selected.provider}/{selected.model}{selected.reasoningEffort ? `:${selected.reasoningEffort}` : ""} · {relativeTime(selected.updatedAt)} · {messageCount(selected.messageCount)}{selected.forkedFromSessionId ? ` · parent ${identityLabels.get(selected.forkedFromSessionId) ?? shortIdentity(selected.forkedFromSessionId)}@${selected.forkedFromVersion}` : " · root"}
        </text>
      )}
    </box>
  );
}

function sessionLineagePrefix(
  picker: TerminalSessionPicker,
  session: TerminalSessionPicker["sessions"][number],
): string {
  if (picker.mode !== "lineage") return "";
  const depth = picker.depthBySessionId[session.sessionId] ?? 0;
  const visibleDepth = Math.min(depth, 6);
  const overflow = depth > visibleDepth ? `…d${depth} ` : "";
  return `${"  ".repeat(visibleDepth)}${depth === 0 ? "◆ " : "└─ "}${overflow}`;
}

function Header({ snapshot }: { readonly snapshot: TerminalSnapshot }) {
  return (
    <box height={3} paddingLeft={2} paddingRight={2} alignItems="center" justifyContent="space-between" backgroundColor="#111936">
      <text fg="#7dd3fc"><strong>Longo Code</strong> · Coding Agent</text>
      <text fg={phaseColor(snapshot.phase)}>
        {snapshot.phase.toUpperCase()}
      </text>
    </box>
  );
}

function SessionRail({ snapshot }: { readonly snapshot: TerminalSnapshot }) {
  return (
    <box width={28} flexDirection="column" padding={1} borderStyle="single" borderColor="#26345e">
      <text fg="#94a3b8">RUNTIME</text>
      <text>{snapshot.runtimeVersion || "handshake…"}</text>
      <text fg="#94a3b8" marginTop={1}>SESSION</text>
      <text>{shortIdentity(snapshot.sessionId) || "new"}</text>
      <text fg={snapshot.sessionCompletion === "INCOMPLETE" ? "#fbbf24" : "#94a3b8"}>
        {snapshot.sessionCompletion}
      </text>
      <text fg="#94a3b8" marginTop={1}>APPROVAL</text>
      <text fg="#7dd3fc">ON REQUEST</text>
      <text fg="#94a3b8" marginTop={1}>RUN</text>
      <text>{shortIdentity(snapshot.runId) || "not started"}</text>
      <text fg="#94a3b8" marginTop={1}>EVENT</text>
      <text>#{snapshot.sequence}</text>
      {snapshot.terminalReason ? (
        <box flexDirection="column" marginTop={1}>
          <text fg="#94a3b8">OUTCOME</text>
          <text fg={snapshot.terminalType === "run/completed" ? "#86efac" : "#fca5a5"}>
            {snapshot.terminalReason}
          </text>
        </box>
      ) : null}
    </box>
  );
}

function Activity({ activity }: { readonly activity: TerminalActivity }) {
  const tool = activity.type.startsWith("tool/");
  const approval = activity.type.startsWith("approval/");
  return (
    <box flexDirection="column" marginTop={1} borderStyle="single" borderColor={approval ? "#f59e0b" : tool ? "#334155" : "#1e293b"} paddingLeft={1} paddingRight={1}>
      <text fg={activity.authoritative ? "#86efac" : "#cbd5e1"}>{activity.title}</text>
      {activity.detail ? <text fg="#94a3b8">{activity.detail}</text> : null}
    </box>
  );
}

function DeliveryEvidenceCard({
  evidence,
}: {
  readonly evidence: TerminalDeliveryEvidence;
}) {
  const verification = evidence.verification;
  const execution = evidence.execution;
  const requestedChangeNotObserved = evidence.reasonCode === "code.requested-change-not-observed";
  const checkedCalls = new Set(verification.attempts.map((attempt) => attempt.toolCallId));
  const otherCommands = execution.commandOccurrences.filter((occurrence) =>
    (!occurrence.toolCallId || !checkedCalls.has(occurrence.toolCallId))
    && (requestedChangeNotObserved || occurrence.settlementStage !== undefined || occurrence.exitCode !== undefined));
  const changeLabel = requestedChangeNotObserved ? "REQUESTED CHANGE · NO FILE CHANGES"
    : evidence.status === "ANSWERED" ? "NO WORKSPACE CHANGE" : "CHANGES";
  const mechanisms = [...new Set(execution.commandOccurrences.map(
    (occurrence) => occurrence.mechanism,
  ))].join(", ");
  const truncatedArtifacts = evidence.artifacts.filter(
    (artifact) => artifact.truncated,
  ).length;
  return (
    <box flexDirection="column" marginTop={1} borderStyle="double" borderColor={deliveryColor(evidence)} paddingLeft={1} paddingRight={1}>
      <text fg={deliveryColor(evidence)}>
        <strong>RUNTIME DELIVERY EVIDENCE</strong> · {evidence.status} · {safeEvidenceText(evidence.reasonCode)}
      </text>
      <text>{safeEvidenceText(evidence.explanation)}</text>
      <text fg={evidence.diffState === "COMPLETE" ? "#86efac" : "#fbbf24"}>
        {changeLabel} · {evidence.changeCount} retained path facts · {evidence.diffState}{evidence.changeEvidenceTruncated ? " · Runtime capture truncated" : ""}
      </text>
      {evidence.changeEntries.map((entry) => (
        <text key={entry.path} wrapMode="word" fg="#cbd5e1">
          {entry.digest === "absent" ? "DELETE" : "WRITE"} {escapedEvidencePath(entry.path)} · {entry.digest === "absent" ? "absent" : `sha256 ${entry.digest}`}
        </text>
      ))}
      {evidence.diffDiagnostic.length === 0
        ? null
        : <text fg="#fbbf24">{safeEvidenceText(evidence.diffDiagnostic)}</text>}
      {evidence.artifacts.map((artifact, index) => (
        <text key={`${artifact.uri}-${index}`} wrapMode="word" fg="#cbd5e1">
          ARTIFACT [{index + 1}] · {artifact.stream.toUpperCase()} · {artifact.sizeBytes} bytes{artifact.truncated ? " · TRUNCATED" : ""} · {artifact.uri} · sha256 {artifact.digest}
        </text>
      ))}
      {!requestedChangeNotObserved && <text fg={!verification.required || verification.admitted ? "#86efac" : "#fbbf24"}>
        VERIFICATION · {!verification.required ? "NOT REQUIRED" : verification.admitted ? "ADMITTED" : "NOT ADMITTED"} · {verification.relation} · {safeEvidenceText(verification.kind)} · scope {verification.scopeComplete ? "complete" : "incomplete"} · evidence {verification.evidenceComplete ? "complete" : "incomplete"}
      </text>}
      {verification.attempts.map((attempt) => (
        <text key={attempt.toolCallId} fg={attempt.outcome === "PASSED" ? "#86efac" : "#fbbf24"} wrapMode="word">
          CHECK · {attempt.outcome} · exit {attempt.exitCode ?? "unknown"} · {safeEvidenceText(attempt.command)}{attempt.commandTruncated ? " · truncated" : ""}
        </text>
      ))}
      {requestedChangeNotObserved && verification.attempts.length === 0 && execution.commandOccurrences.length > 0 && (
        <text fg="#94a3b8">No host-recognized check was recorded.</text>
      )}
      {otherCommands.map((occurrence, index) => (
        <text key={index} fg="#cbd5e1" wrapMode="word">
          COMMAND · exit {occurrence.exitCode ?? "not recorded"} · {safeEvidenceText(occurrence.settlementStage ?? "settlement not recorded")}{occurrence.toolCallId ? ` · ${safeEvidenceText(occurrence.toolCallId)}` : ""}
        </text>
      ))}
      {evidence.approvalReceipts.filter((receipt) => receipt.toolName === "run_command" && receipt.outcome === "REJECTED").map((receipt) => (
        <text key={receipt.approvalId} fg="#fbbf24" wrapMode="word">
          COMMAND APPROVAL · REJECTED · {safeEvidenceText(receipt.toolCallId)}
        </text>
      ))}
      <text fg={execution.complete ? "#86efac" : "#fbbf24"}>
        EXECUTION · {execution.commandOccurrences.length === 0
          ? `${execution.complete ? "No command was dispatched" : "Command history is incomplete"} · ${execution.workspaceAuthority}`
          : `${execution.workspaceAuthority} · ${execution.commandOccurrences.length} command occurrence${execution.commandOccurrences.length === 1 ? "" : "s"} · ${safeEvidenceText(mechanisms)} · evidence ${execution.complete ? "complete" : "incomplete"}`}
      </text>
      <text fg="#94a3b8">
        OUTPUT EVIDENCE · {evidence.artifacts.length} retained artifacts{truncatedArtifacts > 0 ? ` · ${truncatedArtifacts} truncated` : ""}{evidence.artifacts.length > 0 ? " · inspect with /artifact N" : ""} · Runtime events {evidence.eventProjectionComplete ? "complete" : "incomplete"} · loop {safeEvidenceText(evidence.runtimeTermination)}
      </text>
    </box>
  );
}

function Composer({
  snapshot,
  value,
  notice,
  pending,
  onValue,
  onNotice,
  onSubmit,
}: {
  readonly snapshot: TerminalSnapshot;
  readonly value: string;
  readonly notice: string;
  readonly pending: boolean;
  readonly onValue: (value: string) => void;
  readonly onNotice: (notice: string) => void;
  readonly onSubmit: (value: string) => void;
}) {
  const editorRef = useRef<TextareaRenderable | null>(null);
  const ready = snapshot.phase === "ready";
  const running = snapshot.phase === "running";
  const interactive = ready || (running && (snapshot.steerAvailable || snapshot.followUpAvailable));
  const placeholder = ready
    ? "Describe the coding task"
      : running
        ? pending
          ? "Submitting control intent…"
          : "Steer this run or queue a follow-up"
      : snapshot.phase === "starting"
        ? "Starting task…"
        : "Runtime is not accepting input";
  usePaste((event) => {
    const editor = editorRef.current;
    if (!interactive || pending || editor === null) return;
    event.preventDefault();
    event.stopPropagation();
    const prepared = prepareComposerPasteBytes(
      editor.plainText,
      // Selection offsets count terminal cells. The protocol counts UTF-16 code units.
      editor.hasSelection() ? editor.getSelectedText() : "",
      event.bytes,
      event.metadata?.kind,
    );
    if (!prepared.accepted) {
      onNotice(prepared.reason);
      return;
    }
    if (prepared.text.length > 0) editor.insertText(prepared.text);
    onNotice(prepared.truncated
      ? `Paste truncated at the ${MAX_COMPOSER_CHARACTERS}-character protocol limit`
      : "");
  });

  const contentRows = Math.min(7, Math.max(1, value.split("\n").length));
  return (
    <box height={contentRows + 3} flexDirection="column" paddingLeft={1} paddingRight={1} borderStyle="single" borderColor={interactive ? "#38bdf8" : "#334155"}>
      <text wrapMode="none" truncate fg={notice ? "#fbbf24" : "#94a3b8"}>
        {notice || `Enter submit · Shift+Enter/Ctrl+J newline · ${value.length}/${MAX_COMPOSER_CHARACTERS}`}
      </text>
      <textarea
        id="longo-composer-editor"
        ref={editorRef}
        width="100%"
        flexGrow={1}
        wrapMode="word"
        focused={interactive && !pending}
        initialValue={value}
        placeholder={placeholder}
        keyBindings={[
          { name: "return", action: "submit" },
          { name: "kpenter", action: "submit" },
          { name: "linefeed", action: "submit" },
          { name: "return", shift: true, action: "newline" },
          { name: "kpenter", shift: true, action: "newline" },
          { name: "linefeed", shift: true, action: "newline" },
          { name: "j", ctrl: true, action: "newline" },
        ]}
        onContentChange={() => {
          const editor = editorRef.current;
          if (editor === null) return;
          const bounded = boundComposerText(editor.plainText);
          if (bounded.truncated) {
            const cursorOffset = Math.min(editor.cursorOffset, bounded.text.length);
            editor.setText(bounded.text);
            editor.cursorOffset = cursorOffset;
            onNotice(`Input stopped at the ${MAX_COMPOSER_CHARACTERS}-character protocol limit`);
          } else if (bounded.text.length < MAX_COMPOSER_CHARACTERS && notice.length > 0) {
            onNotice("");
          }
          onValue(bounded.text);
        }}
        onSubmit={() => onSubmit(editorRef.current?.plainText ?? value)}
      />
    </box>
  );
}

function ApprovalPanel({ snapshot }: { readonly snapshot: TerminalSnapshot }) {
  const approval = snapshot.approval;
  if (approval === undefined) return null;
  return (
    <box height={18} flexDirection="column" borderStyle="double" borderColor="#f59e0b" backgroundColor="#211708">
      <box height={5} flexDirection="column" paddingLeft={1} paddingRight={1}>
        <text fg="#fbbf24"><strong>EXACT-CALL APPROVAL</strong> · {safeEvidenceText(approval.toolName)}</text>
        <text>{safeEvidenceText(approval.description)}</text>
        <text fg="#cbd5e1">{safeEvidenceText(approval.effect)} · policy={safeEvidenceText(approval.policy)}</text>
        <text fg="#86efac"><strong>EXACT ARGUMENTS VERIFIED</strong> · {approval.argumentsBytes} UTF-8 bytes · {approval.argumentsCharacters} characters</text>
        <text fg="#94a3b8">sha256={approval.argumentsSha256}</text>
      </box>
      <scrollbox
        id="longo-approval-arguments"
        height={9}
        scrollY
        focused={approval.submittedOutcome === undefined}
        paddingLeft={1}
        paddingRight={1}
      >
        <text>{approval.argumentsJson}</text>
      </scrollbox>
      <box height={2} flexDirection="column" paddingLeft={1} paddingRight={1}>
        <text fg="#94a3b8" wrapMode="none" truncate>
          reversible terminal escapes={approval.escapedCharacters} · ↑/↓ scroll · expires={safeEvidenceText(approval.expiresAt)}
          {approval.sessionGrant === undefined && approval.projectGrant === undefined
            ? " · no reusable scope offered"
            : ` · reusable=${[approval.sessionGrant, approval.projectGrant].filter(Boolean).map(grant => `${grant?.kind}/${grant?.lifetime}`).join(",")}`}
        </text>
        <text fg={approval.submittedOutcome ? "#94a3b8" : "#fef3c7"} wrapMode="none" truncate>
          {approval.submittedOutcome
            ? `${approval.submittedOutcome} submitted; waiting for Runtime resolution`
            : approval.sessionGrant === undefined && approval.projectGrant === undefined
            ? "[a] approve once    [d]/[Esc] deny"
            : `[a] once${approval.sessionGrant === undefined ? "" : "    [s] Runtime Session"}${approval.projectGrant === undefined ? "" : "    [p] this workspace always"}    [d]/[Esc] deny`}
        </text>
      </box>
    </box>
  );
}

function Footer({ snapshot }: { readonly snapshot: TerminalSnapshot }) {
  const recoveryControl = snapshot.terminalReason === "code.verification-required"
    ? " · /verify"
    : "";
  const controls = snapshot.phase === "running"
    ? "Enter steer · Alt/Option+Enter follow-up · Ctrl+C cancel"
    : snapshot.phase === "ready"
      ? `/implement <task> /new /recover /resume /permissions /artifact N /exit${recoveryControl}`
      : "Ctrl+C close";
  const usage = usageSummary(snapshot.usage);
  return (
    <box flexDirection="column" flexShrink={0} paddingLeft={2} backgroundColor="#111936">
      {snapshot.diagnostic ? <text fg="#fca5a5" maxHeight={3}>{snapshot.diagnostic}</text> : null}
      <text fg="#94a3b8" height={1} wrapMode="none" truncate>
        {controls}{!snapshot.diagnostic && usage ? ` · ${usage}` : ""}
      </text>
    </box>
  );
}

interface ParsedForkCommand {
  readonly profile: SessionForkModelProfile;
  readonly sourceVersion: number;
}

export function parseArtifactCommand(value: string): number | undefined {
  const match = /^\/artifact ([1-9]\d*)$/u.exec(value.trim());
  if (match === null) return undefined;
  const parsed = Number(match[1]);
  return Number.isSafeInteger(parsed) ? parsed : undefined;
}

export function parseForkCommand(value: string): ParsedForkCommand | undefined {
  const tokens = value.trim().split(/\s+/u);
  if (tokens[0] !== "/fork") return undefined;
  let profile: SessionForkModelProfile = "INHERIT";
  let sourceVersion = -1;
  for (let index = 1; index < tokens.length; index++) {
    const token = tokens[index];
    if (token === "--current-model-profile" && profile === "INHERIT") {
      profile = "CURRENT";
      continue;
    }
    if (token === "--at" && sourceVersion === -1) {
      const version = tokens[++index];
      if (version === undefined || !/^[1-9]\d*$/u.test(version)) return undefined;
      const parsed = Number(version);
      if (!Number.isSafeInteger(parsed)) return undefined;
      sourceVersion = parsed;
      continue;
    }
    return undefined;
  }
  return { profile, sourceVersion };
}

function relativeTime(value: string): string {
  const age = Math.max(0, Date.now() - Date.parse(value));
  const minutes = Math.floor(age / 60_000);
  if (minutes < 1) return "now";
  if (minutes < 60) return `${minutes}m ago`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours}h ago`;
  return `${Math.floor(hours / 24)}d ago`;
}

function messageCount(value: number): string {
  return `${value} ${value === 1 ? "message" : "messages"}`;
}

function resumeCommand(sessionId: string): string {
  return /^[A-Za-z0-9_][A-Za-z0-9._:/-]{0,159}$/.test(sessionId)
    ? `longo --session-id ${sessionId}`
    : "longo --resume";
}

function usageSummary(usage: TerminalUsageProjection | undefined): string {
  if (usage === undefined) return "";
  const input = usage.inputTokensReported ? usage.inputTokens : `≥${usage.inputTokens}`;
  const output = usage.outputTokensReported ? usage.outputTokens : `≥${usage.outputTokens}`;
  const cost = usage.costReported ? usage.cost : "unreported";
  return `in ${input} · out ${output} · cost ${cost}${usage.complete ? "" : " · incomplete"}`;
}

function deliveryColor(evidence: TerminalDeliveryEvidence): string {
  if (evidence.reasonCode === "code.requested-change-not-observed") return "#7dd3fc";
  if ((evidence.status === "COMPLETED" || evidence.status === "ANSWERED")
    && evidence.diffState === "COMPLETE"
    && evidence.eventProjectionComplete) return "#86efac";
  if (evidence.status === "COMPLETED" || evidence.status === "ANSWERED"
    || evidence.status === "PARTIAL") return "#fbbf24";
  return "#fca5a5";
}

function safeEvidenceText(value: string): string {
  return value.replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/gu, "�");
}

function escapedEvidencePath(value: string): string {
  let result = "";
  for (const character of value) {
    result += /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(character)
      ? `\\u{${character.codePointAt(0)?.toString(16).toUpperCase()}}`
      : character;
  }
  return result;
}

function phaseColor(phase: TerminalSnapshot["phase"]): string {
  if (phase === "failed") return "#fca5a5";
  if (phase === "running") return "#fbbf24";
  return "#7dd3fc";
}

function shortIdentity(identity: string): string {
  const safe = identity.replace(/[\p{Cc}\p{Cf}]/gu, "�");
  return safe.length <= 22
    ? safe
    : `${safe.slice(0, 10)}…${safe.slice(-10)}`;
}

function sessionIdentityLabels(
  sessions: TerminalSessionPicker["sessions"],
): ReadonlyMap<string, string> {
  const compact = new Map(sessions.map((session) => [
    session.sessionId,
    shortIdentity(session.sessionId),
  ]));
  const counts = new Map<string, number>();
  for (const label of compact.values()) {
    counts.set(label, (counts.get(label) ?? 0) + 1);
  }
  return new Map(sessions.map((session) => {
    const label = compact.get(session.sessionId) ?? session.sessionId;
    return [
      session.sessionId,
      counts.get(label) === 1 ? label : session.sessionId,
    ];
  }));
}

function isEnterKey(name: string): boolean {
  return name === "return" || name === "enter" || name === "kpenter" || name === "linefeed";
}
