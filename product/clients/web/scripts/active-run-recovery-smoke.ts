import { chmod, mkdir, mkdtemp, writeFile } from "node:fs/promises";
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

import { chromium, type Browser, type Page } from "@playwright/test";

if (Bun.version !== "1.3.14") {
  throw new Error(`Active Run recovery evidence requires Bun 1.3.14; received ${Bun.version}`);
}

const STREAM_MARKER = "Streaming checkpoint before renderer recovery.";
const FINAL_MARKER = "Active Run recovered through streaming, approval, and tool execution.";
const COMMAND_CALL_ID = "call_active_recovery_sleep";
const API_KEY = "non-secret-active-recovery-smoke";
const ENCODER = new TextEncoder();
const launch = smokeHostInvocation();
const smokeRoot = await mkdtemp(join(tmpdir(), "compileflow-active-run-recovery-"));
let host: SmokeHost | undefined;
let failure: SmokeFailure | undefined;
let browser: Browser | undefined;
let firstStream: ReadableStreamDefaultController<Uint8Array> | undefined;
let providerRequests = 0;
let titleRequests = 0;
let firstRequestObserved!: () => void;
const firstRequest = new Promise<void>((resolvePromise) => {
  firstRequestObserved = resolvePromise;
});

let reportCommandFailure!: (error: Error) => void;
const commandFailure = new Promise<Error>((resolve) => {
  reportCommandFailure = resolve;
});

let provider: ReturnType<typeof Bun.serve> | undefined;
try {
  provider = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const url = new URL(request.url);
      trace(`provider-request:${request.method}:${url.pathname}`);
      if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
        return new Response("unexpected endpoint", { status: 404 });
      }
      if (request.headers.get("authorization") !== `Bearer ${API_KEY}`) {
        return new Response("invalid credential", { status: 401 });
      }
      const body: unknown = await request.json();
      if (!isRecord(body) || body.model !== "deepseek-v4-flash" || body.stream !== true) {
        return new Response("invalid Provider request", { status: 400 });
      }
      // A settled first turn may start the bounded, no-tool title derivation.
      // Its response must never consume the next authoritative task turn.
      const messages = Array.isArray(body.messages) ? body.messages : [];
      if (messages.some((message) => isRecord(message) && message.role === "system"
          && typeof message.content === "string" && message.content.includes("Name this coding task"))
          && (body.tools === undefined || (Array.isArray(body.tools) && body.tools.length === 0))) {
        titleRequests += 1;
        if (titleRequests > 1) return new Response("unexpected extra title request", { status: 409 });
        return eventStreamResponse([{
          id: "active_recovery_title",
          object: "chat.completion.chunk",
          created: 1787443200,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: { role: "assistant", content: "Verify active recovery" }, finish_reason: null }],
        }, {
          id: "active_recovery_title",
          object: "chat.completion.chunk",
          created: 1787443200,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
          usage: { prompt_tokens: 12, completion_tokens: 3, total_tokens: 15 },
        }]);
      }
      providerRequests += 1;
      if (providerRequests === 1) {
        return new Response(new ReadableStream<Uint8Array>({
          start(controller) {
            firstStream = controller;
            controller.enqueue(sse({
              id: "active_recovery_tool",
              object: "chat.completion.chunk",
              created: 1787443200,
              model: "deepseek-v4-flash",
              choices: [{
                index: 0,
                delta: {
                  role: "assistant",
                  reasoning_content: "retain one authoritative active Run",
                  content: STREAM_MARKER,
                },
                finish_reason: null,
              }],
            }));
            firstRequestObserved();
          },
        }), eventStreamHeaders());
      }
      if (providerRequests === 2) {
        const result = messages.find((message) => isRecord(message) && message.role === "tool"
          && message.tool_call_id === COMMAND_CALL_ID);
        const content = isRecord(result) && typeof result.content === "string" ? result.content : "";
        // The model receives a runtime-owned facts header before the command's own output.
        if (!content.startsWith('[CompileFlow tool result facts v1]\n{"toolName":"run_command","outcome":"SUCCEEDED",')) {
          const facts = content.split("\n", 2)[1]?.slice(0, 256) ?? "missing tool result facts";
          const error = new Error(`Expected successful governed /bin/sleep. Received ${facts}`);
          reportCommandFailure(error);
          return new Response(error.message, { status: 409 });
        }
        return eventStreamResponse([
          {
            id: "active_recovery_final",
            object: "chat.completion.chunk",
            created: 1787443201,
            model: "deepseek-v4-flash",
            choices: [{
              index: 0,
              delta: {
                role: "assistant",
                reasoning_content: "verify renderer recovery",
                content: FINAL_MARKER,
              },
              finish_reason: null,
            }],
          },
          {
            id: "active_recovery_final",
            object: "chat.completion.chunk",
            created: 1787443201,
            model: "deepseek-v4-flash",
            choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
            usage: { prompt_tokens: 31, completion_tokens: 9, total_tokens: 40 },
          },
        ]);
      }
      return new Response("unexpected extra Provider request", { status: 409 });
    },
  });
  const workspace = join(smokeRoot, "workspace");
  const sessions = join(smokeRoot, "sessions");
  const state = join(smokeRoot, "state");
  await mkdir(workspace, { recursive: true, mode: 0o700 });
  await mkdir(sessions, { recursive: true, mode: 0o700 });
  await mkdir(state, { recursive: true, mode: 0o700 });
  await chmod(state, 0o700);
  await writeFile(join(workspace, "README.md"), "# Active Run recovery smoke\n");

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
  host = startSmokeHost({ launch, cwd: workspace, environment, budgets: WEB_SMOKE_HOST_BUDGETS });
  const startup = await host.ready;
  const origin = `http://127.0.0.1:${String(startup.port)}`;
  browser = await chromium.launch({ headless: true });
  const context = await browser.newContext({ locale: "en-US" });
  let page = await context.newPage();
  await page.goto(`${origin}/#token=${encodeURIComponent(startup.capability)}`);
  trace("host-ready");
  observePage(page);
  trace("renderer-ready");

  const composer = page.getByRole("textbox", { name: /Task composer|任务输入/u });
  await composer.fill("Prove active Renderer recovery with one bounded command.");
  await page.getByRole("button", { name: /Send|发送/u }).click();
  trace("task-sent");
  await bounded(firstRequest, 15_000, "Provider did not receive the first turn");
  trace("provider-streaming");
  await page.getByText(STREAM_MARKER, { exact: true }).waitFor();

  page = await reloadRenderer(page);
  trace("streaming-recovered");
  await page.getByText(STREAM_MARKER, { exact: true }).waitFor();
  releaseToolCall();

  await page.locator("[data-approval-dock]").waitFor();
  await page.getByText("/bin/sleep", { exact: false }).first().waitFor();
  page = await reloadRenderer(page);
  trace("approval-recovered");
  await page.locator("[data-approval-dock]").waitFor();
  await page.getByRole("button", { name: /Allow once|仅允许本次/u }).click();
  await page.locator("[data-approval-dock]").waitFor({ state: "hidden" });

  page = await reloadRenderer(page);
  trace("tool-recovered");
  const toolRecovery = await Promise.race([
    page.locator('[data-context-status="running"]').waitFor()
      .then(() => page.getByText(FINAL_MARKER, { exact: true }).waitFor({ timeout: 15_000 })),
    commandFailure,
  ]);
  if (toolRecovery instanceof Error) throw toolRecovery;
  if (providerRequests !== 2) {
    throw new Error(`Expected two Provider turns; received ${String(providerRequests)}`);
  }
  if (titleRequests > 1) {
    throw new Error(`Expected at most one title derivation; received ${String(titleRequests)}`);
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
    closeStream: () => firstStream?.close(),
    timeoutMs: 5_000,
  });
}
process.stdout.write(
  "Verified active Run Renderer recovery during streaming, approval, and governed tool execution.\n",
);

