import { randomUUID } from "node:crypto";
import {
  chmodSync,
  closeSync,
  existsSync,
  fsyncSync,
  lstatSync,
  mkdirSync,
  openSync,
  readFileSync,
  realpathSync,
  renameSync,
  statSync,
  unlinkSync,
  writeFileSync,
} from "node:fs";
import { basename, dirname, isAbsolute, join } from "node:path";
import { isSessionNavigationId } from "@ohyusu/longo-app-client/platform";

const STATE_VERSION = 1;
const MAX_STATE_BYTES = 16_384;
const MAX_WORKSPACE_PATH_CHARACTERS = 4_096;
export const MAX_RECENT_WORKSPACES = 12;

interface PersistedWorkspaceState {
  readonly version: 1;
  readonly workspaces: readonly PersistedWorkspace[];
}

interface PersistedWorkspace {
  readonly path: string;
  readonly lastOpenedAt: string;
  readonly sessionId: string | null;
}

export interface RecentWorkspace {
  readonly path: string;
  readonly lastOpenedAt: string;
  /** Opaque launch hint only; the Java Product Host validates Session ownership. */
  readonly sessionId: string | null;
}

export interface WriteRecentWorkspaceOptions {
  readonly sessionId?: string;
  readonly openedAt?: Date;
}

export type WorkspaceOpenAdmission =
  | { readonly status: "authorized"; readonly path: string }
  | { readonly status: "confirmation-required"; readonly path: string }
  | { readonly status: "unavailable" }
  | { readonly status: "confirmation-mismatch" };

/**
 * Resolve a user-selected directory to a stable absolute path. A missing path,
 * file, malformed value, or path containing display-hostile control bytes is
 * rejected before it can become a Desktop launch preference.
 */
export function canonicalWorkspaceDirectory(value: unknown): string | undefined {
  if (typeof value !== "string" || value.length === 0
    || value.length > MAX_WORKSPACE_PATH_CHARACTERS || !isAbsolute(value)
    || /[\u0000-\u001f\u007f]/u.test(value)) return undefined;
  try {
    const canonical = realpathSync.native(value);
    return statSync(canonical).isDirectory() ? canonical : undefined;
  } catch {
    return undefined;
  }
}

/**
 * Read the last successfully launched workspace. The state file is local
 * Desktop launch preference only: malformed, oversized, symlinked, stale, or
 * future-version state is ignored and the native picker remains the fallback.
 */
export function readRecentWorkspace(stateFile: string): string | undefined {
  return readRecentWorkspaces(stateFile)[0]?.path;
}

/**
 * Read the bounded most-recently-opened Desktop project catalog. Missing
 * directories are omitted instead of turning a stale launch preference into a
 * broken project action. The catalog contains no Agent or Session state; its
 * optional opaque task id is only a launch hint that Java validates.
 */
export function readRecentWorkspaces(stateFile: string): readonly RecentWorkspace[] {
  try {
    const stat = lstatSync(stateFile);
    if (!stat.isFile() || stat.isSymbolicLink() || stat.size > MAX_STATE_BYTES) {
      return Object.freeze([]);
    }
    const parsed: unknown = JSON.parse(readFileSync(stateFile, "utf8"));
    if (!isPersistedWorkspaceState(parsed)) return Object.freeze([]);
    const seen = new Set<string>();
    const workspaces: RecentWorkspace[] = [];
    for (const entry of parsed.workspaces) {
      const canonical = canonicalWorkspaceDirectory(entry.path);
      if (canonical === undefined || seen.has(canonical)) continue;
      seen.add(canonical);
      workspaces.push(Object.freeze({
        path: canonical,
        lastOpenedAt: entry.lastOpenedAt,
        sessionId: entry.sessionId,
      }));
    }
    return Object.freeze(workspaces);
  } catch {
    return Object.freeze([]);
  }
}

/** Resolve only a path already issued by this Desktop Host's recent catalog. */
export function resolveRecentWorkspace(stateFile: string, value: unknown): string | undefined {
  if (typeof value !== "string") return undefined;
  return readRecentWorkspaces(stateFile).find((workspace) => workspace.path === value)?.path;
}

/**
 * Resolve the complete launch preference for one already-canonical workspace.
 * An opaque task id remains only a hint: the replacement Java Product Host
 * still validates that the Session belongs to this workspace.
 */
