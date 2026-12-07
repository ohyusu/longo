import { app, safeStorage } from "electron";
import { homedir } from "node:os";
import { join } from "node:path";
import { readBoundedStateFileSync } from "./bounded-state-file.js";
import { credentialFileName } from "./product-credential-scope.js";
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
    const bytes = readBoundedStateFileSync(join(homedir(), ".config", "longo", "config.json"), MAX_CONFIGURATION_BYTES);
    if (bytes.length === 0) throw new Error("Product configuration is empty");
    const configuration = decodeCompatibleResponsesConfiguration(bytes.toString("utf8"));
    phase = "credential";
    const credentials = new SecureDesktopCredentialStore(
      join(app.getPath("userData"), credentialFileName(configuration.provider, configuration.baseUrl, false)),
      safeStorage,
      process.platform,
    );
    const apiKey = await credentials.read(configuration.provider);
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
