import type { LongoAppClient } from "@ohyusu/longo-app-client";
import { PRIVATE_TOOL_REASONING } from "./distribution-smoke-scenario.js";

const INVENTORY_FACTS_HEADER = [
  "[CompileFlow tool result facts v1]",
  JSON.stringify({
    toolName: "list_files",
    outcome: "SUCCEEDED",
    admission: "ACCEPTED",
    disposition: "CONTINUE",
    errorCode: "",
    admissionCode: "",
  }),
  "[Tool-owned output follows]",
  "",
].join("\n");

export function assertToolRoundTrip(bodyValue: unknown): void {
  const body = record(bodyValue, "Provider request body");
  if (!Array.isArray(body.messages)) {
    throw new Error("Provider request messages were missing");
  }
  const toolResult = body.messages.find((value) => {
    if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
    const message = value as Record<string, unknown>;
    return message.role === "tool"
      && message.tool_call_id === "call_product_inventory"
      && typeof message.content === "string";
  });
  if (toolResult === undefined) {
    throw new Error("DeepSeek-compatible request did not return the exact list_files result");
  }
  const content = (toolResult as Record<string, unknown>).content;
  if (typeof content !== "string" || !content.startsWith(INVENTORY_FACTS_HEADER)) {
    throw new Error("Packaged list_files result did not carry the expected runtime facts");
  }
  const output = content.slice(INVENTORY_FACTS_HEADER.length);
  const discovery = record(JSON.parse(output), "Packaged list_files result");
  const ignore = record(discovery.ignore, "Packaged list_files ignore facts");
  if (discovery.coverage !== "COMPLETE"
      || ignore.policy !== "WORKSPACE_GITIGNORE_ONLY"
      || ignore.coverage !== "COMPLETE"
      || ignore.filesLoaded !== 1
      || ignore.rulesLoaded !== 1
      || ignore.disabledForExplicitRoot !== false
      || !Array.isArray(discovery.entries)
      || discovery.entries.length !== 1
      || record(discovery.entries[0], "Packaged list_files entry").path !== "README.md"
      || content.includes("ignored-noise/README.md")) {
    throw new Error(
      `Packaged list_files did not apply its reproducible ignore snapshot: ${content}`,
    );
  }
  const assistant = body.messages.find((value) => {
    if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
    const message = value as Record<string, unknown>;
    return message.role === "assistant" && Array.isArray(message.tool_calls);
  });
  if (assistant === undefined
      || (assistant as Record<string, unknown>).reasoning_content
        !== PRIVATE_TOOL_REASONING) {
    throw new Error("DeepSeek private reasoning continuation was not replayed exactly");
  }
}

export function assertToolResult(
  bodyValue: unknown,
  callId: string,
  expectedFragments: readonly string[],
): void {
  const body = record(bodyValue, "Provider request body");
  if (!Array.isArray(body.messages)) {
    throw new Error("Provider request messages were missing");
  }
  const toolResult = body.messages.find((value) => {
    if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
    const message = value as Record<string, unknown>;
    return message.role === "tool" && message.tool_call_id === callId;
  }) as Record<string, unknown> | undefined;
  const toolContent = toolResult?.content;
  if (toolResult === undefined
      || typeof toolContent !== "string"
      || expectedFragments.some((fragment) => !toolContent.includes(fragment))) {
    throw new Error(
      `DeepSeek-compatible request omitted exact Tool result ${callId}: ${JSON.stringify(body.messages)}`,
    );
  }
  const assistant = body.messages.find((value) => {
    if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
    const message = value as Record<string, unknown>;
    return message.role === "assistant"
      && Array.isArray(message.tool_calls)
      && message.tool_calls.some((toolCall) =>
        typeof toolCall === "object" && toolCall !== null && !Array.isArray(toolCall)
        && (toolCall as Record<string, unknown>).id === callId);
  }) as Record<string, unknown> | undefined;
  if (assistant?.reasoning_content !== PRIVATE_TOOL_REASONING) {
    throw new Error(
      `DeepSeek private reasoning for ${callId} was not replayed exactly`,
    );
  }
}

