import { spawn } from "node:child_process";
import { createRequire } from "node:module";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { createIsolatedTestWorkspace } from "./isolated-test-workspace.js";

const packageDirectory = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const fixture = process.argv[2] ?? "changes-ready";
if (!/^[a-z0-9-]{1,48}$/u.test(fixture)) {
  throw new Error("Fixture must use lowercase letters, digits, and dashes");
}
const origin = process.env.LONGO_DESKTOP_VITE_ORIGIN?.trim()
  || "http://127.0.0.1:4173";
const rendererUrl = `${origin}/?fixture=${encodeURIComponent(fixture)}`;
try {
  const response = await fetch(origin, { signal: AbortSignal.timeout(2_000) });
  if (!response.ok) throw new Error(`HTTP ${String(response.status)}`);
} catch (cause) {
  throw new Error(
    `The shared Vite Renderer is not available at ${origin}. Start product/clients/web first.`,
    { cause },
  );
}

const electronExecutable = createRequire(import.meta.url)("electron") as string;
const isolated = await createIsolatedTestWorkspace(`fixture-${fixture}`);
const child = spawn(electronExecutable, ["."], {
  cwd: packageDirectory,
  env: {
    ...process.env,
    LONGO_WORKSPACE: isolated.workspace,
    LONGO_DESKTOP_RENDERER_URL: rendererUrl,
  },
  shell: false,
  stdio: "inherit",
});
try {
  const exitCode = await new Promise<number>((resolvePromise, rejectPromise) => {
    child.once("error", rejectPromise);
    child.once("exit", (code, signal) => {
      if (signal !== null) {
        rejectPromise(new Error(`Electron fixture exited from ${signal}`));
        return;
      }
      resolvePromise(code ?? 1);
    });
  });
  process.exitCode = exitCode;
} finally {
  await isolated.dispose();
}
