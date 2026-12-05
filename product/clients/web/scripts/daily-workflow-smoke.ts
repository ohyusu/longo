import { createHash } from "node:crypto";
import { spawnSync } from "node:child_process";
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

import { chromium, type Browser, type Page } from "@playwright/test";

if (Bun.version !== "1.3.14") {
  throw new Error(`Daily workflow evidence requires Bun 1.3.14; received ${Bun.version}`);
}

const API_KEY = "non-secret-daily-workflow-smoke";
const INITIAL_SOURCE = `final class Main {
    static int value() { return 1; }

    public static void main(String[] args) {
        if (value() != 2) throw new AssertionError(value());
    }
}
`;
const FINAL_SOURCE = INITIAL_SOURCE.replace("return 1", "return 2");
const FINAL_MARKER = "The fix is implemented and the matching Java check passed.";
const STAGED_BASELINE = "staged baseline\n";
const STAGED_WORK = "user staged work\n";
const UNSTAGED_BASELINE = "unstaged baseline\n";
const UNSTAGED_WORK = "user unstaged work\n";
const UNTRACKED_WORK = "user untracked work\n";
const launch = smokeHostInvocation();
const javac = Bun.which("javac");
if (javac === null) throw new Error("Daily workflow evidence requires javac on PATH");
const smokeRoot = await mkdtemp(join(tmpdir(), "compileflow-daily-workflow-"));
let host: SmokeHost | undefined;
let failure: SmokeFailure | undefined;
let browser: Browser | undefined;
let providerRequests = 0;
const rendererErrors: string[] = [];

const workspace = join(smokeRoot, "workspace");
const source = join(workspace, "Main.java");
const sessions = join(smokeRoot, "sessions");
const state = join(smokeRoot, "state");
const classes = join(workspace, "target", "classes");

