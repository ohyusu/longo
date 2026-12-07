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
