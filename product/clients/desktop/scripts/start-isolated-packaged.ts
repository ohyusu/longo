import { spawn } from "node:child_process";
import { access, mkdir } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { createIsolatedTestWorkspace } from "./isolated-test-workspace.js";
import { packagedLayout } from "./packaged-layout.js";

if (process.platform !== "darwin") {
  throw new Error("The local packaged dogfood launcher currently targets macOS");
}

const packageDirectory = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const executable = packagedLayout(packageDirectory).electronExecutable;
await access(executable);
const isolated = await createIsolatedTestWorkspace("packaged-dogfood");
const userData = join(homedir(), "Library/Application Support/Longo Code Dogfood");
const productState = join(isolated.root, "product-state");
await mkdir(userData, { recursive: true, mode: 0o700 });
await mkdir(productState, { recursive: true, mode: 0o700 });
process.stdout.write(`Longo Code isolated workspace: ${isolated.workspace}\n`);
process.stdout.write(`Longo Code isolated user data: ${userData}\n`);

const child = spawn(executable, [`--user-data-dir=${userData}`], {
  cwd: isolated.workspace,
  env: {
    ...process.env,
    LONGO_WORKSPACE: isolated.workspace,
    LONGO_SESSION_DIRECTORY: join(productState, "sessions"),
    LONGO_PRODUCT_STATE_FILE: join(productState, "ui.json"),
  },
  shell: false,
  stdio: "inherit",
});

const forwardSignal = (signal: NodeJS.Signals) => {
  if (!child.killed) child.kill(signal);
};
process.once("SIGINT", () => forwardSignal("SIGINT"));
process.once("SIGTERM", () => forwardSignal("SIGTERM"));

try {
  const exitCode = await new Promise<number>((resolvePromise, rejectPromise) => {
    child.once("error", rejectPromise);
    child.once("exit", (code, signal) => {
      if (signal !== null) {
        resolvePromise(signal === "SIGTERM" || signal === "SIGINT" ? 0 : 1);
        return;
      }
      resolvePromise(code ?? 1);
    });
  });
  process.exitCode = exitCode;
} finally {
  await isolated.dispose();
}
