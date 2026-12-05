import { act, render, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, test, vi } from "vitest";
import {
  DEFAULT_CLIENT_CAPABILITIES,
  type AppByteTransport,
  type InitializeResult,
  type ProductStateReadResult,
  type SessionSummary,
  type TransportExit,
} from "@ohyusu/longo-app-client/client";
import { createEmptyPromptDraft, promptDraftToProductState } from "@ohyusu/longo-app-client/prompt";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { Workbench } from "@/product/shell/workbench";
import { createDefaultProductState } from "@/product/state/product-state";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";
import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";

const SESSION = "composer-choice-session";
const WHEN = "2026-11-18T00:00:00Z";
const POLICY_KEY = "compileflow.product.approvalPolicy";
type Request = { id: string; method: string; params: Record<string, unknown> };
const wires: ComposerReceiptWire[] = [];

beforeEach(() => {
  vi.stubEnv("DEV", false);
  window.sessionStorage.clear();
  window.history.replaceState(null, "", "/");
  vi.stubGlobal("matchMedia", vi.fn(() => ({
    matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn(),
  })));
  vi.stubGlobal("ResizeObserver", class {
    observe() {}
    unobserve() {}
    disconnect() {}
  });
});

afterEach(async () => {
  for (const wire of wires.splice(0)) {
    await wire.close();
    await wire.readerExited;
  }
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
  window.sessionStorage.clear();
  window.history.replaceState(null, "", "/");
});

test.each([false, true])(
  "a real admission receipt preserves a later task permission choice (changed: %s)",
  async (changed) => {
    const wire = new ComposerReceiptWire();
    wires.push(wire);
    vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
      onState?.({ status: "ready", epoch: "R".repeat(22), sequence: 0 });
      return wire as unknown as AppWebSocketTransport;
    });
    const runtime = await createAppRuntime({ host: "browser", initialSessionId: SESSION });
    render(<ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} actions={runtime.actions} notices={runtime.notices} />
    </ProjectionProvider>);
    const composer = () => {
      const element = document.querySelector<HTMLElement>("section[data-composer-draft-identity]");
      expect(element).not.toBeNull();
      return within(element!);
    };
    await waitFor(() => expect(composer().getByRole("textbox").textContent).toContain("Keep the exact request"));
    const user = userEvent.setup();
    await user.click(composer().getByRole("button", { name: "Send" }));
    await waitFor(() => expect(wire.heldStart).toBeDefined());
    expect(composer().getByRole("textbox").getAttribute("contenteditable")).toBe("false");
    expect(wire.heldStart!.params.approvalPolicy).toBe("REQUEST_APPROVAL");
    const originalRequest = JSON.stringify(wire.heldStart!.params);
    const identity = document.querySelector("section[data-composer-draft-identity]")!
      .getAttribute("data-composer-draft-identity");

    if (changed) {
      // This is an ordinary enabled menu while the original run/start reply is
      // pending, not an injected React update or a microtask-sized race.
      const picker = composer().getByRole("combobox", { name: /permissions/iu });
      expect((picker as HTMLButtonElement).disabled).toBe(false);
      await user.click(picker);
      await user.click(await within(document.body).findByRole("option", { name: /Full access/u }));
      await waitFor(() => expect(composer().getByRole("combobox", { name: /permissions/iu }).textContent)
        .toContain("Full access"));
      await waitFor(() => expect(wire.state.draft.metadata[POLICY_KEY]).toBe("full-access"));
      expect(document.querySelector("section[data-composer-draft-identity]")!
        .getAttribute("data-composer-draft-identity")).toBe(identity);
    }

    await act(async () => { wire.releaseStart(); });
    await waitFor(() => expect(document.querySelector("section[data-composer-draft-identity]")!
      .getAttribute("data-composer-submitting")).toBeNull());
    const starts = wire.requests.filter((request) => request.method === "run/start");
    expect(starts).toHaveLength(1);
    expect(JSON.stringify(starts[0]!.params)).toBe(originalRequest);
    if (changed) {
      expect.soft(composer().getByRole("combobox", { name: /permissions/iu }).textContent)
        .toContain("Full access");
      // The real Workbench persistence debounce is 350 ms. Read through the
      // public runtime after it settles, not from a component implementation ref.
      await new Promise<void>((resolve) => setTimeout(resolve, 500));
      const retained = await runtime.actions.loadProductState(SESSION);
      expect(retained.draft.metadata[POLICY_KEY]).toBe("full-access");
    } else {
      await waitFor(() => expect(composer().getByRole("textbox").textContent).toBe(""));
      await waitFor(() => expect(wire.state.draft.parts).toEqual([]));
      expect(wire.state.draft.metadata[POLICY_KEY]).toBeUndefined();
    }
  },
);

