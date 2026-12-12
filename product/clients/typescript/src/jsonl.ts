import { AppProtocolViolation } from "./errors.js";

export const MAX_APP_FRAME_BYTES = 1_048_576;

const requestEncoder = new TextEncoder();

/** Both journal admission and transport use exactly the same JSONL byte accounting. */
export function encodeAppRequest(id: string, method: string, params: unknown) {
  const encoded = JSON.stringify({ jsonrpc: "2.0", id, method, params });
  const bytes = requestEncoder.encode(encoded + "\n");
  if (bytes.length - 1 > MAX_APP_FRAME_BYTES) {
    throw new AppProtocolViolation("client.request-too-large", "App request exceeds the version-one frame byte limit");
  }
  return { encoded, bytes };
}

const UTF8 = new TextDecoder("utf-8", { fatal: true });

/**
 * Splits arbitrary byte chunks into bounded JSONL frames. UTF-8 is decoded
 * only after a complete frame is assembled, so multi-byte characters may be
 * fragmented at any transport boundary without corruption.
 */
export async function* decodeJsonLines(
  chunks: AsyncIterable<Uint8Array>,
  maximumBytes = MAX_APP_FRAME_BYTES,
): AsyncGenerator<Uint8Array> {
  if (!Number.isSafeInteger(maximumBytes) || maximumBytes < 1) {
    throw new RangeError("maximumBytes must be a positive safe integer");
  }
  const frame = new Uint8Array(maximumBytes);
  let length = 0;
  for await (const chunk of chunks) {
    if (!(chunk instanceof Uint8Array)) {
      throw new AppProtocolViolation(
        "client.transport-chunk-invalid",
        "Protocol transport yielded a non-byte chunk",
      );
    }
    for (const byte of chunk) {
      if (byte === 0x0a) {
        const end = length > 0 && frame[length - 1] === 0x0d
          ? length - 1
          : length;
        if (end === 0) {
          throw new AppProtocolViolation(
            "client.frame-empty",
            "Protocol transport yielded an empty JSONL frame",
          );
        }
        yield frame.slice(0, end);
        length = 0;
        continue;
      }
      if (length >= maximumBytes) {
        throw new AppProtocolViolation(
          "client.frame-too-large",
          "Server frame exceeds the negotiated byte limit",
        );
      }
      frame[length++] = byte;
    }
  }
  if (length > 0) {
    const end = frame[length - 1] === 0x0d ? length - 1 : length;
    if (end === 0) {
      throw new AppProtocolViolation(
        "client.frame-empty",
        "Protocol transport ended with an empty JSONL frame",
      );
    }
    yield frame.slice(0, end);
  }
}

export function parseJsonFrame(frame: Uint8Array): unknown {
  let text: string;
  try {
    text = UTF8.decode(frame);
  } catch (cause) {
    throw new AppProtocolViolation(
      "client.frame-invalid-utf8",
      "Server frame is not strict UTF-8",
      { cause },
    );
  }
  try {
    new StrictJsonShape(text).verify();
    return JSON.parse(text) as unknown;
  } catch (cause) {
    if (cause instanceof AppProtocolViolation) {
      throw cause;
    }
    throw new AppProtocolViolation(
      "client.frame-invalid-json",
      "Server frame is not valid JSON",
      { cause },
    );
  }
}

/** Detects semantic duplicate object keys before the native parser erases them. */
class StrictJsonShape {
  private readonly source: string;
  private offset = 0;
  private tokens = 0;

  constructor(source: string) {
    this.source = source;
  }

  verify(): void {
    this.whitespace();
    this.value(0);
    this.whitespace();
    if (this.offset !== this.source.length) {
      this.invalid("JSON contains trailing content");
    }
  }

