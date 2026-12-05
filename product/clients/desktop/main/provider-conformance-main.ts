import { app, safeStorage } from "electron";
import { closeSync, constants, fstatSync, lstatSync, openSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import {
  decodeCompatibleResponsesConfiguration,
  ProviderConformanceError,
  runCompatibleResponsesConformance,
} from "./provider-conformance.js";
import {
  DesktopCredentialStoreTimeoutError,
  SecureDesktopCredentialStore,
} from "./secure-credential-store.js";

const PRODUCT_NAME = "Longo Code";
const MAX_CONFIGURATION_BYTES = 65_536;

interface FailureResult {
  readonly schemaVersion: 1;
  readonly passed: false;
  readonly phase: "configuration" | "credential" | "request" | "response";
  readonly code: string;
  readonly diagnostic: string;
  readonly providerRequests: 0 | 1;
}

app.setName(PRODUCT_NAME);

void main();

async function main(): Promise<void> {
  let phase: FailureResult["phase"] = "configuration";
  let providerRequests: FailureResult["providerRequests"] = 0;
  try {
    // Do not use top-level await here. Electron finishes evaluating its main
    // module before it can emit ready, so awaiting ready during module
    // evaluation creates a lifecycle deadlock.
    await withDeadline(
      app.whenReady(),
      10_000,
      () => new ProviderConformanceError(
        "configuration",
        "ELECTRON_READY_TIMEOUT",
        "Electron did not reach the ready state within 10000ms",
      ),
    );
    const configuration = decodeCompatibleResponsesConfiguration(readBoundedRegularFile(
      join(homedir(), ".config", "longo", "config.json"),
    ));
    phase = "credential";
    const credentials = new SecureDesktopCredentialStore(
      join(app.getPath("userData"), "credentials-openai-compatible-v1.json"),
      safeStorage,
      process.platform,
    );
    const apiKey = await credentials.read("openai-compatible");
    if (apiKey === undefined) throw new Error("Configured OpenAI-compatible credential is missing");
    phase = "request";
    providerRequests = 1;
    const result = await runCompatibleResponsesConformance(configuration, apiKey, {
      promptCacheKey: "longo-provider-conformance-v1",
    });
    writeResultAndExit(result, result.passed ? 0 : 2);
  } catch (cause) {
    const conformance = cause instanceof ProviderConformanceError ? cause : undefined;
    const failure: FailureResult = Object.freeze({
      schemaVersion: 1,
      passed: false,
      phase: conformance?.phase ?? phase,
      code: conformance?.code
        ?? (cause instanceof DesktopCredentialStoreTimeoutError ? "CREDENTIAL_TIMEOUT" : "UNEXPECTED_FAILURE"),
      // Only typed conformance errors contain application-owned public diagnostics.
      diagnostic: conformance?.message ?? `Conformance ${phase} failed`,
      providerRequests,
    });
    writeResultAndExit(failure, 1);
  }
}

function readBoundedRegularFile(file: string): string {
  const link = lstatSync(file);
  if (!link.isFile() || link.isSymbolicLink() || link.size <= 0 || link.size > MAX_CONFIGURATION_BYTES) {
    throw new Error("Product configuration is not a bounded regular file");
  }
  const noFollow = "O_NOFOLLOW" in constants ? constants.O_NOFOLLOW : 0;
  const descriptor = openSync(file, constants.O_RDONLY | noFollow);
  try {
    const opened = fstatSync(descriptor);
    if (!opened.isFile() || opened.size <= 0 || opened.size > MAX_CONFIGURATION_BYTES) {
      throw new Error("Product configuration changed while opening");
    }
    return readFileSync(descriptor, "utf8");
  } finally {
    closeSync(descriptor);
  }
}

function writeResultAndExit(value: unknown, exitCode: number): void {
  process.stdout.write(`${JSON.stringify(value)}\n`, () => app.exit(exitCode));
}

function withDeadline<T>(operation: Promise<T>, milliseconds: number, failure: () => Error): Promise<T> {
  return new Promise<T>((resolvePromise, rejectPromise) => {
    const timeout = setTimeout(() => rejectPromise(failure()), milliseconds);
    operation.then(
      (value) => {
        clearTimeout(timeout);
        resolvePromise(value);
      },
      (cause: unknown) => {
        clearTimeout(timeout);
        rejectPromise(cause);
      },
    );
  });
}