class ComposerReceiptWire implements AppByteTransport {
  readonly readable = this.read();
  readonly readerExited: Promise<void>;
  readonly requests: Request[] = [];
  heldStart: Request | undefined;
  state: ProductStateReadResult;
  private finish!: () => void;
  private closed = false;
  private frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;

  constructor() {
    this.readerExited = new Promise<void>((resolve) => { this.finish = resolve; });
    const state = createDefaultProductState(SESSION);
    this.state = {
      ...state,
      preferences: { ...state.preferences, locale: "en-US" },
      draft: promptDraftToProductState({
        ...createEmptyPromptDraft(), parts: [{ type: "text", text: "Keep the exact request" }],
      }),
    };
  }

  async write(bytes: Uint8Array): Promise<void> {
    if (this.closed) throw new Error("Owned transport closed");
    const request = JSON.parse(new TextDecoder().decode(bytes)) as Request;
    this.requests.push(request);
    const params = request.params;
    if (request.method === "runtime/attach") {
      this.send({ jsonrpc: "2.0", id: request.id, error: { code: -32001,
        message: "Fresh fixture Host is not initialized", data: { reasonCode: "protocol.not-initialized" } } });
    } else if (request.method === "initialize") {
      this.reply(request, initializationResult());
      this.send({ jsonrpc: "2.0", method: "run/event", params: {
        schemaVersion: 1, eventId: "composer-initialized", sessionId: "", runId: "",
        turnId: "", toolCallId: "", sequence: 1, occurredAt: WHEN,
        type: "initialized", authoritative: true, data: {},
      } });
    } else if (request.method === "session/list") {
      const session: SessionSummary = {
        sessionId: SESSION, title: "Original task", updatedAt: WHEN, messageCount: 2,
        provider: "fixture", model: "fixture", reasoningEffort: "", maxOutputTokens: 1_024,
        completion: "COMPLETED", continuation: "NORMAL", forkedFromSessionId: "",
        forkedFromVersion: 0, taskOutcome: "UNAVAILABLE", executionEnvironment: "LOCAL",
      };
      this.reply(request, { sessions: [session], totalSessions: 1, nextCursor: "" });
    } else if (request.method === "product/state/read") {
      expect(params.sessionId).toBe(SESSION);
      this.reply(request, this.state);
    } else if (request.method === "product/state/update") {
      expect(params.sessionId).toBe(SESSION);
      if (params.expectedRevision !== this.state.revision) {
        this.reply(request, { applied: false, state: this.state });
        return;
      }
      this.state = {
        sessionId: SESSION, revision: this.state.revision + 1,
        preferences: params.preferences, draft: params.draft,
      } as ProductStateReadResult;
      this.reply(request, { applied: true, state: this.state });
    } else if (request.method === "session/open") {
      this.reply(request, {
        sessionId: SESSION,
        transcript: { sessionId: SESSION, found: true, snapshotVersion: 2, beforeSequence: 3,
          items: (["USER", "ASSISTANT"] as const).map((role, index) => ({
            sequence: index + 1, runId: "composer-original-run", messageId: `original-${index}`,
            role, content: role === "USER" ? "Earlier request" : "Earlier response",
            contentTruncated: false, unsafeCharactersReplaced: false,
            promptReferences: [], promptAttachments: [], structuredInputTruncated: false,
            toolCalls: [], toolCallsTruncated: false, inResponseTo: "", toolName: "",
            toolOutcome: "", toolErrorCode: "", createdAt: WHEN,
          })), hasMore: false, nextBeforeSequence: 0 },
        inputs: { sessionId: SESSION, items: [] },
        brief: { sessionId: SESSION, revision: 0, objective: "", successCriteria: [], constraints: [], updatedAt: "" },
        criterionEvidence: { sessionId: SESSION, briefRevision: 0, runId: "", criteria: [] },
        evidence: { sessionId: SESSION, found: true, snapshotVersion: 2, beforeVersion: 3,
          items: [], hasMore: false, nextBeforeVersion: 0 },
      });
    } else if (request.method === "session/input/list") {
      this.reply(request, { sessionId: SESSION, items: [] });
    } else if (request.method === "run/start") {
      expect(this.heldStart).toBeUndefined();
      this.heldStart = request;
    } else {
      throw new Error(`Unexpected owned wire method: ${request.method}`);
    }
  }