export function resolveRecentWorkspaceLaunch(
  stateFile: string,
  value: unknown,
): RecentWorkspace | undefined {
  if (typeof value !== "string") return undefined;
  return readRecentWorkspaces(stateFile).find((workspace) => workspace.path === value);
}

/**
 * Admit a Renderer-requested workspace without turning a projected path into
 * filesystem authority. An MRU path is already authorized by a successful
 * Desktop launch. Any older Java-catalog path needs an exact native folder
 * confirmation before it can start a replacement Host.
 */
export function admitWorkspaceOpen(
  stateFile: string,
  requested: unknown,
  confirmedSelection?: unknown,
): WorkspaceOpenAdmission {
  const candidate = canonicalWorkspaceDirectory(requested);
  if (candidate === undefined) return { status: "unavailable" };
  const recent = resolveRecentWorkspace(stateFile, candidate);
  if (recent !== undefined) return { status: "authorized", path: recent };
  if (confirmedSelection === undefined) {
    return { status: "confirmation-required", path: candidate };
  }
  const confirmed = canonicalWorkspaceDirectory(confirmedSelection);
  return confirmed === candidate
    ? { status: "authorized", path: candidate }
    : { status: "confirmation-mismatch" };
}

/**
 * Atomically retain one canonical workspace after its Java Host has started.
 * No Session, Agent, model, credential, or protocol state is stored here. A
 * bounded task id may be retained as an opaque launch hint; it grants no
 * authority and is revalidated by every replacement Java Host.
 */
export function writeRecentWorkspace(
  stateFile: string,
  workspace: string,
  options: WriteRecentWorkspaceOptions = {},
): string {
  const canonical = canonicalWorkspaceDirectory(workspace);
  if (canonical === undefined) throw new Error("Workspace preference requires an existing directory");
  if (options.sessionId !== undefined && !isSessionNavigationId(options.sessionId)) {
    throw new Error("Workspace task launch hint is invalid");
  }
  const openedAt = options.openedAt ?? new Date();
  const lastOpenedAt = openedAt.toISOString();
  const workspaces = [
    { path: canonical, lastOpenedAt, sessionId: options.sessionId ?? null },
    ...readRecentWorkspaces(stateFile).filter((entry) => entry.path !== canonical),
  ].slice(0, MAX_RECENT_WORKSPACES);
  const state: PersistedWorkspaceState = { version: STATE_VERSION, workspaces };
  let payload = Buffer.from(`${JSON.stringify(state)}\n`, "utf8");
  while (payload.length > MAX_STATE_BYTES && workspaces.length > 1) {
    workspaces.pop();
    payload = Buffer.from(`${JSON.stringify(state)}\n`, "utf8");
  }
  if (payload.length > MAX_STATE_BYTES) {
    throw new Error("Workspace preference exceeds its byte budget");
  }

  const stateDirectory = dirname(stateFile);
  mkdirSync(stateDirectory, { recursive: true, mode: 0o700 });
  const temporary = join(
    stateDirectory,
    `.${basename(stateFile)}.${String(process.pid)}.${randomUUID()}.tmp`,
  );
  let descriptor: number | undefined;
  try {
    descriptor = openSync(temporary, "wx", 0o600);
    writeFileSync(descriptor, payload);
    fsyncSync(descriptor);
    closeSync(descriptor);
    descriptor = undefined;
    renameSync(temporary, stateFile);
    if (process.platform !== "win32") chmodSync(stateFile, 0o600);
    return canonical;
  } finally {
    if (descriptor !== undefined) closeSync(descriptor);
    if (existsSync(temporary)) unlinkSync(temporary);
  }
}

function isPersistedWorkspaceState(value: unknown): value is PersistedWorkspaceState {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const record = value as Readonly<Record<string, unknown>>;
  return Object.keys(record).length === 2
    && record.version === STATE_VERSION
    && Array.isArray(record.workspaces)
    && record.workspaces.length <= MAX_RECENT_WORKSPACES
    && record.workspaces.every(isPersistedWorkspace);
}

function isPersistedWorkspace(value: unknown): value is PersistedWorkspace {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const record = value as Readonly<Record<string, unknown>>;
  if (Object.keys(record).length !== 3
    || typeof record.path !== "string"
    || typeof record.lastOpenedAt !== "string"
    || !(record.sessionId === null || isSessionNavigationId(record.sessionId))) return false;
  try {
    return new Date(record.lastOpenedAt).toISOString() === record.lastOpenedAt;
  } catch {
    return false;
  }
}
