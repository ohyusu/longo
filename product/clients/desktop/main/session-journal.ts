import { createHash } from "node:crypto";
import { join } from "node:path";
import { readBoundedStateFileSync, writePrivateStateFileSync } from "./bounded-state-file.js";

/** Only opaque launch hints and journals are retained. Neither is evidence of admission. */
export function sessionJournal(profile: string, workspace: string, key: unknown, value?: unknown): string | null {
  if (typeof key !== "string"
    || !/^compileflow\.original-session-(?:intents|deliveries|selection)\.v1\.[A-Za-z0-9._~-]{1,256}$/u.test(key)) {
    throw new Error("Invalid Session journal");
  }
  // The original parent scope is issued for the authenticated owner and execution domain.
  // The loopback port and the ephemeral Chromium partition are deliberately not part of it.
  const name = createHash("sha256").update(JSON.stringify([workspace, key])).digest("hex");
  const file = join(profile, "session-journals", name + ".json");
  const limit = key.startsWith("compileflow.original-session-selection.") ? 1024 : 4_194_304;
  if (value !== undefined) {
    if (typeof value !== "string" || Buffer.byteLength(value) > limit) throw new Error("Invalid journal size");
    writePrivateStateFileSync(file, value);
    return null;
  }
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(readBoundedStateFileSync(file, limit));
  } catch (cause) {
    if ((cause as NodeJS.ErrnoException).code === "ENOENT") return null;
    throw cause;
  }
}
