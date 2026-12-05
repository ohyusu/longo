import type { LongoAppClient } from "@ohyusu/longo-app-client/client";
import { promptDraftFromProductState, promptDraftToProductState, type PromptDraft } from "@ohyusu/longo-app-client/prompt";
import type { WorkbenchProductState } from "@/product/state/product-state";

type ProductStateClient = Pick<LongoAppClient, "readProductState" | "updateProductState">;

export function sameProductDraft(left: PromptDraft, right: PromptDraft): boolean {
  const key = (draft: PromptDraft) => JSON.stringify(promptDraftToProductState(draft), (_name, value: unknown) =>
    value !== null && typeof value === "object" && !Array.isArray(value)
      ? Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b))) : value);
  return key(left) === key(right);
}

/** Java CAS owns persistence. A late receipt may clear only its exact submitted draft. */
export async function persistProductState(
  client: ProductStateClient,
  desired: WorkbenchProductState,
  expectedDraft?: PromptDraft,
): Promise<WorkbenchProductState> {
  let revision = desired.revision;
  let preferences = desired.preferences;
  let current = expectedDraft === undefined ? undefined
    : await client.readProductState({ sessionId: desired.sessionId });
  for (let attempt = 0; attempt < 3; attempt++) {
    if (current !== undefined) {
      if (expectedDraft !== undefined) {
        if (!sameProductDraft(promptDraftFromProductState(current.draft), expectedDraft)) {
          return { revision: current.revision, sessionId: current.sessionId,
            preferences: current.preferences, draft: promptDraftFromProductState(current.draft) };
        }
        // A cleanup is not a preference write. Preserve settings changed since submission.
        preferences = current.preferences;
      }
      revision = current.revision;
    }
    const update = await client.updateProductState({
      expectedRevision: revision, sessionId: desired.sessionId, preferences,
      draft: promptDraftToProductState(desired.draft),
    });
    if (update.applied) return { revision: update.state.revision, sessionId: update.state.sessionId,
      preferences: update.state.preferences, draft: promptDraftFromProductState(update.state.draft) };
    current = update.state;
  }
  throw new Error("Product State revision conflict");
}
