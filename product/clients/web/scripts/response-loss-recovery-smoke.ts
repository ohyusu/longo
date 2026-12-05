import { chmod, mkdir, mkdtemp, readFile, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  cleanupSmoke,
  smokeHostInvocation,
  startSmokeHost,
  WEB_SMOKE_HOST_BUDGETS,
  type SmokeFailure,
  type SmokeHost,
} from "./smoke-host-lifecycle.js";

import { chromium, type Browser, type CDPSession, type Page } from "@playwright/test";

if (Bun.version !== "1.3.14") {
  throw new Error(`Response-loss recovery evidence requires Bun 1.3.14; received ${Bun.version}`);
}

const PROMPT = "Prove response-loss recovery without dispatching a second Provider turn.";
const API_KEY = "non-secret-response-loss-recovery-smoke";
const launch = smokeHostInvocation();
const smokeRoot = await mkdtemp(join(tmpdir(), "compileflow-response-loss-recovery-"));
const workspace = join(smokeRoot, "workspace");
const sessions = join(smokeRoot, "sessions");
const state = join(smokeRoot, "state");
let host: SmokeHost | undefined;
let failure: SmokeFailure | undefined;
let browser: Browser | undefined;
let providerRequests = 0;
let providerObserved!: () => void;
const firstProviderRequest = new Promise<void>((resolvePromise) => {
  providerObserved = resolvePromise;
});

