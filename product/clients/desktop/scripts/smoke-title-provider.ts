export function isSessionTitleRequest(payload: unknown): boolean {
  if (!isRecord(payload) || !Array.isArray(payload.messages)) return false;
  return payload.messages.some((message: unknown) => isRecord(message)
    && message.role === "system"
    && typeof message.content === "string"
    && message.content.includes("Name this coding task so the user can recognize it later."));
}

export function titleMetadataResponse(title: string, id: string): Response {
  const frame = (value: unknown) => `data: ${JSON.stringify(value)}\n\n`;
  return new Response([
    frame({
      id,
      object: "chat.completion.chunk",
      created: 1787443204,
      model: "deepseek-v4-flash",
      choices: [{ index: 0, delta: { role: "assistant", content: `<title>${title}</title>` }, finish_reason: null }],
    }),
    frame({
      id,
      object: "chat.completion.chunk",
      created: 1787443204,
      model: "deepseek-v4-flash",
      choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
      usage: { prompt_tokens: 29, completion_tokens: 5, total_tokens: 34 },
    }),
    "data: [DONE]\n\n",
  ].join(""), { headers: { "Content-Type": "text/event-stream", "Cache-Control": "no-cache" } });
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
