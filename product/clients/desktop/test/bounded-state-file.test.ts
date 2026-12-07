import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { mock, test } from "bun:test";
import * as filesystem from "node:fs";
import * as promises from "node:fs/promises";
import { readBoundedStateFile, readBoundedStateFileSync } from "../main/bounded-state-file.js";

test("bounded state readers accept exact byte limits and reject invalid files", async () => {
  const root = mkdtempSync(join(tmpdir(), "longo-state-read-"));
  try {
    const file = join(root, "state.json");
    const limit = 16;
    const payload = Buffer.alloc(limit, 0x61);
    writeFileSync(file, payload);
    assert.deepEqual(readBoundedStateFileSync(file, limit), payload);
    assert.deepEqual(await readBoundedStateFile(file, limit), payload);
    writeFileSync(file, Buffer.alloc(limit + 1));
    assert.throws(() => readBoundedStateFileSync(file, limit));
    await assert.rejects(readBoundedStateFile(file, limit));
    const directory = join(root, "directory");
    mkdirSync(directory);
    assert.throws(() => readBoundedStateFileSync(directory, limit));
    await assert.rejects(readBoundedStateFile(directory, limit));
    const missing = join(root, "missing");
    assert.throws(() => readBoundedStateFileSync(missing, limit));
    await assert.rejects(readBoundedStateFile(missing, limit));
    if (process.platform !== "win32") {
      writeFileSync(file, payload);
      const link = join(root, "link");
      symlinkSync(file, link);
      assert.throws(() => readBoundedStateFileSync(link, limit));
      await assert.rejects(readBoundedStateFile(link, limit));
    }
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

// Preserve the actual native operations before instrumenting the two readers.
const real = { ...filesystem };
const realPromises = { ...promises };
const limit = 16;

for (const asynchronous of [false, true]) {
  for (const scenario of ["replace", "grow"] as const) {
    test(`${asynchronous ? "asynchronous" : "synchronous"} state reader rejects ${scenario} races and closes its descriptor`, async () => {
      const root = real.mkdtempSync(join(tmpdir(), "longo-state-race-"));
      const file = join(root, "state.json");
      real.writeFileSync(file, Buffer.alloc(limit, 0x61));
      let injected = false;
      let closed = 0;
      const replace = () => {
        if (scenario !== "replace") return;
        injected = true;
        real.renameSync(file, file + ".original");
        real.writeFileSync(file, Buffer.alloc(limit, 0x62));
      };
      const grow = () => {
        if (scenario !== "grow" || injected) return;
        injected = true;
        real.appendFileSync(file, Buffer.alloc(limit));
      };
      try {
        if (asynchronous) {
          mock.module("node:fs/promises", () => ({
            ...realPromises,
            open: (async (...args: Parameters<typeof promises.open>) => {
              replace();
              const handle = await realPromises.open(...args);
              const read = handle.read.bind(handle);
              const close = handle.close.bind(handle);
              Object.defineProperty(handle, "read", {
                value: (...args: unknown[]) => {
                  grow();
                  return Reflect.apply(read, handle, args);
                },
              });
              Object.defineProperty(handle, "close", {
                value: async () => { closed++; await close(); },
              });
              return handle;
            }) as typeof promises.open,
          }));
          await assert.rejects(readBoundedStateFile(file, limit),
            scenario === "grow" ? /byte budget/ : /changed while opening/);
        } else {
          mock.module("node:fs", () => ({
            ...real,
            openSync: ((...args: Parameters<typeof filesystem.openSync>) => {
              replace();
              return real.openSync(...args);
            }) as typeof filesystem.openSync,
            readSync: ((...args: unknown[]) => {
              grow();
              return Reflect.apply(real.readSync, real, args);
            }) as typeof filesystem.readSync,
            closeSync: (fd: number) => { closed++; real.closeSync(fd); },
          }));
          assert.throws(() => readBoundedStateFileSync(file, limit),
            scenario === "grow" ? /byte budget/ : /changed while opening/);
        }
        assert.equal(injected, true);
        assert.equal(closed, 1);
      } finally {
        mock.module("node:fs", () => real);
        mock.module("node:fs/promises", () => realPromises);
        real.rmSync(root, { recursive: true, force: true });
      }
    });
  }
}
