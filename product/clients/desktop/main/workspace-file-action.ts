import type { WorkspaceFileContext } from "@ohyusu/longo-app-client/platform";
import { createHash } from "node:crypto";
import {
  closeSync, constants, fstatSync, lstatSync, opendirSync, openSync, readSync, realpathSync, statSync,
} from "node:fs";
import { basename, dirname, isAbsolute, join, relative, sep, win32 } from "node:path";

const MAX_WORKSPACE_PATH_BYTES = 4_096;
const MAX_OWNER_BYTES = 8_192;
const OWNER_FILE = "longo-session.json";
// A text budget for Git pointer records, independent of the target OS path limit.
const MAX_GIT_POINTER_BYTES = 8_192;
const MAX_REPOSITORY_LABEL_CHARACTERS = 64;
const SESSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,159}$/u;

/**
 * Resolves the exact Java-owned checkout for a native file action. A Worktree
 * context must match the deterministic managed layout and its private Git
 * owner record; Renderer path text never selects an arbitrary filesystem root.
 */
export function resolveWorkspaceForFileAction(
  localWorkspace: string,
  managedRoot: string,
  context: unknown,
): string | undefined {
  if (!isWorkspaceFileContext(context)) return undefined;
  try {
    const local = realpathSync(localWorkspace);
    if (!statSync(local).isDirectory()) return undefined;
    if (context.executionEnvironment === "local") return local;

    const repository = repositoryRoot(local);
    if (repository === undefined) return undefined;
    const canonicalManagedRoot = realpathSync(managedRoot);
    if (!statSync(canonicalManagedRoot).isDirectory()) return undefined;
    const repositoryDigest = sha256(repository);
    const sessionDigest = sha256(context.sessionId);
    const repositoryName = basename(repository).toLowerCase()
      .replace(/[^a-z0-9._-]+/gu, "-")
      .replace(/^-+|-+$/gu, "") || "workspace";
    const checkout = join(
      canonicalManagedRoot,
      repositoryDigest.slice(0, 4),
      `${repositoryName.slice(0, MAX_REPOSITORY_LABEL_CHARACTERS)}-${sessionDigest.slice(0, 12)}`,
    );
    const canonicalCheckout = realpathSync(checkout);
    if (!inside(canonicalManagedRoot, canonicalCheckout)) return undefined;
    const workspaceRelative = relative(repository, local);
    if (workspaceRelative === ".." || workspaceRelative.startsWith(`..${sep}`)
      || isAbsolute(workspaceRelative)) return undefined;
    const executionWorkspace = realpathSync(join(canonicalCheckout, workspaceRelative));
    if (!inside(canonicalCheckout, executionWorkspace) && executionWorkspace !== canonicalCheckout) return undefined;
    if (!statSync(executionWorkspace).isDirectory()) return undefined;

    const gitDirectory = linkedGitDirectory(canonicalCheckout);
    const sourceGitDirectory = repositoryGitDirectory(repository);
    if (gitDirectory === undefined || sourceGitDirectory === undefined) return undefined;
    const commonDirectory = commonGitDirectory(sourceGitDirectory);
    if (commonDirectory === undefined || commonGitDirectory(gitDirectory) !== commonDirectory
      || !inside(commonDirectory, gitDirectory)) return undefined;
    if (hasForeignOwner(gitDirectory)) return undefined;
    const payload = readBoundedMetadata(join(gitDirectory, OWNER_FILE), MAX_OWNER_BYTES);
    if (hasForeignOwner(gitDirectory)) return undefined;
    const owner = JSON.parse(payload.toString("utf8")) as unknown;
    if (!isManagedOwner(owner)
      || owner.ownerSessionId !== context.sessionId
      || owner.taskBranch !== "longo/task-" + sessionDigest.slice(0, 12)
      || realpathSync(owner.repositoryRoot) !== repository
      || owner.workspaceRelative !== workspaceRelative.replaceAll(sep, "/")) return undefined;
    return executionWorkspace;
  } catch {
    return undefined;
  }
}

function hasForeignOwner(gitDirectory: string): boolean {
  const directory = opendirSync(gitDirectory);
  try {
    for (let entry = directory.readSync(); entry !== null; entry = directory.readSync()) {
      if (entry.name.endsWith("-session.json") && entry.name !== OWNER_FILE) return true;
    }
    return false;
  } finally {
    directory.closeSync();
  }
}

