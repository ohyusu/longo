import { existsSync, readFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { dirname, resolve } from "node:path";
import { productExecutionMode, productHostClass, PRODUCT_STATUS_HOST_CLASS, requirePackagedExecutionMode } from "../../../../scripts/product-execution-mode.js";

import { availableProductProviders } from "./product-config.js";

const MAX_ARGUMENTS = 256;
const MAX_ARGUMENT_CHARACTERS = 16_384;
const MAX_SESSION_ID_CHARACTERS = 160;
const PORTABLE_SESSION_ID = /^[A-Za-z0-9_][A-Za-z0-9._:\/-]*$/;

export interface TerminalArguments {
  readonly runtimeCommand: string;
  readonly bundledRuntime: boolean;
  readonly runtimeArgs: readonly string[];
  readonly runtimeCwd: string;
  readonly prompt: string;
  readonly sessionId: string;
  readonly continueSession: boolean;
  readonly resumeSession: boolean;
  readonly actor: string;
  readonly web: boolean;
  readonly noOpen: boolean;
}

export function parseTerminalArguments(argv: readonly string[]): TerminalArguments {
  let runtimeCommand = "";
  let bundledRuntime = false;
  const runtimeArgs: string[] = [];
  let runtimeCwd = process.cwd();
  let prompt = "";
  let sessionId = "";
  let continueSession = false;
  let resumeSession = false;
  let sessionSelectionArguments = 0;
  let actor = process.env.LONGO_ACTOR?.trim()
    || `local:${process.env.USER?.trim() || "unknown"}`;
  let web = false;
  let noOpen = false;

  for (let index = 0; index < argv.length; index++) {
    const argument = argv[index];
    if (argument === undefined) break;
    const value = (): string => {
      const next = argv[++index];
      if (next === undefined || next.length === 0) {
        throw new Error(`${argument} requires a non-empty value`);
      }
      if (next.length > MAX_ARGUMENT_CHARACTERS) {
        throw new Error(`${argument} exceeds the argument size bound`);
      }
      return next;
    };
    switch (argument) {
      case "--runtime-command": runtimeCommand = value(); break;
      case "--runtime-arg": runtimeArgs.push(value()); break;
      case "--runtime-cwd": runtimeCwd = resolve(value()); break;
      case "--prompt": prompt = value(); break;
      case "--session-id":
        sessionSelectionArguments++;
        sessionId = portableSessionId(value());
        break;
      case "--continue":
        sessionSelectionArguments++;
        continueSession = true;
        break;
      case "--resume":
        sessionSelectionArguments++;
        resumeSession = true;
        break;
      case "--actor": actor = value(); break;
      case "--web": web = true; break;
      case "--no-open": noOpen = true; break;
      case "--help": throw new TerminalHelp();
      default: throw new Error(`Unknown terminal argument: ${argument}`);
    }
  }
  if (runtimeArgs.length > MAX_ARGUMENTS) {
    throw new Error(`--runtime-arg exceeds the ${MAX_ARGUMENTS} argument bound`);
  }
  if (sessionSelectionArguments > 1) {
    throw new Error("Use only one of --session-id, --continue or --resume");
  }
  if (resumeSession && prompt.length > 0) {
    throw new Error("--resume opens an interactive picker and cannot be combined with --prompt");
  }
  if (noOpen && !web) {
    throw new Error("--no-open requires --web");
  }
  if (web && (prompt.length > 0 || sessionSelectionArguments > 0)) {
    throw new Error(
      "--web uses the Workbench composer and Session rail; prompt/session CLI options do not apply",
    );
  }
  if (runtimeCommand.length === 0) {
    const launch = bundledRuntimeLaunch(web);
    runtimeCommand = launch.command;
    runtimeArgs.unshift(...launch.args);
    bundledRuntime = true;
  }
  return Object.freeze({
    runtimeCommand,
    bundledRuntime,
    runtimeArgs: Object.freeze(runtimeArgs),
    runtimeCwd,
    prompt,
    sessionId,
    continueSession,
    resumeSession,
    actor,
    web,
    noOpen,
  });
}

export class TerminalHelp extends Error {}

/** Resolves one persistent conversation identity before the Runtime starts. */
export function resolveTerminalSessionId(configured: string): string {
  return configured.length > 0 ? configured : `session_${randomUUID()}`;
}

export const TERMINAL_USAGE = `Usage:
  longo code [options]
  longo [options]
  longo configure [--provider <id> --model <id> [--reasoning-effort <auto|off|low|high|max>] [--base-url <https-url>]]
  longo config show
  longo auth <login|status|logout> <${availableProductProviders().join("|")}>
  longo doctor [--json] [--check-credential]

Options:
  --prompt <text>             Start the first coding task immediately
  --web                       Start the foreground loopback Web product surface
  --no-open                   With --web, do not open the system browser
  --session-id <opaque-id>    Use and append to a persistent session identity
  --continue                  Continue the newest session in this project
  --resume                    Open the searchable project session picker
  --actor <identity>          Audited actor attached to exact approvals
  --runtime-command <path>    Development override for the bundled Runtime
  --runtime-arg <argument>    Repeatable exact Runtime argv item (no shell)
  --runtime-cwd <directory>   Runtime working directory
  --help                      Show this help

Omit session options to create a persistent session. In the ready composer,
type /new for a fresh session, /history to show committed fork versions,
/fork to branch the latest committed history, or /resume to switch sessions.
Use /fork --at <version> to branch from a displayed final assistant boundary.
Use /fork --current-model-profile after changing model settings to preserve the old
session and continue on a branch bound to the current configuration; combine it
with --at in either order when both changes are intentional. First
launch opens provider setup and uses the system
credential store; API keys are never written to Longo config. Users do
not install Node, Bun, a JDK or a VM.`;

export interface BundledRuntimeLaunch {
  readonly command: string;
  readonly args: readonly string[];
}

export function bundledRuntimeLaunch(web: boolean, environment: Readonly<NodeJS.ProcessEnv> = process.env): BundledRuntimeLaunch {
  const runtimeRoot = resolve(dirname(process.execPath), "runtime");
  const executionMode = productExecutionMode(environment.LONGO_EXECUTION_MODE);
  requirePackagedExecutionMode(executionMode, readFileSync(resolve(runtimeRoot, "../EXECUTION_MODES"), "utf8"));
  if (process.platform === "win32") {
    const command = resolve(runtimeRoot, "jre", "bin", "java.exe");
    if (!existsSync(command)) {
      throw new Error(`Bundled Runtime is missing at ${command}; development runs require --runtime-command`);
    }
    const main = web
      ? "io.github.ohyusu.longo.web.LongoWebMain"
      : "io.github.ohyusu.longo.appserver.LongoAppServerMain";
    return Object.freeze({
      command,
      args: Object.freeze([
        "-Xms16m", "-Xmx4g", "-Xshare:on", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Dfile.encoding=UTF-8",
        "-Djava.awt.headless=true", `-Dlongo.appserver.host=${productHostClass(executionMode)}`,
        `-Dlongo.appserver.statusHost=${PRODUCT_STATUS_HOST_CLASS}`,
        "-cp", resolve(runtimeRoot, "lib", "*"), main,
      ]),
    });
  }
  const command = web ? bundledWebRuntimePath() : bundledRuntimePath();
  if (!existsSync(command)) {
    throw new Error(
      `Bundled Runtime is missing at ${command}; development runs require --runtime-command`,
    );
  }
  return Object.freeze({ command, args: Object.freeze([]) });
}

/** Returns the package-relative Runtime path without touching the filesystem. */
export function bundledRuntimePath(): string {
  if (process.platform === "win32") {
    return resolve(dirname(process.execPath), "runtime", "jre", "bin", "java.exe");
  }
  const executable = "longo-app-server";
  return resolve(dirname(process.execPath), "runtime", "bin", executable);
}

/** Returns the package-relative foreground Web Host path. */
export function bundledWebRuntimePath(): string {
  if (process.platform === "win32") {
    return resolve(dirname(process.execPath), "runtime", "jre", "bin", "java.exe");
  }
  const executable = "longo-web";
  return resolve(dirname(process.execPath), "runtime", "bin", executable);
}

function portableSessionId(value: string): string {
  if (value.length > MAX_SESSION_ID_CHARACTERS || !PORTABLE_SESSION_ID.test(value)) {
    throw new Error(
      "--session-id must be 1-160 portable characters: letters, digits, _, ., :, / or -",
    );
  }
  return value;
}
