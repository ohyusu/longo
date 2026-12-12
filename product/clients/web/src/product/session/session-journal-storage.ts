import { sessionObject, sessionOpaque, type SessionTargetParams, type TurnTargetParams } from "@ohyusu/longo-app-client/client";

/** Desktop has exactly one owned renderer per profile. Every mutation completes
 * synchronously before offer() and uses the original authenticated parent scope. */
export function desktopSessionStorage(parentScope: string, exchange: (key: string, value?: string) => string | null) {
  const key = "compileflow.original-session-selection.v1." + sessionOpaque(parentScope);
  return {
    getItem: (name: string) => exchange(name),
    setItem: (name: string, value: string) => { exchange(name, value); },
    remember(ref: TurnTargetParams | SessionTargetParams) { exchange(key, JSON.stringify(ref)); },
    selection(): TurnTargetParams | SessionTargetParams | undefined {
      const saved = exchange(key);
      if (saved === null) return undefined;
      const ref = sessionObject(JSON.parse(saved));
      return { scope: sessionOpaque(ref.scope), sessionId: sessionOpaque(ref.sessionId),
        ...("turnId" in ref ? { turnId: sessionOpaque(ref.turnId) } : {}) };
    },
  };
}

export interface SessionIntentStorage {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  watch?(key: string, changed: () => void): () => void;
  /** Required when another execution context can write the same storage. */
  withLock?<T>(key: string, update: () => T): Promise<T>;
}

/** Both journals retain their existing keys and are serialized independently on this origin. */
export function browserSessionIntentStorage(storage: Storage, locks: LockManager | undefined): SessionIntentStorage {
  return {
    getItem: key => storage.getItem(key),
    setItem: (key, value) => storage.setItem(key, value),
    watch(key, changed) {
      const onStorage = (event: StorageEvent) => {
        if (event.storageArea === storage && (event.key === key || event.key === null)) changed();
      };
      window.addEventListener("storage", onStorage);
      return () => window.removeEventListener("storage", onStorage);
    },
    async withLock(key, update) {
      if (!locks) throw new Error("Saving Session operations requires browser Web Locks support");
      return locks.request(key, update);
    },
  };
}

/** A journal update reads and writes synchronously. Authority requests run after the lock is released. */
export async function withSessionJournalLock<T>(storage: SessionIntentStorage, key: string, update: () => T): Promise<T> {
  return storage.withLock ? storage.withLock(key, update) : update();
}
