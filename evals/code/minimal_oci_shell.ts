import { randomUUID } from "node:crypto";
import { access, mkdir, readFile, realpath, rename, stat, unlink, writeFile } from "node:fs/promises";
import { constants } from "node:fs";
import { basename, isAbsolute, join, relative, sep } from "node:path";
import process from "node:process";

const OCI_NAMES = [
  "LONGO_COMMAND_CONTAINER_RUNTIME",
  "LONGO_COMMAND_CONTAINER_IMAGE",
  "LONGO_COMMAND_CONTAINER_PLATFORM",
  "LONGO_COMMAND_CONTAINER_WORKSPACE_PATH",
  "LONGO_ARTIFACT_DIRECTORY",
] as const;
const DIGEST_IMAGE = /^[a-z0-9][a-z0-9._:/-]{0,438}@sha256:[a-f0-9]{64}$/u;
const PLATFORM = /^linux\/[a-z0-9][a-z0-9._-]{0,63}$/u;
const CID = /^[a-f0-9]{64}$/u;
const CONTROL_ENVIRONMENT = new Set([
  "HOME", "PATH", "LANG", "LC_ALL", "TMPDIR", "XDG_RUNTIME_DIR",
  "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG", "DOCKER_CERT_PATH",
  "DOCKER_TLS_VERIFY", "CONTAINER_HOST", "CONTAINER_CONNECTION",
  "CONTAINER_SSHKEY", "SSH_AUTH_SOCK",
]);
const CLEANUP_TIMEOUT_MILLISECONDS = 10_000;

interface ResourceLimits {
  readonly cpus: string;
  readonly memory: string;
  readonly pids: number;
}

function resourceLimits(): ResourceLimits {
  const values = ["CPUS", "MEMORY", "PIDS"].map((name) => process.env[`LONGO_COMMAND_CONTAINER_${name}`]?.trim());
  if (values.every((value) => value === undefined)) return { cpus: "4", memory: "12g", pids: 1024 };
  const [cpus, memory, pidsValue] = values;
  const match = memory?.match(/^([1-9][0-9]{0,11})([kKmMgG]?)$/u);
  const bytes = match === undefined || match === null ? 0 : Number(match[1]) * ({ "": 1, k: 1024, m: 1024 ** 2, g: 1024 ** 3 }[match[2]!.toLowerCase()] ?? 0);
  const pids = Number(pidsValue);
  if (cpus === undefined || !/^[0-9]{1,3}(?:\.[0-9]{1,6})?$/u.test(cpus)
    || Number(cpus) < 0.1 || Number(cpus) > 128 || memory === undefined
    || bytes < 256 * 1024 ** 2 || bytes > 512 * 1024 ** 3
    || pidsValue === undefined || !/^[0-9]+$/u.test(pidsValue) || !Number.isSafeInteger(pids) || pids < 16 || pids > 32768) {
    throw new Error("Minimal OCI resources require bounded CPUS, MEMORY and PIDS together");
  }
  return Object.freeze({ cpus, memory, pids });
}

export interface MinimalShellResult {
  readonly exitCode: number;
  readonly timedOut: boolean;
  readonly stdout: string;
  readonly stderr: string;
  readonly stdoutTruncated: boolean;
  readonly stderrTruncated: boolean;
}

export class MinimalOciShell {
  private constructor(
    private readonly runtime: string,
    private readonly image: string,
    private readonly platform: string,
    private readonly containerWorkspace: "/workspace" | "/testbed",
    private readonly workspace: string,
    private readonly executionHome: string,
    private readonly executionTemporary: string,
    private readonly executionControl: string,
    private readonly user: string,
    private readonly controlEnvironment: Readonly<Record<string, string>>,
    private readonly resources: ResourceLimits,
  ) {}