function releaseToolCall(): void {
  const controller = firstStream;
  if (controller === undefined) throw new Error("Provider stream was not established");
  const argumentsJson = JSON.stringify({ argv: ["/bin/sleep", "5"], timeoutSeconds: 10 });
  controller.enqueue(sse({
    id: "active_recovery_tool",
    object: "chat.completion.chunk",
    created: 1787443200,
    model: "deepseek-v4-flash",
    choices: [{
      index: 0,
      delta: {
        tool_calls: [{
          index: 0,
          id: COMMAND_CALL_ID,
          type: "function",
          function: { name: "run_command", arguments: argumentsJson },
        }],
      },
      finish_reason: null,
    }],
  }));
  controller.enqueue(sse({
    id: "active_recovery_tool",
    object: "chat.completion.chunk",
    created: 1787443200,
    model: "deepseek-v4-flash",
    choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }],
    usage: { prompt_tokens: 23, completion_tokens: 7, total_tokens: 30 },
  }));
  controller.enqueue(ENCODER.encode("data: [DONE]\n\n"));
  controller.close();
  firstStream = undefined;
}

async function reloadRenderer(page: Page): Promise<Page> {
  await page.reload({ waitUntil: "domcontentloaded" });
  await page.getByRole("textbox", { name: /Task composer|任务输入/u }).waitFor();
  return page;
}

function observePage(page: Page): void {
  page.on("console", (message) => {
    if (message.type() === "error") trace(`renderer-error:${message.text().slice(0, 240)}`);
  });
  page.on("pageerror", (error) => trace(`renderer-pageerror:${error.message.slice(0, 240)}`));
}

function bounded<T>(promise: Promise<T>, milliseconds: number, message: string): Promise<T> {
  return Promise.race([
    promise,
    new Promise<never>((_resolve, reject) => {
      setTimeout(() => reject(new Error(
        `${message}. Java diagnostics: ${(host?.diagnostics() ?? "").replace(/[\u0000-\u001f\u007f]/gu, " ").slice(-2_048)}`,
      )), milliseconds);
    }),
  ]);
}

function trace(value: string): void {
  process.stderr.write(`[active-recovery-smoke] ${value}\n`);
}

function sse(value: unknown): Uint8Array {
  return ENCODER.encode(`data: ${JSON.stringify(value)}\n\n`);
}

function eventStreamResponse(chunks: readonly unknown[]): Response {
  return new Response(
    `${chunks.map((chunk) => `data: ${JSON.stringify(chunk)}\n\n`).join("")}data: [DONE]\n\n`,
    eventStreamHeaders(),
  );
}

function eventStreamHeaders(): ResponseInit {
  return {
    status: 200,
    headers: {
      "Content-Type": "text/event-stream",
      "Cache-Control": "no-cache",
    },
  };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
