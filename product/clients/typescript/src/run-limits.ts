/** Reads exact Java invocation facts; this does not certify cost or enforcement parity. */
export type RunLimitsEvidence = Readonly<Record<string, string>>;

const INTEGER_BOUNDS: Readonly<Record<string, readonly [bigint, bigint]>> = {
  maxProviderTurns: [1n, 4096n],
  maxToolCalls: [0n, 65536n],
  maxInputTokens: [0n, 9223372036854775807n],
  maxOutputTokens: [0n, 9223372036854775807n],
  maxOutputCharacters: [1n, 67108864n],
  maxInputMessages: [1n, 65536n],
  maxInputCharacters: [1n, 268435456n],
};
const KEYS = [...Object.keys(INTEGER_BOUNDS), "maxDuration", "maxCost", "usageEvidencePolicy"].sort();

export function parseRunLimits(value: unknown): RunLimitsEvidence | undefined {
  if (value === undefined) return undefined;
  if (value === null || typeof value !== "object" || Array.isArray(value)
    || Object.keys(value).sort().join(",") !== KEYS.join(",")) {
    throw new Error("Runtime Run limits have an invalid closed contract");
  }
  const data = value as Record<string, unknown>;
  for (const [key, [minimum, maximum]] of Object.entries(INTEGER_BOUNDS)) {
    const item = data[key];
    if (typeof item !== "string" || !/^(?:0|[1-9][0-9]{0,18})$/u.test(item)
      || BigInt(item) < minimum || BigInt(item) > maximum) {
      throw new Error(`Runtime Run limits have invalid ${key}`);
    }
  }
  const duration = typeof data.maxDuration === "string"
    ? /^PT(?:(\d{1,3})H)?(?:(\d{1,3})M)?(?:(\d{1,6})(?:\.(\d{1,9}))?S)?$/u.exec(data.maxDuration)
    : null;
  const nanos = duration === null ? 0n
    : (BigInt(duration[1] ?? 0) * 3600n + BigInt(duration[2] ?? 0) * 60n
      + BigInt(duration[3] ?? 0)) * 1000000000n
      + BigInt((duration[4] ?? "").padEnd(9, "0"));
  const hours = nanos / 3600000000000n;
  const minutes = nanos / 60000000000n % 60n;
  const seconds = nanos / 1000000000n % 60n;
  const fraction = (nanos % 1000000000n).toString().padStart(9, "0").replace(/0+$/u, "");
  let canonicalDuration = "PT" + (hours > 0n ? `${hours}H` : "")
    + (minutes > 0n ? `${minutes}M` : "");
  if (seconds > 0n || fraction.length > 0 || (hours === 0n && minutes === 0n)) {
    canonicalDuration += seconds.toString() + (fraction.length > 0 ? "." + fraction : "") + "S";
  }
  if (nanos <= 0n || nanos > 604800000000000n || canonicalDuration !== data.maxDuration) {
    throw new Error("Runtime Run limits have invalid maxDuration");
  }
  if (typeof data.maxCost !== "string"
    || !/^(?:0|[1-9][0-9]{0,55})(?:\.[0-9]{1,18})?$/u.test(data.maxCost)) {
    throw new Error("Runtime Run limits have invalid maxCost");
  }
  const significant = data.maxCost.replace(".", "").replace(/^0+/u, "") || "0";
  const removableZeros = data.maxCost.includes(".") ? 0
    : Math.min(18, /0*$/u.exec(significant)?.[0].length ?? 0);
  if (Math.max(1, significant.length - removableZeros) > 38) {
    throw new Error("Runtime Run limits have invalid maxCost precision");
  }
  if (data.usageEvidencePolicy !== "BEST_EFFORT"
    && data.usageEvidencePolicy !== "REQUIRE_TOKEN_COUNTS"
    && data.usageEvidencePolicy !== "REQUIRE_COMPLETE") {
    throw new Error("Runtime Run limits have invalid usageEvidencePolicy");
  }
  return Object.freeze(Object.fromEntries(KEYS.map((key) => [key, data[key] as string])));
}

export function sameRunLimits(left: RunLimitsEvidence | undefined, right: RunLimitsEvidence | undefined): boolean {
  return JSON.stringify(left) === JSON.stringify(right);
}