  static async fromEnvironment(workspacePath: string): Promise<MinimalOciShell | undefined> {
    const configured = OCI_NAMES.map((name) => process.env[name]?.trim() ?? "");
    const resources = resourceLimits();
    if (configured.every((value) => value.length === 0)) {
      if (["CPUS", "MEMORY", "PIDS"].some((name) => process.env[`LONGO_COMMAND_CONTAINER_${name}`] !== undefined)) {
        throw new Error("Minimal OCI resources require a configured OCI command runtime");
      }
      return undefined;
    }
    if (configured.some((value) => value.length === 0)) {
      throw new Error("Minimal OCI shell requires one complete container command configuration");
    }
    const [runtimeInput, image, platform, containerWorkspace, artifactInput] = configured as [string, string, string, string, string];
    if (!isAbsolute(runtimeInput) || !["docker", "docker.exe", "podman", "podman.exe", "podman-remote", "podman-remote.exe"].includes(basename(runtimeInput))) {
      throw new Error("Minimal OCI runtime must be an absolute docker, podman or podman-remote executable");
    }
    const runtime = await realpath(runtimeInput);
    await access(runtime, constants.X_OK);
    if (!DIGEST_IMAGE.test(image)) throw new Error("Minimal OCI image must be digest pinned");
    if (!PLATFORM.test(platform)) throw new Error("Minimal OCI platform must be explicit Linux");
    if (containerWorkspace !== "/workspace" && containerWorkspace !== "/testbed") {
      throw new Error("Minimal OCI workspace path must be /workspace or /testbed");
    }
    const workspace = await realpath(workspacePath);
    const artifactDirectory = await realpath(artifactInput);
    requireOutside(workspace, artifactDirectory, "artifact directory");
    const executionHome = await realpath(join(artifactDirectory, "execution-home"));
    const executionTemporary = join(artifactDirectory, "execution-tmp");
    const executionControl = join(artifactDirectory, "execution-control");
    await mkdir(executionTemporary, { recursive: true, mode: 0o700 });
    await mkdir(executionControl, { recursive: true, mode: 0o700 });
    for (const [name, path] of [["workspace", workspace], ["execution home", executionHome], ["execution temporary", executionTemporary], ["execution control", executionControl]] as const) {
      requireRepresentable(path, name);
    }
    requireOutside(workspace, executionHome, "execution home");
    requireOutside(workspace, executionTemporary, "execution temporary");
    requireOutside(workspace, executionControl, "execution control");
    const identities = await Promise.all([workspace, executionHome, executionTemporary].map(async (path) => {
      const value = await stat(path);
      return `${value.uid}:${value.gid}`;
    }));
    if (new Set(identities).size !== 1) throw new Error("Minimal OCI writable mounts must share uid/gid");
    const environment: Record<string, string> = {};
    for (const [name, value] of Object.entries(process.env)) {
      if (value !== undefined && CONTROL_ENVIRONMENT.has(name)) environment[name] = value;
    }
    return new MinimalOciShell(
      runtime, image, platform, containerWorkspace, workspace, executionHome,
      executionTemporary, executionControl, identities[0]!, Object.freeze(environment), resources,
    );
  }