  releaseStart(): void {
    const request = this.heldStart;
    if (request === undefined) throw new Error("No original run/start receipt is held");
    this.heldStart = undefined;
    this.reply(request, { runId: "composer-admitted-run", inputId: request.params.inputId, outcome: "STARTED" });
  }
  private reply(request: Request, result: unknown): void {
    this.send({ jsonrpc: "2.0", id: request.id, result });
  }
  private send(value: unknown): void {
    this.frames.push(Uint8Array.from(new TextEncoder().encode(JSON.stringify(value) + "\n")));
    this.wake?.();
  }
  async close(): Promise<TransportExit> {
    this.closed = true;
    this.wake?.();
    return { code: 0, signal: null };
  }
  private async *read() {
    try {
      while (true) {
        const frame = this.frames.shift();
        if (frame !== undefined) yield frame;
        else if (this.closed) return;
        else await new Promise<void>((resolve) => { this.wake = resolve; });
      }
    } finally { this.finish(); }
  }
}

function initializationResult(): InitializeResult {
  return {
    protocolVersion: "2", runtimeVersion: "composer-receipt-fixture", lifecycle: "multi-task-process",
    retainedRunIds: [], negotiated: { ...DEFAULT_CLIENT_CAPABILITIES },
    capabilities: {
      ...DEFAULT_CLIENT_CAPABILITIES,
      planRuns: false, projectCatalog: false, sessionList: true,
      sessionRename: false, sessionArchive: false, sessionDelete: false,
      sessionLineage: false, sessionFork: false, sessionModelProfileFork: false,
      sessionHistoricalFork: false, sessionRecovery: false, deliveryRecovery: false,
      sessionTranscript: true, sessionInputs: true, sessionRunEvidence: true,
      productState: true, taskBrief: true, gitDelivery: false,
      workspaceChangeRevert: false, productArtifacts: false, workspaceReferences: false,
      workspaceFilePreview: false, agentSkills: false, providerStatus: false,
      managedWorktrees: false, interactiveTerminals: false,
      steer: true, followUp: true, parallelRuns: false,
      maxFrameBytes: 1_048_576, maxArtifactPageBytes: 65_536, maxDiffEntries: 256,
      maxProjectListEntries: 32, maxProjectSessionEntries: 12, maxSessionListEntries: 100,
      maxSessionLineageEntries: 512, maxSessionTranscriptItems: 512, maxSessionRunEvidenceItems: 128,
      maxProductArtifactBytes: 16_777_216, maxProductArtifactChunkBytes: 262_144,
      maxProductArtifactPageBytes: 65_536, maxProductArtifactContextBytes: 2_097_152,
      maxWorkspaceReferenceResults: 100, maxWorkspacePreviewBytes: 262_144,
      maxWorkspacePreviewLines: 1_000, maxGitDeliveryFiles: 256, maxSkillResults: 100,
      maxActiveSkills: 8, maxSkillContextBytes: 2_097_152, maxActiveRuns: 1,
      maxProcessRuns: 256, maxTerminalSessions: 4, maxTerminalReadCharacters: 65_536,
      maxTerminalWriteCharacters: 65_536, maxTerminalRetainedCharacters: 1_048_576,
    },
    productHost: {
      available: false, workspaceName: "", workspacePath: "", repository: false,
      repositoryRoot: "", branch: "", dirtyKnown: false, dirty: false,
      provider: "", model: "", reasoningEffort: "", defaultModelProfileId: "", modelProfiles: [],
    },
  };
}