/**
 * Resolves a Renderer-supplied workspace-relative path for a non-mutating OS
 * reveal action. The Desktop Host revalidates every segment; Renderer or App
 * Protocol provenance is never treated as filesystem authority.
 */
export function resolveWorkspaceEntryForReveal(
  workspace: string,
  requestedPath: unknown,
): string | undefined {
  if (typeof requestedPath !== "string"
      || requestedPath.length === 0
      || Buffer.byteLength(requestedPath, "utf8") > MAX_WORKSPACE_PATH_BYTES
      || /[\u0000-\u001f\u007f]/u.test(requestedPath)
      || isAbsolute(requestedPath)
      || win32.isAbsolute(requestedPath)
      || /^[a-zA-Z]:/u.test(requestedPath)) {
    return undefined;
  }

  const portablePath = process.platform === "win32"
    ? requestedPath.replaceAll("\\", "/")
    : requestedPath;
  if (process.platform !== "win32" && portablePath.includes("\\")) return undefined;
  const segments = portablePath.split("/");
  if (segments.some((segment) => segment.length === 0
      || segment === "." || segment === "..")) return undefined;

  try {
    const canonicalWorkspace = realpathSync(workspace);
    if (!statSync(canonicalWorkspace).isDirectory()) return undefined;
    let candidate = canonicalWorkspace;
    for (const segment of segments) {
      candidate = join(candidate, segment);
      if (lstatSync(candidate).isSymbolicLink()) return undefined;
    }
    const canonicalCandidate = realpathSync(candidate);
    const fromWorkspace = relative(canonicalWorkspace, canonicalCandidate);
    if (fromWorkspace === ""
        || fromWorkspace === ".."
        || fromWorkspace.startsWith(`..${sep}`)
        || isAbsolute(fromWorkspace)) return undefined;
    const facts = statSync(canonicalCandidate);
    return facts.isFile() || facts.isDirectory() ? canonicalCandidate : undefined;
  } catch {
    return undefined;
  }
}

export type WorkspaceEntryOpenOutcome = "opened" | "invalid" | "failed";

/**
 * Revalidate a Renderer-issued relative path immediately before handing it to
 * the OS. Electron's empty error string is the only successful settlement.
 */
export async function openWorkspaceEntry(
  workspace: string,
  requestedPath: unknown,
  openPath: (canonicalPath: string) => Promise<string>,
): Promise<WorkspaceEntryOpenOutcome> {
  const entry = resolveWorkspaceEntryForReveal(workspace, requestedPath);
  if (entry === undefined) return "invalid";
  try {
    return (await openPath(entry)).length === 0 ? "opened" : "failed";
  } catch {
    return "failed";
  }
}

function isWorkspaceFileContext(value: unknown): value is WorkspaceFileContext {
  if (typeof value !== "object" || value === null) return false;
  const candidate = value as Partial<WorkspaceFileContext>;
  return typeof candidate.sessionId === "string"
    && SESSION_ID.test(candidate.sessionId)
    && (candidate.executionEnvironment === "local" || candidate.executionEnvironment === "worktree");
}

function repositoryRoot(workspace: string): string | undefined {
  let candidate = workspace;
  while (true) {
    try {
      const marker = join(candidate, ".git");
      const facts = lstatSync(marker);
      if (!facts.isSymbolicLink() && (facts.isDirectory() || facts.isFile())) return realpathSync(candidate);
    } catch {
      // Continue toward the filesystem root.
    }
    const parent = dirname(candidate);
    if (parent === candidate) return undefined;
    candidate = parent;
  }
}

function linkedGitDirectory(checkout: string): string | undefined {
  const marker = join(checkout, ".git");
  const facts = lstatSync(marker);
  if (facts.isSymbolicLink() || !facts.isFile()) return undefined;
  const value = readBoundedMetadata(marker, MAX_GIT_POINTER_BYTES).toString("utf8");
  const match = /^gitdir: ([^\r\n]+)\r?\n?$/u.exec(value);
  if (match?.[1] === undefined || !isAbsolute(match[1])) return undefined;
  const directory = realpathSync(match[1]);
  return statSync(directory).isDirectory() ? directory : undefined;
}

