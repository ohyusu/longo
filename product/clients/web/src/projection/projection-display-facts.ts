import type { WorkbenchPhase } from "@ohyusu/longo-app-client/projection";

export function terminalPhase(status: string, eventType: string): WorkbenchPhase {
  if (status === "UNKNOWN") return "unknown";
  if (status === "CANCELLED") return "cancelled";
  if (status === "PARTIAL") return "partial";
  if (status === "ANSWERED") return "answered";
  if (status === "COMPLETED") return "completed";
  return eventType === "run/completed" ? "completed" : "failed";
}

export function boundedDisplay(value: string, maximum: number): string {
  return value.length <= maximum ? value : `${value.slice(0, maximum - 1)}…`;
}

export function isPlainRecord(
  value: unknown,
): value is Readonly<Record<string, unknown>> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

export function recordText(
  value: Readonly<Record<string, unknown>>,
  key: string,
): string {
  const found = value[key];
  return typeof found === "string" ? found.trim() : "";
}

export function recordStringArray(
  value: Readonly<Record<string, unknown>>,
  key: string,
  maximum: number,
): readonly string[] {
  const found = value[key];
  if (!Array.isArray(found)) return [];
  return found
    .filter((item): item is string => typeof item === "string")
    .slice(0, maximum);
}

export function recordFiniteNumber(
  value: Readonly<Record<string, unknown>>,
  key: string,
): number | undefined {
  const found = value[key];
  return typeof found === "number" && Number.isFinite(found)
    ? found
    : undefined;
}

export function shellDisplayArgument(argument: string): string {
  if (/^[A-Za-z0-9_./:@%+=,-]+$/u.test(argument)) return argument;
  return `'${argument.replaceAll("'", "'\\''")}'`;
}

export function stringFact(
  value: Readonly<Record<string, unknown>>,
  key: string,
): string {
  const fact = value[key];
  return typeof fact === "string" ? fact : "";
}

export function httpsUrlFact(
  value: Readonly<Record<string, unknown>>,
  key: string,
  allowEmpty = false,
): string {
  const exact = stringFact(value, key);
  if (allowEmpty && exact.length === 0) return "";
  let parsed: URL;
  try {
    parsed = new URL(exact);
  } catch {
    throw new Error(`Provider field ${key} must be an absolute HTTPS URL`);
  }
  if (
    parsed.protocol !== "https:" ||
    parsed.username.length > 0 ||
    parsed.password.length > 0
  ) {
    throw new Error(
      `Provider field ${key} must be an absolute HTTPS URL without credentials`,
    );
  }
  return parsed.href;
}

export function booleanFact(
  value: Readonly<Record<string, unknown>>,
  key: string,
): boolean {
  return value[key] === true;
}

export function stringListFact(
  value: Readonly<Record<string, unknown>>,
  key: string,
  maximumItems: number,
  maximumCharacters: number,
): readonly string[] {
  const fact = value[key];
  if (!Array.isArray(fact) || fact.length > maximumItems) return [];
  const result: string[] = [];
  for (const item of fact) {
    if (
      typeof item !== "string" ||
      item.length === 0 ||
      item.length > maximumCharacters ||
      result.includes(item)
    )
      return [];
    result.push(item);
  }
  return result;
}
