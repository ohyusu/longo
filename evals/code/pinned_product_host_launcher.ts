#!/usr/bin/env bun

import { spawn } from "node:child_process";
import process from "node:process";
import {
  pinnedProductHostCommand,
  readPinnedProductHostManifest,
  verifyPinnedProductHostManifest,
} from "./pinned_product_host.js";

const argv = process.argv.slice(2);
if (argv.length !== 2 || argv[0] !== "--manifest" || argv[1] === undefined) {
  throw new Error("Usage: pinned-product-host --manifest <absolute-manifest.json>");
}
const manifest = await readPinnedProductHostManifest(argv[1]);
await verifyPinnedProductHostManifest(manifest);
const [command, ...arguments_] = pinnedProductHostCommand(manifest);
if (command === undefined) throw new Error("Pinned Product Host command is empty");

const child = spawn(command, arguments_, {
  cwd: process.cwd(),
  env: process.env,
  stdio: "inherit",
});
for (const signal of ["SIGINT", "SIGTERM"] as const) {
  process.on(signal, () => child.kill(signal));
}
child.on("error", (cause) => {
  process.stderr.write(`pinned-product-host: ${boundedDiagnostic(cause)}\n`);
  process.exitCode = 1;
});
child.on("exit", (code, signal) => {
  process.exitCode = signal === null ? (code ?? 1) : 1;
});

function boundedDiagnostic(cause: unknown): string {
  const text = cause instanceof Error ? cause.message : String(cause);
  return text.replace(/[\r\n\0]+/gu, " ").slice(0, 512);
}
