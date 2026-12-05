import { expect, test } from "bun:test";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { TerminalDiagnostics } from "../src/diagnostics.js";
import { resolveProductEnvironment } from "../src/product-config.js";
import { runWeb } from "../src/run-web.js";

const CREDENTIAL_KEYS = [
  "DEEPSEEK_API_KEY",
  "OPENAI_API_KEY",
  "OPENAI_COMPATIBLE_API_KEY",
  "ZHIPU_API_KEY",
  "ANTHROPIC_API_KEY",
] as const;
const ORDINARY_KEY = "LONGO_TEST_ORDINARY_ENV";
const CANARIES = Object.fromEntries(CREDENTIAL_KEYS.map((key) => [key, `fixture-${key}`]));

interface Observation {
  readonly credentials: Readonly<Record<string, string>>;
  readonly ordinary?: string;
  readonly credentialState?: string;
}

test("Web launch preserves the prepared single-provider credential boundary", async () => {
  await withInheritedCanaries(async () => {
    const prepared = await resolveProductEnvironment({
      ...CANARIES,
      LONGO_PROVIDER: "deepseek",
      LONGO_MODEL: "fixture-model",
    }, undefined, undefined);
    const observed = await captureWebEnvironment(prepared);
    expect(observed.credentials.DEEPSEEK_API_KEY).toBe(CANARIES.DEEPSEEK_API_KEY);
    for (const key of CREDENTIAL_KEYS.filter((key) => key !== "DEEPSEEK_API_KEY")) {
      expect(observed.credentials[key]).toBeUndefined();
    }
  });
});

test("Web missing-credential launch clears every inherited provider key", async () => {
  await withInheritedCanaries(async () => {
    const prepared = await resolveProductEnvironment({
      ...CANARIES,
      DEEPSEEK_API_KEY: "",
      LONGO_PROVIDER: "deepseek",
      LONGO_MODEL: "fixture-model",
      LONGO_DESKTOP_LAUNCH: "1",
      LONGO_CREDENTIAL_STATE: "missing-v1",
    }, undefined, undefined);
    const observed = await captureWebEnvironment(prepared);
    expect(observed.credentialState).toBe("missing-v1");
    for (const key of CREDENTIAL_KEYS) expect(observed.credentials[key]).toBeUndefined();
  });
});

test("development Web launch without an explicit environment keeps ordinary parent settings", async () => {
  await withInheritedCanaries(async () => {
    const observed = await captureWebEnvironment(undefined);
    expect(observed.ordinary).toBe("fixture-ordinary");
  });
});

async function withInheritedCanaries(operation: () => Promise<void>): Promise<void> {
  const keys = [...CREDENTIAL_KEYS, ORDINARY_KEY];
  const prior = new Map(keys.map((key) => [key, process.env[key]]));
  try {
    for (const key of CREDENTIAL_KEYS) process.env[key] = CANARIES[key];
    process.env[ORDINARY_KEY] = "fixture-ordinary";
    await operation();
  } finally {
    for (const key of keys) {
      const value = prior.get(key);
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
  }
}

async function captureWebEnvironment(
  environment: Readonly<Record<string, string>> | undefined,
): Promise<Observation> {
  const root = await mkdtemp(join(tmpdir(), "longo-web-launch-env-"));
  const child = join(root, "capture.ts");
  const observed = join(root, "observed.json");
  try {
    await writeFile(child, `import { writeFileSync } from "node:fs";
const keys = ${JSON.stringify(CREDENTIAL_KEYS)};
writeFileSync(${JSON.stringify(observed)}, JSON.stringify({
  credentials: Object.fromEntries(keys.map(key => [key, process.env[key]])),
  ordinary: process.env.${ORDINARY_KEY},
  credentialState: process.env.LONGO_CREDENTIAL_STATE,
}));
`);
    await runWeb({
      runtimeCommand: process.execPath,
      runtimeArgs: [child],
      runtimeCwd: root,
      bundledRuntime: false,
      prompt: "",
      sessionId: "session-fixture",
      continueSession: false,
      resumeSession: false,
      actor: "fixture",
      web: true,
      noOpen: false,
    }, new TerminalDiagnostics(), environment);
    return JSON.parse(await readFile(observed, "utf8")) as Observation;
  } finally {
    await rm(root, { recursive: true, force: true });
  }
}
