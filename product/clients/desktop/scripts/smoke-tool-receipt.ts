function record(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function hasSuccessfulToolReceipt(payload: unknown, callId: string, toolName: string, answer?: string): boolean {
  if (!record(payload) || !Array.isArray(payload.messages)) return false;
  const matches = payload.messages.filter((message: unknown) =>
    record(message) && message.role === "tool" && message.tool_call_id === callId);
  if (matches.length !== 1) return false;
  const content: unknown = matches[0].content;
  if (typeof content !== "string") return false;
  const [header, json, boundary] = content.split("\n", 3);
  if (header !== "[CompileFlow tool result facts v1]"
      || boundary !== "[Tool-owned output follows]" || json === undefined) return false;
  try {
    if (answer !== undefined) {
      const output: unknown = JSON.parse(content.split("\n").slice(3).join("\n"));
      if (!record(output) || Object.keys(output).length !== 1 || output.answer !== answer) return false;
    }
    const fact: unknown = JSON.parse(json);
    return record(fact) && fact.toolName === toolName && fact.outcome === "SUCCEEDED"
      && (fact.admission === "ACCEPTED" || fact.admission === "NOT_APPLICABLE")
      && fact.disposition === "CONTINUE" && fact.errorCode === "";
  } catch {
    return false;
  }
}