const patchArguments = JSON.stringify({
  files: [{
    path: "Main.java",
    operation: "update",
    expectedSha256: sha256(INITIAL_SOURCE),
    replacements: [{ oldText: "return 1", newText: "return 2" }],
  }],
});
const checkArguments = JSON.stringify({
  argv: [javac, "-d", "target/classes", "Main.java"],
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
      const body: unknown = await request.json();
      if (!isRecord(body) || body.model !== "deepseek-v4-flash"
          || body.stream !== true || body.parallel_tool_calls === true) {
        trace(`invalid-provider-request:${JSON.stringify(isRecord(body) ? {
          model: body.model,
          stream: body.stream,
          parallel_tool_calls: body.parallel_tool_calls,
          keys: Object.keys(body),
        } : body)}`);
        return new Response("invalid Provider request", { status: 400 });
      }
      // The Product Host starts a bounded, no-tool title derivation alongside a
      // new task. It uses the same Provider endpoint, so keep that auxiliary
      // request out of the task-turn script and return a plain title response.
      const messages = Array.isArray(body.messages) ? body.messages : [];
      if (messages.some((message) => isRecord(message)
          && typeof message.content === "string"
          && message.content.includes("Name this coding task"))) {
        return eventStreamResponse([{
          id: "daily_workflow_title",
          object: "chat.completion.chunk",
          created: 1787529600,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: { role: "assistant", content: "Fix Main.value" }, finish_reason: null }],
        }, {
          id: "daily_workflow_title",
          object: "chat.completion.chunk",
          created: 1787529600,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
          usage: { prompt_tokens: 12, completion_tokens: 3, total_tokens: 15 },
        }]);
      }
      providerRequests += 1;
      trace(`provider-request:${String(providerRequests)}`);
      if (providerRequests === 1) {
        return toolCallResponse("daily_patch", "apply_patch", patchArguments, 23, 8);
      }
      if (providerRequests === 2) {
        return toolCallResponse("daily_check", "run_command", checkArguments, 29, 7);
      }
      if (providerRequests === 3) {
        return eventStreamResponse([
          {
            id: "daily_workflow_final",
            object: "chat.completion.chunk",
            created: 1787529600,
            model: "deepseek-v4-flash",
            choices: [{
              index: 0,
              delta: {
                role: "assistant",
                reasoning_content: "report only settled workspace and check facts",
                content: FINAL_MARKER,
              },
              finish_reason: null,
            }],
          },
          {
            id: "daily_workflow_final",
            object: "chat.completion.chunk",
            created: 1787529600,
            model: "deepseek-v4-flash",
            choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
            usage: { prompt_tokens: 35, completion_tokens: 11, total_tokens: 46 },
          },
        ]);
      }
      return new Response("unexpected extra Provider request", { status: 409 });
    },
  });
  await mkdir(classes, { recursive: true, mode: 0o700 });
  await mkdir(sessions, { recursive: true, mode: 0o700 });
  await mkdir(state, { recursive: true, mode: 0o700 });
  await chmod(state, 0o700);
  await writeFile(source, INITIAL_SOURCE);
  await writeFile(join(workspace, ".gitignore"), "target/\n");
  await writeFile(join(workspace, "staged.txt"), STAGED_BASELINE);
  await writeFile(join(workspace, "unstaged.txt"), UNSTAGED_BASELINE);
  initializeGitWorkspace(workspace);
  await writeFile(join(workspace, "staged.txt"), STAGED_WORK);
  git(workspace, ["add", "--", "staged.txt"]);
  await writeFile(join(workspace, "unstaged.txt"), UNSTAGED_WORK);
  await writeFile(join(workspace, "untracked.txt"), UNTRACKED_WORK);

  host = startSmokeHost({
    launch,
    cwd: workspace,
    budgets: WEB_SMOKE_HOST_BUDGETS,
    environment: {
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
    },
  });
  const startup = await host.ready;
  browser = await chromium.launch({ headless: true });
  const context = await browser.newContext({ locale: "en-US" });
  const page = await context.newPage();
  observePage(page);
  const origin = `http://127.0.0.1:${String(startup.port)}`;
  const response = await page.goto(`${origin}/#token=${encodeURIComponent(startup.capability)}`);
  const csp = response?.headers()["content-security-policy"] ?? "";
  if (!csp.includes("script-src 'self'")
      || !csp.includes("style-src 'self'")
      || !csp.includes("style-src-elem 'self' 'unsafe-inline'")
      || !csp.includes("style-src-attr 'unsafe-inline'")) {
    throw new Error(`The real Product Host omitted the expected local CSP: ${csp}`);
  }
  await page.getByRole("textbox", { name: /Task composer|任务输入/u }).waitFor();
  trace("renderer-ready");

  await page.getByRole("textbox", { name: /Task composer|任务输入/u })
    .fill("Fix Main.value, run the matching Java check, and leave reviewable evidence.");
  await page.getByRole("button", { name: /Send|发送/u }).click();
  await approveNext(page, "Main.java");

  // The first write has settled and crossed Java's delivery-checkpoint
  // barrier, while the same Run is still waiting to execute its check. Prove
  // that Review consumes the live Java Diff instead of a terminal-only
  // fixture or a browser-computed workspace scan.
  const liveReview = await openReview(page);
  await liveReview.getByRole("tab", { name: /^(?:Changes|变更)/u }).click();
  await liveReview.getByRole("button", { name: "Main.java", exact: true }).click();
  const liveDeepReview = page.getByRole("region", { name: /Changes review|变更审查/u });
  await liveDeepReview.getByText("return 2", { exact: false }).first().waitFor();
  await liveDeepReview.getByRole("button", { name: /Back to review|返回审查/u }).click();
  await page.getByRole("button", { name: /Back to task|返回任务/u }).click();

  await approveNext(page, "javac");
  await page.getByText(FINAL_MARKER, { exact: true }).waitFor({ timeout: 20_000 });

  if (await readFile(source, "utf8") !== FINAL_SOURCE) {
    throw new Error("The approved patch did not produce the exact expected source");
  }
  if (providerRequests !== 3) {
    throw new Error(`Expected three Provider turns; received ${String(providerRequests)}`);
  }

  const review = await openReview(page);
  await review.getByRole("tab", { name: /^(?:Checks|检查)/u }).click();
  await review.getByText(/The latest checks cover the current changes|最新检查已覆盖当前变更/u)
    .waitFor();
  await review.getByRole("tab", { name: /Changes|变更/u }).click();
  await review.getByRole("button", { name: "Main.java", exact: true }).click();
  const deepReview = page.getByRole("region", { name: /Changes review|变更审查/u });
  await deepReview.getByText("return 2", { exact: false }).first().waitFor();
  await deepReview.getByRole("button", { name: /Back to review|返回审查/u }).click();

  await review.getByRole("button", { name: /Commit changes|提交变更/u }).click();
  const dialog = page.getByRole("dialog", { name: /^(?:Deliver reviewed changes|交付已审查的变更)$/u });
  try {
    await dialog.waitFor();
  } catch (error) {
    const visibleProductCopy = (await page.locator("body").innerText()).slice(-6_000);
    throw new Error(
      `Commit review did not appear. Provider requests: ${String(providerRequests)}. Product UI: ${visibleProductCopy}. Java diagnostics: ${host?.diagnostics() ?? ""}. Renderer errors: ${rendererErrors.join(" | ")}`,
      { cause: error },
    );
  }
  await dialog.getByText("Main.java", { exact: false }).first().waitFor();
  await dialog.getByRole("button", { name: /^Commit$|确认提交/u }).click();
  await dialog.getByText(/Changes committed|变更已提交/u, { exact: true }).waitFor({ timeout: 15_000 });
  await dialog.getByRole("button", { name: /Close|关闭/u }).click();
  await page.getByText(/Task delivered|任务已交付/u, { exact: true }).waitFor();

  const committed = git(workspace, ["show", "HEAD:Main.java"]);
  if (committed !== FINAL_SOURCE.trimEnd()) {
    throw new Error("Git delivery did not commit the exact reviewed source");
  }
  if (git(workspace, ["show", "--format=", "--name-only", "HEAD"]) !== "Main.java") {
    throw new Error("Git delivery committed paths outside the exact reviewed task");
  }
  const preservedStatus = git(workspace, ["status", "--porcelain=v1"]);
  if (preservedStatus !== "M  staged.txt\n M unstaged.txt\n?? untracked.txt") {
    throw new Error(`Git delivery did not preserve unrelated user work: ${preservedStatus}`);
  }
  if (await readFile(join(workspace, "staged.txt"), "utf8") !== STAGED_WORK
      || await readFile(join(workspace, "unstaged.txt"), "utf8") !== UNSTAGED_WORK
      || await readFile(join(workspace, "untracked.txt"), "utf8") !== UNTRACKED_WORK) {
    throw new Error("Git delivery changed unrelated user file content");
  }
  if (rendererErrors.length > 0) {
    throw new Error(`The real Product workflow emitted Renderer errors: ${rendererErrors.join(" | ")}`);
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
  "Verified the Java-authoritative daily loop: approval, active-run Diff, matching check, deep review, and Git delivery.\n",
);

