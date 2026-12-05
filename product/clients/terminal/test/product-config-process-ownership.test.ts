import { expect, test } from "bun:test";
import { chmod, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  JavaProductConfigurationStore,
  MacOsKeychainCredentialStore,
} from "../src/product-config.js";

interface Fixture {
  readonly root: string;
  readonly command: string;
  readonly pidFile: string;
}

const configured = {
  schemaVersion: 1,
  provider: "deepseek",
  model: "fixture-model",
  deepseekReasoningEffort: "auto",
} as const;

test("configuration output overflow reaps the owned process before rejection", async () => {
  await rejectsAfterReaping(
    "process.stdout.write('x'.repeat(65_537));",
    (fixture) => configuration(fixture).read(),
    /Process output exceeds its safe bound/,
  );
});

test("configuration invalid UTF-8 reaps the owned process before rejection", async () => {
  await rejectsAfterReaping(
    "process.stdout.write(Buffer.from([0xc3, 0x28]));",
    (fixture) => configuration(fixture).read(),
    /Invalid byte sequence|encoded|encoding|utf-?8/i,
  );
});

test("Keychain output overflow reaps the substituted process before rejection", async () => {
  if (process.platform !== "darwin") return;
  await rejectsAfterReaping(
    "process.stdout.write('x'.repeat(16_386));",
    (fixture) => new MacOsKeychainCredentialStore("fixture-account", fixture.command).read("deepseek"),
    /Process output exceeds its safe bound/,
  );
});

test("Keychain invalid UTF-8 diagnostics reap the substituted process before rejection", async () => {
  if (process.platform !== "darwin") return;
  await rejectsAfterReaping(
    "process.stderr.write(Buffer.from([0xc3, 0x28]));",
    (fixture) => new MacOsKeychainCredentialStore("fixture-account", fixture.command).read("deepseek"),
    /Invalid byte sequence|encoded|encoding|utf-?8/i,
  );
});

test("configuration success preserves the decoded result and normal process exit", async () => {
  const fixture = await createFixture(
    `process.stdout.write(${JSON.stringify(JSON.stringify(configured))});`,
    false,
  );
  try {
    expect(await configuration(fixture).read()).toEqual(configured);
    expect(alive(await fixturePid(fixture))).toBeFalse();
  } finally {
    await cleanup(fixture);
  }
});

test("configuration deadline kills a direct child that ignores SIGTERM", async () => {
  const fixture = await createFixture(
    "process.on('SIGTERM', () => {}); setInterval(() => {}, 1_000); setTimeout(() => process.exit(91), 20_000);",
    false,
  );
  try {
    const started = performance.now();
    await expect(withTestDeadline(configuration(fixture).read()))
      .rejects.toThrow("Java Product configuration did not complete within 10000ms");
    expect(performance.now() - started).toBeLessThan(13_000);
    expect(alive(await fixturePid(fixture))).toBeFalse();
  } finally {
    await cleanup(fixture);
  }
}, 15_000);

test.skipIf(process.platform === "win32")(
  "configuration deadline reaps inherited pipes after their original child exits",
  async () => {
    const fixture = await createFixture(
      "const source = \"import { writeFileSync } from 'node:fs'; \""
        + " + 'writeFileSync(' + JSON.stringify(import.meta.path + '.descendant.pid') + ', String(process.pid)); '"
        + " + \"process.on('SIGTERM', () => {}); setInterval(() => {}, 1_000); setTimeout(() => process.exit(91), 20_000);\";\n"
        + "const descendant = Bun.spawn([process.execPath, '-e', source], { stdin: 'ignore', stdout: 'inherit', stderr: 'inherit' });\n"
        + "descendant.unref(); setTimeout(() => process.exit(0), 100);",
      false,
    );
    try {
      const started = performance.now();
      await expect(withTestDeadline(configuration(fixture).read()))
        .rejects.toThrow("Java Product configuration did not complete within 10000ms");
      expect(performance.now() - started).toBeLessThan(13_000);
      expect(alive(await fixturePid(fixture))).toBeFalse();
      expect(alive(await fixturePid({
        ...fixture,
        pidFile: fixture.command + ".descendant.pid",
      }))).toBeFalse();
    } finally {
      await cleanup(fixture);
    }
  },
  15_000,
);

