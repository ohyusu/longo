import type { PromptDraft } from "@ohyusu/longo-app-client/prompt";

/** Merge two retained drafts without losing exact part order or attachment identity. */
export function mergePromptDrafts(
  current: PromptDraft,
  restored: PromptDraft,
): PromptDraft {
  const currentHasParts = current.parts.length > 0;
  const restoredHasParts = restored.parts.length > 0;
  const attachments = new Map(current.attachments.map((item) => [item.id, item]));
  for (const item of restored.attachments) attachments.set(item.id, item);
  return {
    version: 1,
    parts: [
      ...current.parts,
      ...(currentHasParts && restoredHasParts
        ? [{ type: "text" as const, text: "\n\n" }]
        : []),
      ...restored.parts,
    ],
    attachments: [...attachments.values()],
    metadata: {
      ...restored.metadata,
      ...current.metadata,
    },
  };
}
