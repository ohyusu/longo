import { describe, expect, test } from "bun:test";
import { encodeCanonicalBase64, Sha256Accumulator } from "../src/crypto.js";

describe("browser-neutral SHA-256", () => {
  test("matches standard empty and abc vectors", () => {
    expect(digest("")).toBe(
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
    );
    expect(digest("abc")).toBe(
      "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
    );
  });

  test("preserves incremental UTF-8 input", () => {
    const accumulator = new Sha256Accumulator();
    accumulator.update("CompileFlow ");
    accumulator.update("可靠事实");
    expect(accumulator.digestHex()).toBe(
      "bfa8d30229172179f82b7526d1452752de1a4def0a798db58679f4bbda0a0bc2",
    );
  });

  test("encodes binary protocol chunks without a host-specific runtime", () => {
    expect(encodeCanonicalBase64(new Uint8Array([]))).toBe("");
    expect(encodeCanonicalBase64(new Uint8Array([102]))).toBe("Zg==");
    expect(encodeCanonicalBase64(new Uint8Array([102, 111]))).toBe("Zm8=");
    expect(encodeCanonicalBase64(new Uint8Array([102, 111, 111]))).toBe("Zm9v");
  });
});

function digest(value: string): string {
  const accumulator = new Sha256Accumulator();
  accumulator.update(value);
  return accumulator.digestHex();
}
