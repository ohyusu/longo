const SHA256_CONSTANTS = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5,
  0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
  0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc,
  0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
  0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
  0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3,
  0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
  0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
  0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);

const UTF8 = new TextEncoder();
const BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/** Browser/Node-neutral UUID source; no weak random fallback is permitted. */
export function secureRandomUuid(): string {
  const runtimeCrypto = (globalThis as {
    readonly crypto?: { randomUUID?: () => string };
  }).crypto;
  if (runtimeCrypto?.randomUUID === undefined) {
    throw new Error("A cryptographically secure randomUUID implementation is required");
  }
  return runtimeCrypto.randomUUID();
}

/** Encode a bounded binary protocol chunk without Node.js Buffer or browser btoa. */
export function encodeCanonicalBase64(bytes: Uint8Array): string {
  const fragments: string[] = [];
  let fragment = "";
  for (let offset = 0; offset < bytes.length; offset += 3) {
    const first = bytes[offset]!;
    const hasSecond = offset + 1 < bytes.length;
    const hasThird = offset + 2 < bytes.length;
    const second = hasSecond ? bytes[offset + 1]! : 0;
    const third = hasThird ? bytes[offset + 2]! : 0;
    fragment += BASE64_ALPHABET.charAt(first >>> 2)
      + BASE64_ALPHABET.charAt(((first & 0x03) << 4) | (second >>> 4))
      + (hasSecond
        ? BASE64_ALPHABET.charAt(((second & 0x0f) << 2) | (third >>> 6)) : "=")
      + (hasThird ? BASE64_ALPHABET.charAt(third & 0x3f) : "=");
    if (fragment.length >= 8_192) {
      fragments.push(fragment);
      fragment = "";
    }
  }
  fragments.push(fragment);
  return fragments.join("");
}

/**
 * compileflow.exact-text.v1: UTF-8 for scalar text, otherwise 0xFF followed by
 * every exact UTF-16 code unit in big-endian order. Decide over the whole value.
 */
export function exactTextSha256(value: string): string {
  let malformed = false;
  for (let index = 0; index < value.length; index++) {
    const unit = value.charCodeAt(index);
    if (unit >= 0xD800 && unit <= 0xDBFF) {
      const next = value.charCodeAt(index + 1);
      if (!(next >= 0xDC00 && next <= 0xDFFF)) {
        malformed = true;
        break;
      }
      index++;
    } else if (unit >= 0xDC00 && unit <= 0xDFFF) {
      malformed = true;
      break;
    }
  }
  const digest = new Sha256Accumulator();
  if (!malformed) {
    digest.update(value);
  } else {
    digest.updateBytes(new Uint8Array([0xFF]));
    const bytes = new Uint8Array(4_096);
    let used = 0;
    for (let index = 0; index < value.length; index++) {
      const unit = value.charCodeAt(index);
      bytes[used++] = unit >>> 8;
      bytes[used++] = unit & 0xFF;
      if (used === bytes.length) {
        digest.updateBytes(bytes);
        used = 0;
      }
    }
    digest.updateBytes(bytes.subarray(0, used));
  }
  return digest.digestHex();
}

/** Small incremental SHA-256 used to validate authoritative final chunks. */
export class Sha256Accumulator {
  private readonly state = new Uint32Array([
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
    0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
  ]);
  private readonly block = new Uint8Array(64);
  private readonly words = new Uint32Array(64);
  private blockLength = 0;
  private byteLength = 0;
  private finalized = false;

  update(text: string): void {
    this.updateBytes(UTF8.encode(text));
  }

  digestHex(): string {
    if (this.finalized) throw new Error("SHA-256 accumulator is already finalized");
    this.finalized = true;
    const originalBytes = this.byteLength;
    const paddingBytes = this.blockLength < 56
      ? 56 - this.blockLength
      : 120 - this.blockLength;
    const padding = new Uint8Array(paddingBytes + 8);
    padding[0] = 0x80;
    const bitLength = originalBytes * 8;
    const view = new DataView(padding.buffer);
    view.setUint32(padding.length - 8, Math.floor(bitLength / 0x1_0000_0000));
    view.setUint32(padding.length - 4, bitLength >>> 0);
    this.appendBytes(padding);
    return Array.from(this.state)
      .map((word) => word.toString(16).padStart(8, "0"))
      .join("");
  }

  /** Add already encoded bytes without converting them through a JavaScript string. */
  updateBytes(bytes: Uint8Array): void {
    if (this.finalized) throw new Error("SHA-256 accumulator is already finalized");
    this.appendBytes(bytes);
  }

  private appendBytes(bytes: Uint8Array): void {
    this.byteLength += bytes.length;
    let offset = 0;
    while (offset < bytes.length) {
      const copied = Math.min(64 - this.blockLength, bytes.length - offset);
      this.block.set(bytes.subarray(offset, offset + copied), this.blockLength);
      this.blockLength += copied;
      offset += copied;
      if (this.blockLength === 64) {
        this.compress();
        this.blockLength = 0;
      }
    }
  }

  private compress(): void {
    const words = this.words;
    for (let index = 0; index < 16; index++) {
      const offset = index * 4;
      words[index] = ((this.block[offset]! << 24)
        | (this.block[offset + 1]! << 16)
        | (this.block[offset + 2]! << 8)
        | this.block[offset + 3]!) >>> 0;
    }
    for (let index = 16; index < 64; index++) {
      const before15 = words[index - 15]!;
      const before2 = words[index - 2]!;
      const sigma0 = rotateRight(before15, 7)
        ^ rotateRight(before15, 18) ^ (before15 >>> 3);
      const sigma1 = rotateRight(before2, 17)
        ^ rotateRight(before2, 19) ^ (before2 >>> 10);
      words[index] = (words[index - 16]! + sigma0
        + words[index - 7]! + sigma1) >>> 0;
    }

    let a = this.state[0]!;
    let b = this.state[1]!;
    let c = this.state[2]!;
    let d = this.state[3]!;
    let e = this.state[4]!;
    let f = this.state[5]!;
    let g = this.state[6]!;
    let h = this.state[7]!;
    for (let index = 0; index < 64; index++) {
      const upper1 = rotateRight(e, 6) ^ rotateRight(e, 11) ^ rotateRight(e, 25);
      const choose = (e & f) ^ (~e & g);
      const first = (h + upper1 + choose
        + SHA256_CONSTANTS[index]! + words[index]!) >>> 0;
      const upper0 = rotateRight(a, 2) ^ rotateRight(a, 13) ^ rotateRight(a, 22);
      const majority = (a & b) ^ (a & c) ^ (b & c);
      const second = (upper0 + majority) >>> 0;
      h = g;
      g = f;
      f = e;
      e = (d + first) >>> 0;
      d = c;
      c = b;
      b = a;
      a = (first + second) >>> 0;
    }
    this.state[0] = (this.state[0]! + a) >>> 0;
    this.state[1] = (this.state[1]! + b) >>> 0;
    this.state[2] = (this.state[2]! + c) >>> 0;
    this.state[3] = (this.state[3]! + d) >>> 0;
    this.state[4] = (this.state[4]! + e) >>> 0;
    this.state[5] = (this.state[5]! + f) >>> 0;
    this.state[6] = (this.state[6]! + g) >>> 0;
    this.state[7] = (this.state[7]! + h) >>> 0;
  }
}

function rotateRight(value: number, amount: number): number {
  return (value >>> amount) | (value << (32 - amount));
}