  private value(depth: number): void {
    if (depth > 32) {
      this.invalid("JSON nesting exceeds 32 levels");
    }
    if (++this.tokens > 100_000) {
      this.invalid("JSON token count exceeds 100000");
    }
    this.whitespace();
    const next = this.source[this.offset];
    if (next === "{") {
      this.object(depth + 1);
    } else if (next === "[") {
      this.array(depth + 1);
    } else if (next === "\"") {
      this.string();
    } else if (next === "t") {
      this.literal("true");
    } else if (next === "f") {
      this.literal("false");
    } else if (next === "n") {
      this.literal("null");
    } else {
      this.number();
    }
  }

  private object(depth: number): void {
    this.offset++;
    this.whitespace();
    if (this.consume("}")) {
      return;
    }
    const names = new Set<string>();
    while (true) {
      if (this.source[this.offset] !== "\"") {
        this.invalid("JSON object key must be a string");
      }
      const name = this.string();
      if (name.length > 256) {
        this.invalid("JSON object key exceeds 256 characters");
      }
      if (names.has(name)) {
        throw new AppProtocolViolation(
          "client.frame-duplicate-key",
          `Server frame repeats object key ${JSON.stringify(name)}`,
        );
      }
      names.add(name);
      this.whitespace();
      this.require(":");
      this.value(depth);
      this.whitespace();
      if (this.consume("}")) {
        return;
      }
      this.require(",");
      this.whitespace();
    }
  }

  private array(depth: number): void {
    this.offset++;
    this.whitespace();
    if (this.consume("]")) {
      return;
    }
    while (true) {
      this.value(depth);
      this.whitespace();
      if (this.consume("]")) {
        return;
      }
      this.require(",");
      this.whitespace();
    }
  }

  private string(): string {
    const start = this.offset;
    this.require("\"");
    while (this.offset < this.source.length) {
      const character = this.source.charCodeAt(this.offset++);
      if (character === 0x22) {
        try {
          return JSON.parse(this.source.slice(start, this.offset)) as string;
        } catch {
          this.invalid("JSON string escape is invalid");
        }
      }
      if (character < 0x20) {
        this.invalid("JSON string contains a control character");
      }
      if (character === 0x5c) {
        const escaped = this.source[this.offset++];
        if (escaped === "u") {
          const digits = this.source.slice(this.offset, this.offset + 4);
          if (!/^[0-9a-fA-F]{4}$/.test(digits)) {
            this.invalid("JSON Unicode escape is invalid");
          }
          this.offset += 4;
        } else if (escaped === undefined
          || !"\"\\/bfnrt".includes(escaped)) {
          this.invalid("JSON string escape is invalid");
        }
      }
    }
    this.invalid("JSON string is not terminated");
  }

  private number(): void {
    const remaining = this.source.slice(this.offset);
    const match = /^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?/
      .exec(remaining);
    if (match === null) {
      this.invalid("JSON value is invalid");
    }
    if (match[0].length > 32) {
      this.invalid("JSON number exceeds 32 characters");
    }
    this.offset += match[0].length;
  }

  private literal(value: string): void {
    if (!this.source.startsWith(value, this.offset)) {
      this.invalid("JSON literal is invalid");
    }
    this.offset += value.length;
  }

  private whitespace(): void {
    while (this.offset < this.source.length
      && (this.source[this.offset] === " "
        || this.source[this.offset] === "\t"
        || this.source[this.offset] === "\r"
        || this.source[this.offset] === "\n")) {
      this.offset++;
    }
  }

  private consume(character: string): boolean {
    if (this.source[this.offset] !== character) {
      return false;
    }
    this.offset++;
    return true;
  }

  private require(character: string): void {
    if (!this.consume(character)) {
      this.invalid(`JSON requires ${JSON.stringify(character)}`);
    }
  }

  private invalid(message: string): never {
    const next = this.source.codePointAt(this.offset);
    const scalar = next === undefined
      ? "end-of-frame"
      : `U+${next.toString(16).toUpperCase().padStart(4, "0")}`;
    throw new AppProtocolViolation(
      "client.frame-invalid-json",
      `${message} at character ${this.offset} (${scalar})`,
    );
  }
}