async function approveNext(page: Page, expectedTarget: string): Promise<void> {
  const dock = page.locator("[data-approval-dock]");
  try {
    await dock.waitFor({ timeout: 15_000 });
  } catch (error) {
    const visibleProductCopy = (await page.locator("body").innerText()).slice(-4_096);
    throw new Error(
      `Approval for ${expectedTarget} did not appear. Product UI: ${visibleProductCopy}. Java diagnostics: ${host?.diagnostics() ?? ""}`,
      { cause: error },
    );
  }
  await dock.getByText(expectedTarget, { exact: false }).first().waitFor();
  await dock.getByRole("button", { name: /Allow once|仅允许本次/u }).click();
  await dock.waitFor({ state: "hidden" });
}

async function openReview(page: Page) {
  const surfaces = page.locator("[data-review-surface]");
  for (let index = 0; index < await surfaces.count(); index += 1) {
    const candidate = surfaces.nth(index);
    if (await candidate.isVisible()
        && await candidate.getByRole("tab", { name: /^(?:Checks|检查)/u }).count() > 0) return candidate;
  }
  // The task header owns the stable entry into the review loop. Product copy
  // intentionally names the user's next action (view the changes) instead of
  // exposing the older implementation-oriented "open review" wording.
  const explicit = page.getByRole("button", { name: /Review changes|审查变更/u });
  const triggerCandidates = await explicit.count() > 0
    ? explicit
    : page.locator("[data-review-panel-open]");
  let trigger = triggerCandidates.last();
  try {
    await trigger.click();
  } catch (error) {
    const visibleProductCopy = (await page.locator("body").innerText()).slice(-4_096);
    throw new Error(`Review trigger did not appear. Product UI: ${visibleProductCopy}`, { cause: error });
  }
  // The desktop layout may render Review as an overview workspace rather
  // than an ARIA complementary panel. Resolve the visible Product surface
  // after its tab contract is attached; scoping to body would mix a retained
  // transition surface with the current Review and can hide duplicate-path
  // regressions behind an arbitrary `.first()`.
  const tab = page.getByRole("tab", { name: /^(?:Checks|检查)/u });
  const deepReview = page.getByRole("region", { name: /Changes review|变更审查/u });
  await tab.or(deepReview).first().waitFor({ timeout: 15_000 });
  if (!await tab.first().isVisible() && await deepReview.isVisible()) {
    await deepReview.getByRole("button", { name: /Back to review|返回审查/u }).click();
  }
  await tab.waitFor({ timeout: 15_000 });
  const surface = page.locator("[data-review-surface]:visible").filter({ has: tab }).last();
  await surface.waitFor();
  return surface;
}