let provider: ReturnType<typeof Bun.serve> | undefined;
try {
  provider = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const url = new URL(request.url);
      if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
        return new Response("unexpected endpoint", { status: 404 });
      }
      if (request.headers.get("authorization") !== `Bearer ${API_KEY}`) {
        return new Response("invalid credential", { status: 401 });
      }
      await request.json();
      providerRequests++;
      providerObserved();
      return new Response(new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(new TextEncoder().encode(
            `data: ${JSON.stringify({
              id: "response_loss_blocked",
              object: "chat.completion.chunk",
              created: 1787702400,
              model: "deepseek-v4-flash",
              choices: [{
                index: 0,
                delta: { role: "assistant", reasoning_content: "hold the first Provider turn" },
                finish_reason: null,
              }],
            })}\n\n`,
          ));
        },
      }), {
        status: 200,
        headers: {
          "Content-Type": "text/event-stream",
          "Cache-Control": "no-cache",
        },
      });
    },
  });
  await mkdir(workspace, { recursive: true, mode: 0o700 });
  await mkdir(sessions, { recursive: true, mode: 0o700 });
  await mkdir(state, { recursive: true, mode: 0o700 });
  await chmod(state, 0o700);
  await writeFile(join(workspace, "README.md"), "# Response-loss recovery smoke\n");

  const environment = {
    ...process.env,
    LONGO_WORKSPACE: workspace,
    LONGO_PROVIDER: "deepseek",
    LONGO_MODEL: "deepseek-v4-flash",
    LONGO_DEEPSEEK_REASONING_EFFORT: "high",
    LONGO_BASE_URL: `http://127.0.0.1:${String(provider.port)}/v1/`,
    LONGO_MODEL_TIMEOUT_SECONDS: "30",
    LONGO_MAX_OUTPUT_TOKENS: "512",
    LONGO_SESSION_DIRECTORY: sessions,
    LONGO_PRODUCT_STATE_FILE: join(state, "ui.json"),
    DEEPSEEK_API_KEY: API_KEY,
  };

  host = startHost(environment);
  const firstStartup = await host.ready;
  browser = await chromium.launch({ headless: true });
  const context = await browser.newContext({ locale: "en-US" });
  const firstPage = await context.newPage();
  observePage(firstPage);
  const firstCdp = await context.newCDPSession(firstPage);
  await firstCdp.send("Network.enable");
  const firstAttempt = observeRunStart(firstCdp);
  await firstPage.goto(
    `http://127.0.0.1:${String(firstStartup.port)}/#token=${encodeURIComponent(firstStartup.capability)}`,
  );
  const firstComposer = firstPage.getByRole("textbox", { name: /Task composer|任务输入/u });
  await firstComposer.fill(PROMPT);
  await firstPage.getByRole("button", { name: /Send|发送/u }).click();

  const accepted = await bounded(firstAttempt.accepted, 15_000, "run/start was not acknowledged");
  if (accepted.modelProfileId.length === 0) {
    throw new Error("The new-task admission did not freeze its selected model profile");
  }
  await firstCdp.send("Network.emulateNetworkConditions", {
    offline: true,
    latency: 0,
    downloadThroughput: 0,
    uploadThroughput: 0,
    connectionType: "none",
  });
  await bounded(firstProviderRequest, 15_000, "The first Provider turn was not dispatched");
  await new Promise((resolvePromise) => setTimeout(resolvePromise, 100));
  if (firstAttempt.responseObserved()) {
    throw new Error("The first run/start response reached Chromium before the injected disconnect");
  }

  await host.stop("crash");
  host = undefined;
  const retainedState = await readFile(join(state, "ui.json"), "utf8");
  if (!retainedState.includes(PROMPT)
    || !retainedState.includes(accepted.inputId)
    || !retainedState.includes(accepted.sessionId)
    || !retainedState.includes(accepted.modelProfileId)) {
    throw new Error(`Java Product State did not retain the exact pending admission identity (prompt=${String(
      retainedState.includes(PROMPT)
    )}, input=${String(retainedState.includes(accepted.inputId))}, session=${String(
      retainedState.includes(accepted.sessionId)
    )}, model=${String(retainedState.includes(accepted.modelProfileId))}, acceptedSession=${
      accepted.sessionId
    }, state=${retainedState.slice(0, 2_000)})`);
  }
  await firstCdp.send("Network.emulateNetworkConditions", {
    offline: false,
    latency: 0,
    downloadThroughput: -1,
    uploadThroughput: -1,
    connectionType: "wifi",
  });
  await firstPage.close();

  host = startHost(environment);
  const secondStartup = await host.ready;
  if (secondStartup.epoch === firstStartup.epoch) {
    throw new Error("The restarted Java Product Host did not rotate its WebSocket epoch");
  }
  const secondPage = await context.newPage();
  observePage(secondPage);
  const secondCdp = await context.newCDPSession(secondPage);
  await secondCdp.send("Network.enable");
  const secondAttempt = observeRunStart(secondCdp);
  await secondPage.goto(
    `http://127.0.0.1:${String(secondStartup.port)}/#token=${encodeURIComponent(secondStartup.capability)}`,
  );
  const secondComposer = secondPage.getByRole("textbox", { name: /Task composer|任务输入/u });
  try {
    await eventually(async () => (await secondComposer.textContent())?.includes(PROMPT) === true);
  } catch {
    throw new Error(
      `The restarted Renderer did not restore the pending draft: ${(await secondPage.locator("body").innerText()).slice(0, 2_000)}`,
    );
  }
  await secondPage.getByRole("button", { name: /Send|发送/u }).click();
  let reconciled: RunStartIdentity;
  try {
    reconciled = await bounded(secondAttempt.reconciled, 15_000, "run/start was not reconciled");
  } catch {
    throw new Error(`run/start was not reconciled (request=${JSON.stringify(
      secondAttempt.requestIdentity()
    )}, first=${firstAttempt.requestDiagnostic()}, second=${secondAttempt.requestDiagnostic()}, response=${
      secondAttempt.diagnostic()
    }, body=${(await secondPage.locator("body").innerText()).slice(0, 2_000)})`);
  }

  if (reconciled.inputId !== accepted.inputId || reconciled.sessionId !== accepted.sessionId) {
    throw new Error("The restarted Renderer changed the retained task admission identity");
  }
  try {
    await secondPage.locator("[data-timeline-user]").getByText(PROMPT, { exact: true })
      .waitFor({ timeout: 15_000 });
  } catch {
    const location = new URL(secondPage.url());
    throw new Error(`The accepted original input did not reach the visible timeline: ${JSON.stringify({
      reconciled, providerRequests, location: location.pathname + location.search,
      body: (await secondPage.locator("body").innerText()).slice(0, 4_000),
    })}`);
  }
  await new Promise((resolvePromise) => setTimeout(resolvePromise, 250));
  if (providerRequests !== 1) {
    throw new Error(`Expected one Provider request across retry; received ${String(providerRequests)}`);
  }
} catch (error) {
  failure = { error };
} finally {
  await cleanupSmoke({
    root: smokeRoot,
    host,
    failure,
    closeBrowser: () => browser?.close(),
    stopProvider: () => provider?.stop(true),
    timeoutMs: 5_000,
  });
}
process.stdout.write(
  "Verified Browser response-loss recovery across a Java Host epoch with one Session occurrence and one Provider dispatch.\n",
);