export function assertMessageSubsequence(
  bodyValue: unknown,
  expected: readonly (readonly [string, string])[],
): void {
  const body = record(bodyValue, "Provider request body");
  if (!Array.isArray(body.messages)) {
    throw new Error("Provider request messages were missing");
  }
  const messages = body.messages.flatMap((value): [string, string][] => {
    if (typeof value !== "object" || value === null || Array.isArray(value)) return [];
    const message = value as Record<string, unknown>;
    return typeof message.role === "string" && typeof message.content === "string"
      ? [[message.role, message.content]]
      : [];
  });
  let cursor = 0;
  for (const message of messages) {
    const wanted = expected[cursor];
    const contentMatches = wanted !== undefined
      && (message[1] === wanted[1]
        || (wanted[0] === "user" && message[1].endsWith(`\n\n${wanted[1]}`)));
    if (wanted !== undefined && message[0] === wanted[0] && contentMatches) {
      cursor++;
    }
  }
  if (cursor !== expected.length) {
    const observed = messages.map(([role, content]) => [
      role,
      content.length <= 160 ? content : `${content.slice(0, 80)}…${content.slice(-80)}`,
    ]);
    throw new Error(
      `Provider history did not contain the exact ordered transcript; expected=${JSON.stringify(expected)}; observed=${JSON.stringify(observed)}`,
    );
  }
}

export function record(value: unknown, name: string): Record<string, unknown> {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new Error(`${name} must be an object`);
  }
  return value as Record<string, unknown>;
}

export function boundedTail(value: string, maximum: number): string {
  return value.length <= maximum ? value : value.slice(value.length - maximum);
}

export function lastProviderToolResults(
  requests: readonly RecordedProviderRequest[],
): string {
  const latest = requests.at(-1)?.body;
  if (typeof latest !== "object" || latest === null || Array.isArray(latest)) {
    return "[]";
  }
  const messages = (latest as Record<string, unknown>).messages;
  if (!Array.isArray(messages)) return "[]";
  const results = messages.flatMap((message): string[] => {
    if (typeof message !== "object"
        || message === null
        || Array.isArray(message)) return [];
    const candidate = message as Record<string, unknown>;
    return candidate.role === "tool" && typeof candidate.content === "string"
      ? [boundedTail(candidate.content, 2_000)]
      : [];
  });
  return JSON.stringify(results.slice(-2));
}

export interface RecordedProviderRequest {
  readonly authorization: string;
  readonly contentType: string;
  readonly method: string;
  readonly path: string;
  readonly body: unknown;
}

export function assertTerminal(
  terminal: Awaited<ReturnType<LongoAppClient["waitForTerminal"]>>,
  expectedFinal: string,
  inputTokens: string,
  outputTokens: string,
  expectedTitleUsage?: {
    readonly inputTokens: string;
    readonly outputTokens: string;
  },
): void {
  if (terminal.event.type !== "run/completed"
      || terminal.event.data.status !== "ANSWERED"
      || terminal.event.data.reasonCode !== "code.answered") {
    throw new Error(
      `Provider answer turn produced an unexpected task outcome: ${JSON.stringify(terminal.event)}`,
    );
  }
  if (terminal.finalText !== expectedFinal) {
    throw new Error(
      `Provider final text was not preserved: ${JSON.stringify(terminal.finalText)}`,
    );
  }
  if (terminal.usage?.inputTokens !== inputTokens
      || terminal.usage.outputTokens !== outputTokens
      || !terminal.usage.inputTokensReported
      || !terminal.usage.outputTokensReported) {
    throw new Error(
      `Provider usage was not preserved: ${JSON.stringify(terminal.usage)}`,
    );
  }
  if (expectedTitleUsage !== undefined) {
    const titleUsage = terminal.usage.auxiliaryProviderUsage?.find(
      (usage) => usage.purpose === "session-title",
    );
    // This terminal snapshot can precede the independent title response, and
    // UNSETTLED can retain known usage. The fixture separately awaits each
    // persisted title and verifies exact call counts before closing its Host.
    if (titleUsage === undefined
        || titleUsage.includedInRunTotals !== false
        || (titleUsage.status === "SETTLED" && (
          titleUsage.inputTokens !== expectedTitleUsage.inputTokens
          || titleUsage.outputTokens !== expectedTitleUsage.outputTokens
          || !titleUsage.inputTokensReported
          || !titleUsage.outputTokensReported))) {
      throw new Error(
        `Session-title usage was not preserved independently: ${JSON.stringify(titleUsage)}`,
      );
    }
  }
}