function repositoryGitDirectory(repository: string): string | undefined {
  const marker = join(repository, ".git");
  const facts = lstatSync(marker);
  if (facts.isSymbolicLink()) return undefined;
  if (facts.isDirectory()) return realpathSync(marker);
  if (!facts.isFile()) return undefined;
  const value = readBoundedMetadata(marker, MAX_GIT_POINTER_BYTES).toString("utf8");
  const match = /^gitdir: ([^\r\n]+)\r?\n?$/u.exec(value);
  if (match?.[1] === undefined) return undefined;
  const selected = isAbsolute(match[1]) ? match[1] : join(repository, match[1]);
  const directory = realpathSync(selected);
  return statSync(directory).isDirectory() ? directory : undefined;
}

/** A linked checkout owns private Git state but shares its repository's commondir. */
function commonGitDirectory(gitDirectory: string): string | undefined {
  const marker = join(gitDirectory, "commondir");
  let facts;
  try {
    facts = lstatSync(marker);
  } catch (cause) {
    if ((cause as NodeJS.ErrnoException).code === "ENOENT") return gitDirectory;
    throw cause;
  }
  if (facts.isSymbolicLink() || !facts.isFile()
    || facts.size < 1 || facts.size > MAX_WORKSPACE_PATH_BYTES) return undefined;
  const match = /^([^\r\n\0]+)\r?\n?$/u.exec(
    readBoundedMetadata(marker, MAX_WORKSPACE_PATH_BYTES).toString("utf8"),
  );
  if (match?.[1] === undefined) return undefined;
  // Git resolves this metadata relative to $GIT_DIR, not the working tree.
  const selected = isAbsolute(match[1]) ? match[1] : join(gitDirectory, match[1]);
  const directory = realpathSync(selected);
  return statSync(directory).isDirectory() ? directory : undefined;
}

/**
 * Reads one small metadata record through the checked descriptor. The pathname
 * checks do not change ancestor policy; the descriptor bounds actual I/O even
 * if the regular file grows after its size was observed.
 */
function readBoundedMetadata(path: string, maximumBytes: number): Buffer {
  const before = lstatSync(path, { bigint: true });
  if (!before.isFile() || before.size > BigInt(maximumBytes)) {
    throw new Error("Workspace metadata must be a bounded regular file");
  }
  const unixFlags = process.platform === "win32" ? 0
    : (typeof constants.O_NOFOLLOW === "number" ? constants.O_NOFOLLOW : 0)
      | (typeof constants.O_NONBLOCK === "number" ? constants.O_NONBLOCK : 0);
  const descriptor = openSync(path, constants.O_RDONLY | unixFlags);
  try {
    const opened = fstatSync(descriptor, { bigint: true });
    const named = lstatSync(path, { bigint: true });
    if (!opened.isFile() || !named.isFile()
      || opened.dev !== before.dev || opened.ino !== before.ino
      || opened.dev !== named.dev || opened.ino !== named.ino
      || opened.size > BigInt(maximumBytes)) {
      throw new Error("Workspace metadata changed while opening");
    }
    const buffer = Buffer.alloc(maximumBytes + 1);
    let size = 0;
    while (true) {
      const count = readSync(descriptor, buffer, size, buffer.byteLength - size, null);
      if (count === 0) return buffer.subarray(0, size);
      size += count;
      if (size > maximumBytes) throw new Error("Workspace metadata exceeds its byte budget");
    }
  } finally {
    closeSync(descriptor);
  }
}

function isManagedOwner(value: unknown): value is {
  readonly version: 2;
  readonly ownerSessionId: string;
  readonly repositoryRoot: string;
  readonly workspaceRelative: string;
  readonly baseBranch: string;
  readonly baseCommit: string;
  readonly sourceDirty: boolean;
  readonly taskBranch: string;
} {
  if (typeof value !== "object" || value === null) return false;
  const owner = value as Record<string, unknown>;
  return Object.keys(owner).length === 8
    && owner.version === 2
    && typeof owner.ownerSessionId === "string"
    && typeof owner.repositoryRoot === "string"
    && typeof owner.workspaceRelative === "string"
    && typeof owner.baseBranch === "string"
    && typeof owner.baseCommit === "string"
    && typeof owner.sourceDirty === "boolean"
    && typeof owner.taskBranch === "string";
}

function inside(parent: string, candidate: string): boolean {
  const path = relative(parent, candidate);
  return path.length > 0 && path !== ".." && !path.startsWith(`..${sep}`) && !isAbsolute(path);
}

function sha256(value: string): string {
  return createHash("sha256").update(value, "utf8").digest("hex");
}
