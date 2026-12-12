import { afterEach, beforeEach, expect, spyOn, test } from "bun:test";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { MinimalOciShell } from "./minimal_oci_shell";

const environmentNames = [
  "LONGO_COMMAND_CONTAINER_RUNTIME",
  "LONGO_COMMAND_CONTAINER_IMAGE",
  "LONGO_COMMAND_CONTAINER_PLATFORM",
  "LONGO_COMMAND_CONTAINER_WORKSPACE_PATH",
  "LONGO_ARTIFACT_DIRECTORY",
  "LONGO_COMMAND_CONTAINER_CPUS",
  "LONGO_COMMAND_CONTAINER_MEMORY",
  "LONGO_COMMAND_CONTAINER_PIDS",
];
let root: string;
let saved: Array<string | undefined>;
let spawn: ReturnType<typeof spyOn> | undefined;

beforeEach(() => {
  root = realpathSync(mkdtempSync(join(tmpdir(), "longo-oci-cleanup-test-")));
  mkdirSync(join(root, "workspace"));
  mkdirSync(join(root, "artifacts", "execution-home"), { recursive: true });
  const runtime = join(root, "podman");
  writeFileSync(runtime, "#!/bin/sh\nexit 99\n", { mode: 0o700 });
  saved = environmentNames.map((name) => process.env[name]);
  for (const name of environmentNames) delete process.env[name];
  process.env.LONGO_COMMAND_CONTAINER_RUNTIME = runtime;
  process.env.LONGO_COMMAND_CONTAINER_IMAGE = "example@sha256:" + "a".repeat(64);
  process.env.LONGO_COMMAND_CONTAINER_PLATFORM = "linux/amd64";
  process.env.LONGO_COMMAND_CONTAINER_WORKSPACE_PATH = "/testbed";
  process.env.LONGO_ARTIFACT_DIRECTORY = join(root, "artifacts");
});

afterEach(() => {
  spawn?.mockRestore();
  spawn = undefined;
  environmentNames.forEach((name, index) => {
    if (saved[index] === undefined) delete process.env[name];
    else process.env[name] = saved[index];
  });
  rmSync(root, { recursive: true, force: true });
});

test("accepts the same explicit podman-remote paths as the evaluator", async () => {
  for (const name of ["podman-remote", "podman-remote.exe"]) {
    const path = join(root, name);
    writeFileSync(path, "#!/bin/sh\nexit 99\n", { mode: 0o700 });
    process.env.LONGO_COMMAND_CONTAINER_RUNTIME = path;
    expect(await MinimalOciShell.fromEnvironment(join(root, "workspace"))).toBeDefined();
  }
});

function stream(failure?: Error): ReadableStream<Uint8Array> {
  return new ReadableStream({
    start(controller) {
      if (failure !== undefined) controller.error(failure);
      else controller.close();
    },
  });
}

function runtime(failure?: Error, cleanupExit = 0): string[][] {
  const calls: string[][] = [];
  spawn = spyOn(Bun, "spawn").mockImplementation(((argv: string[]) => {
    calls.push([...argv]);
    if (argv[1] === "run") {
      writeFileSync(argv.find((value) => value.startsWith("--cidfile="))!.slice("--cidfile=".length), "b".repeat(64));
    }
    return {
      stdout: stream(argv[1] === "run" ? failure : undefined),
      stderr: stream(), exited: Promise.resolve(argv[1] === "rm" ? cleanupExit : 0),
      kill() {},
    };
  }) as typeof Bun.spawn);
  return calls;
}

test("a stream failure still removes the exact owned container", async () => {
  const calls = runtime(new Error("fixture stream failure"));
  const shell = await MinimalOciShell.fromEnvironment(join(root, "workspace"));
  await expect(shell!.run("true", 1000, 1024)).rejects.toThrow("fixture stream failure");
  expect(calls.filter((argv) => argv[1] === "rm")).toEqual([
    [process.env.LONGO_COMMAND_CONTAINER_RUNTIME!, "rm", "--force", "--volumes", "b".repeat(64)],
  ]);
  expect(existsSync(join(root, "artifacts", "execution-control", "oci-resource-profile.json"))).toBe(false);
});

test("a successful command publishes resources only after confirmed removal", async () => {
  const calls = runtime();
  const shell = await MinimalOciShell.fromEnvironment(join(root, "workspace"));
  expect((await shell!.run("true", 1000, 1024)).exitCode).toBe(0);
  expect(calls.map((argv) => argv[1])).toEqual(["run", "rm"]);
  const receipt = JSON.parse(readFileSync(join(root, "artifacts", "execution-control", "oci-resource-profile.json"), "utf8"));
  expect(receipt.containerId).toBe("b".repeat(64));
});

test("failed removal cannot publish a completed resource receipt", async () => {
  runtime(undefined, 1);
  const shell = await MinimalOciShell.fromEnvironment(join(root, "workspace"));
  await expect(shell!.run("true", 1000, 1024)).rejects.toThrow("removal was not confirmed");
  expect(existsSync(join(root, "artifacts", "execution-control", "oci-resource-profile.json"))).toBe(false);
});