interface RunStartIdentity {
  readonly inputId: string;
  readonly sessionId: string;
  readonly modelProfileId: string;
}

interface RunStartObservation {
  readonly accepted: Promise<RunStartIdentity>;
  readonly reconciled: Promise<RunStartIdentity>;
  readonly responseObserved: () => boolean;
  readonly requestIdentity: () => RunStartIdentity | undefined;
  readonly diagnostic: () => string;
  readonly requestDiagnostic: () => string;
}

interface WebSocketFrameEvent {
  readonly response: { readonly payloadData: string };
}

function observeRunStart(cdp: CDPSession): RunStartObservation {
  let identity: RunStartIdentity | undefined;
  let clientFrameId = "";
  let requestId = "";
  let responseSeen = false;
  let diagnostic = "";
  let requestDiagnostic = "";
  let accept!: (value: RunStartIdentity) => void;
  let reconcile!: (value: RunStartIdentity) => void;
  const accepted = new Promise<RunStartIdentity>((resolvePromise) => {
    accept = resolvePromise;
  });
  const reconciled = new Promise<RunStartIdentity>((resolvePromise) => {
    reconcile = resolvePromise;
  });
  cdp.on("Network.webSocketFrameSent", (event: WebSocketFrameEvent) => {
    const envelope = parseJson(event.response.payloadData);
    if (envelope?.type !== "app_frame" || typeof envelope.payload !== "string"
      || typeof envelope.clientFrameId !== "string") return;
    const request = parseJson(envelope.payload);
    const params = isRecord(request?.params) ? request.params : undefined;
    if (request?.method !== "run/start" || params === undefined
      || typeof request.id !== "string"
      || typeof params.inputId !== "string" || typeof params.sessionId !== "string"
      || typeof params.modelProfileId !== "string") return;
    requestDiagnostic = envelope.payload.slice(0, 4_000);
    clientFrameId = envelope.clientFrameId;
    requestId = request.id;
    identity = {
      inputId: params.inputId,
      sessionId: params.sessionId,
      modelProfileId: params.modelProfileId,
    };
  });
  cdp.on("Network.webSocketFrameReceived", (event: WebSocketFrameEvent) => {
    const envelope = parseJson(event.response.payloadData);
    if (envelope?.type === "client_ack" && envelope.clientFrameId === clientFrameId
      && identity !== undefined) {
      accept(identity);
      return;
    }
    const payloads = envelope?.type === "app_frames" && Array.isArray(envelope.payloads)
      ? envelope.payloads : envelope?.type === "app_frame" ? [envelope.payload] : [];
    for (const payload of payloads) {
      if (typeof payload !== "string") continue;
      const response = parseJson(payload);
      if (response?.id !== requestId) continue;
      responseSeen = true;
      diagnostic = payload.slice(0, 2_000);
      if (!isRecord(response?.result) || response.result.outcome !== "ALREADY_COMMITTED") continue;
      if (identity !== undefined) reconcile(identity);
    }
  });
  return {
    accepted,
    reconciled,
    responseObserved: () => responseSeen,
    requestIdentity: () => identity,
    diagnostic: () => diagnostic,
    requestDiagnostic: () => requestDiagnostic,
  };
}

function startHost(environment: NodeJS.ProcessEnv): SmokeHost {
  return startSmokeHost({ launch, cwd: workspace, environment, budgets: WEB_SMOKE_HOST_BUDGETS });
}

function observePage(page: Page): void {
  page.on("console", (message) => {
    if (message.type() === "error") process.stderr.write(`[response-loss-smoke] ${message.text()}\n`);
  });
  page.on("pageerror", (error) => process.stderr.write(`[response-loss-smoke] ${error.message}\n`));
}

async function eventually(predicate: () => Promise<boolean>, timeout = 10_000): Promise<void> {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolvePromise) => setTimeout(resolvePromise, 25));
  }
  throw new Error("Timed out waiting for the retained Product draft");
}

function bounded<T>(promise: Promise<T>, milliseconds: number, message: string): Promise<T> {
  return Promise.race([
    promise,
    new Promise<never>((_resolve, reject) => {
      setTimeout(() => reject(new Error(message)), milliseconds);
    }),
  ]);
}

function parseJson(value: string): Record<string, unknown> | undefined {
  try {
    const parsed: unknown = JSON.parse(value);
    return isRecord(parsed) ? parsed : undefined;
  } catch {
    return undefined;
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