  async run(command: string, timeoutMilliseconds: number, captureBytes: number): Promise<MinimalShellResult> {
    const occurrence = randomUUID().replaceAll("-", "");
    const name = `compileflow-baseline-${occurrence}`;
    const cidFile = join(this.executionControl, `container-${occurrence}.cid`);
    const environmentFile = join(this.executionControl, `container-environment-${occurrence}.list`);
    await writeFile(environmentFile, [
      "HOME=/home/longo",
      "TMPDIR=/tmp/compileflow",
      "GRADLE_USER_HOME=/home/longo/.gradle",
      "MAVEN_OPTS=-Duser.home=/home/longo",
      "XDG_CONFIG_HOME=/home/longo/.config",
      "XDG_CACHE_HOME=/home/longo/.cache",
      "NO_COLOR=1",
      "TERM=dumb",
      "GIT_OPTIONAL_LOCKS=0",
      "GIT_TERMINAL_PROMPT=0",
      "",
    ].join("\n"), { encoding: "utf8", mode: 0o600, flag: "wx" });
    const resourceArguments = [`--pids-limit=${this.resources.pids}`, `--memory=${this.resources.memory}`, `--cpus=${this.resources.cpus}`];
    const argv = [
      this.runtime, "run", `--name=${name}`, `--cidfile=${cidFile}`,
      "--label=io.github.ohyusu.longo.boundary=command", "--hostname=longo",
      `--platform=${this.platform}`, "--pull=never", "--network=none", "--read-only",
      "--cap-drop=ALL", "--security-opt=no-new-privileges", ...resourceArguments, `--user=${this.user}`, "--init",
      "--mount", bindMount(this.workspace, this.containerWorkspace),
      "--mount", bindMount(this.executionHome, "/home/longo"),
      "--mount", bindMount(this.executionTemporary, "/tmp/compileflow"),
      `--workdir=${this.containerWorkspace}`, `--env-file=${environmentFile}`,
      "--entrypoint=/bin/sh", this.image, "-lc", command,
    ];
    let timeout: ReturnType<typeof setTimeout> | undefined;
    try {
      const child = Bun.spawn(argv, {
        cwd: this.workspace,
        env: this.controlEnvironment,
        stdin: "ignore",
        stdout: "pipe",
        stderr: "pipe",
      });
      let timedOut = false;
      timeout = setTimeout(() => {
        timedOut = true;
        child.kill("SIGKILL");
      }, timeoutMilliseconds);
      let completed = false;
      let cid = "";
      let result: MinimalShellResult;
      try {
        const [exitCode, stdout, stderr] = await Promise.all([
          child.exited,
          readBounded(child.stdout, captureBytes),
          readBounded(child.stderr, captureBytes),
        ]);
        completed = true;
        result = {
          exitCode, timedOut, stdout: stdout.text, stderr: stderr.text,
          stdoutTruncated: stdout.truncated, stderrTruncated: stderr.truncated,
        };
      } finally {
        clearTimeout(timeout);
        if (!completed) {
          try { child.kill("SIGKILL"); } catch { /* Removal still has to settle. */ }
        }
        cid = (await readFile(cidFile, "utf8").catch(() => "")).trim();
        const cleanup = Bun.spawn([
          this.runtime, "rm", "--force", "--volumes", CID.test(cid) ? cid : name,
        ], {
          cwd: this.workspace,
          env: this.controlEnvironment,
          stdin: "ignore",
          stdout: "ignore",
          stderr: "ignore",
        });
        let cleanupTimedOut = false;
        const cleanupTimeout = setTimeout(() => {
          cleanupTimedOut = true;
          cleanup.kill("SIGKILL");
        }, CLEANUP_TIMEOUT_MILLISECONDS);
        try {
          const cleanupExit = await cleanup.exited;
          if (cleanupTimedOut || cleanupExit !== 0) {
            throw new Error("Minimal OCI container removal was not confirmed");
          }
        } finally {
          clearTimeout(cleanupTimeout);
        }
      }
      if (!CID.test(cid)) throw new Error("Minimal OCI container creation was not confirmed");
      const pendingReceipt = join(this.executionControl, `resource-receipt-${occurrence}.tmp`);
      try {
        await writeFile(pendingReceipt, JSON.stringify({ schemaVersion: 1, containerId: cid,
          resources: this.resources, ociArguments: resourceArguments }), { encoding: "utf8", mode: 0o600, flag: "wx" });
        await rename(pendingReceipt, join(this.executionControl, "oci-resource-profile.json"));
      } finally {
        await unlink(pendingReceipt).catch(() => undefined);
      }
      return result;
    } finally {
      if (timeout !== undefined) clearTimeout(timeout);
      await Promise.all([unlink(environmentFile).catch(() => undefined), unlink(cidFile).catch(() => undefined)]);
    }
  }
}

async function readBounded(
  stream: ReadableStream<Uint8Array>,
  maximumBytes: number,
): Promise<{ readonly text: string; readonly truncated: boolean }> {
  const reader = stream.getReader();
  const chunks: Uint8Array[] = [];
  let retained = 0;
  let total = 0;
  try {
    for (;;) {
      const item = await reader.read();
      if (item.done) break;
      total += item.value.byteLength;
      if (retained < maximumBytes) {
        const value = item.value.subarray(0, maximumBytes - retained);
        chunks.push(value);
        retained += value.byteLength;
      }
    }
  } finally {
    reader.releaseLock();
  }
  const bytes = new Uint8Array(retained);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return {
    text: new TextDecoder("utf-8").decode(bytes),
    truncated: total > maximumBytes,
  };
}

function bindMount(source: string, target: string): string {
  return `type=bind,source=${source},target=${target},rw`;
}

function requireRepresentable(path: string, name: string): void {
  if (/[,\0\r\n]/u.test(path)) throw new Error(`Minimal OCI ${name} path is not representable`);
}

function requireOutside(workspace: string, candidate: string, name: string): void {
  const value = relative(workspace, candidate);
  if (value === "" || (value !== ".." && !value.startsWith(`..${sep}`) && !isAbsolute(value))) {
    throw new Error(`Minimal OCI ${name} must remain outside the workspace`);
  }
}