test("configuration preserves a completed nonzero rejection", async () => {
  const fixture = await createFixture(
    "process.stderr.write('configuration-fixture-rejected'); process.exitCode = 7;",
    false,
  );
  try {
    await expect(configuration(fixture).read())
      .rejects.toThrow("configuration-fixture-rejected");
    expect(alive(await fixturePid(fixture))).toBeFalse();
  } finally {
    await cleanup(fixture);
  }
});

test("an absent substituted Keychain credential preserves its normal exit contract", async () => {
  if (process.platform !== "darwin") return;
  const fixture = await createFixture("process.exit(44);", false);
  try {
    expect(await new MacOsKeychainCredentialStore("fixture-account", fixture.command).read("deepseek"))
      .toBeUndefined();
    expect(alive(await fixturePid(fixture))).toBeFalse();
  } finally {
    await cleanup(fixture);
  }
});

async function withTestDeadline<T>(operation: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      operation,
      new Promise<never>((_resolve, reject) => {
        timer = setTimeout(() => reject(
          new Error("Configuration fixture exceeded its independent hard deadline"),
        ), 13_000);
      }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

function configuration(fixture: Fixture): JavaProductConfigurationStore {
  return new JavaProductConfigurationStore({
    environment: {},
    launch: { command: fixture.command, args: [] },
  });
}

async function rejectsAfterReaping(
  output: string,
  operation: (fixture: Fixture) => Promise<unknown>,
  expectedFailure: RegExp,
): Promise<void> {
  const fixture = await createFixture(output, true);
  try {
    let failure: unknown;
    try {
      await operation(fixture);
    } catch (cause) {
      failure = cause;
    }
    expect(failure).toBeInstanceOf(Error);
    expect((failure as Error).message).toMatch(expectedFailure);
    // The public rejection is the handoff boundary: the caller has not yet
    // performed any cleanup and the fake producer deliberately stays alive.
    expect(alive(await fixturePid(fixture))).toBeFalse();
  } finally {
    await cleanup(fixture);
  }
}

async function createFixture(output: string, keepAlive: boolean): Promise<Fixture> {
  const root = await mkdtemp(join(tmpdir(), "longo-terminal-process-owner-"));
  const command = join(root, "substituted-process");
  const pidFile = join(root, "pid");
  const body = `#!${process.execPath}
import { writeFileSync } from "node:fs";
writeFileSync(${JSON.stringify(pidFile)}, String(process.pid));
${keepAlive ? "setInterval(() => {}, 1_000); setTimeout(() => process.exit(91), 5_000);" : ""}
${output}
`;
  await writeFile(command, body, { mode: 0o700 });
  await chmod(command, 0o700);
  return { root, command, pidFile };
}

async function fixturePid(fixture: Fixture): Promise<number> {
  const pid = Number(await readFile(fixture.pidFile, "utf8"));
  if (!Number.isSafeInteger(pid) || pid <= 0) throw new Error("Fixture did not publish its process identity");
  return pid;
}

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (cause) {
    if ((cause as NodeJS.ErrnoException).code === "ESRCH") return false;
    throw cause;
  }
}

async function cleanup(fixture: Fixture): Promise<void> {
  try {
    for (const pidFile of [fixture.pidFile, fixture.command + ".descendant.pid"]) {
      let pid: number;
      try {
        pid = await fixturePid({ ...fixture, pidFile });
      } catch (cause) {
        if ((cause as NodeJS.ErrnoException).code === "ENOENT") continue;
        throw cause;
      }
      if (alive(pid)) process.kill(pid, "SIGKILL");
      for (let attempt = 0; attempt < 50 && alive(pid); attempt++) {
        await new Promise((resolve) => setTimeout(resolve, 10));
      }
      if (alive(pid)) throw new Error("Fixture process did not exit during test cleanup");
    }
  } finally {
    await rm(fixture.root, { recursive: true, force: true });
  }
}
