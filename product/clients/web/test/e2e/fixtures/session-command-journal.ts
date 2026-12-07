import type { LongoSessionClient, OriginalSessionCommand } from "@ohyusu/longo-app-client/client";
import { SessionControlStore } from "@/product/session/session-control-store";
import { browserSessionIntentStorage } from "@/product/session/session-journal-storage";

export const journalKey = "compileflow.original-session-intents.v1.concurrent-pages";

export async function openJournalProbe(sessionId: string) {
  const offers: string[] = [];
  const client = {
    snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }),
    workspaceReadiness: async () => ({ state: "READY", preparationFailure: [] }),
    offer: async (original: OriginalSessionCommand) => {
      offers.push(original.params.commandKey);
      throw new Error("Connection closed before acknowledgement");
    },
  } as unknown as LongoSessionClient;
  const storage = browserSessionIntentStorage(localStorage, navigator.locks);
  const open = () => new SessionControlStore(client, {
    available: true, mode: "MANAGED", intentVersion: "cfa.command-intent/1", defaultCreateRequest: {},
  }, "concurrent-pages", storage, () => {});
  const store = open();
  await store.select({ scope: "scope", sessionId });
  return {
    offers,
    submit: () => store.submit("instruction for " + sessionId),
    recover: () => open().getSnapshot().commands.map(card => ({
      sessionId: card.original.method === "session/submit" ? card.original.params.sessionId : "",
      key: card.original.params.commandKey,
      accepted: card.accepted !== undefined,
    })),
  };
}
