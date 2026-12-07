import { readdir, realpath } from "node:fs/promises";
import { join } from "node:path";
import { withBuildFile } from "../../../../scripts/read-build-file.js";

/** Check every regular file left by the smoke run, including large logs and browser caches. */
export async function assertCredentialAbsent(root: string, credential: string, outputs: readonly string[]): Promise<void> {
  if (!credential) throw new Error("Desktop smoke credential must be nonempty");
  if (outputs.some(output => output.includes(credential))) {
    throw new Error("Provider credential leaked into Desktop process output");
  }
  const needle = Buffer.from(credential, "utf8");
  const pending = [await realpath(root)];
  while (pending.length > 0) {
    const directory = pending.pop()!;
    for (const entry of await readdir(directory, { withFileTypes: true })) {
      const path = join(directory, entry.name);
      if (entry.isSymbolicLink()) throw new Error("Desktop smoke state must not contain symbolic links: " + path);
      if (entry.isDirectory()) pending.push(path);
      if (!entry.isFile()) continue;
      await withBuildFile(path, async file => {
        let tail = Buffer.alloc(0);
        for await (const chunk of file.createReadStream({ autoClose: false })) {
          const bytes = Buffer.concat([tail, chunk]);
          if (bytes.includes(needle)) throw new Error("Provider credential leaked into Desktop product state: " + path);
          tail = bytes.subarray(Math.max(0, bytes.length - needle.length + 1));
        }
      });
    }
  }
}