function toolCallResponse(
  id: string,
  toolName: string,
  argumentsJson: string,
  promptTokens: number,
  completionTokens: number,
): Response {
  return eventStreamResponse([
    {
      id,
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{
        index: 0,
        delta: {
          role: "assistant",
          reasoning_content: "request one governed operation",
          content: "",
          tool_calls: [{
            index: 0,
            id: `call_${id}`,
            type: "function",
            function: { name: toolName, arguments: argumentsJson },
          }],
        },
        finish_reason: null,
      }],
    },
    {
      id,
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }],
      usage: {
        prompt_tokens: promptTokens,
        completion_tokens: completionTokens,
        total_tokens: promptTokens + completionTokens,
      },
    },
  ]);
}

function eventStreamResponse(chunks: readonly unknown[]): Response {
  return new Response(
    `${chunks.map((chunk) => `data: ${JSON.stringify(chunk)}\n\n`).join("")}data: [DONE]\n\n`,
    {
      status: 200,
      headers: { "Content-Type": "text/event-stream", "Cache-Control": "no-cache" },
    },
  );
}

function initializeGitWorkspace(directory: string): void {
  git(directory, ["init", "-b", "main"]);
  git(directory, ["config", "user.name", "CompileFlow Product Smoke"]);
  git(directory, ["config", "user.email", "product-smoke@invalid.example"]);
  git(directory, ["add", "Main.java", ".gitignore", "staged.txt", "unstaged.txt"]);
  git(directory, ["commit", "-m", "Initial fixture"]);
}

function git(directory: string, args: readonly string[]): string {
  const result = spawnSync("git", args, { cwd: directory, encoding: "utf8" });
  if (result.status !== 0) {
    throw new Error(`git ${args.join(" ")} failed: ${result.stderr}`);
  }
  return result.stdout.trimEnd();
}

function sha256(value: string): string {
  return createHash("sha256").update(value).digest("hex");
}

function observePage(page: Page): void {
  page.on("console", (message) => {
    if (message.type() === "error") {
      const location = message.location();
      rendererErrors.push(`${message.text().slice(0, 512)} @ ${location.url}:${String(location.lineNumber)}`);
    }
  });
  page.on("pageerror", (error) => rendererErrors.push(error.message.slice(0, 512)));
}

function trace(value: string): void {
  process.stderr.write(`[daily-workflow-smoke] ${value}\n`);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
