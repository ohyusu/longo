import {
  ProjectionStore,
  type ProjectionSnapshot,
} from "@ohyusu/longo-app-client/projection";
import {
  useCallback,
  createContext,
  useContext,
  useRef,
  useSyncExternalStore,
  type ReactNode,
} from "react";

const ProjectionContext = createContext<ProjectionStore | null>(null);

export function ProjectionProvider({
  store,
  children,
}: {
  readonly store: ProjectionStore;
  readonly children: ReactNode;
}) {
  return (
    <ProjectionContext.Provider value={store}>
      {children}
    </ProjectionContext.Provider>
  );
}

export function useProjection(): ProjectionSnapshot {
  const store = useProjectionStore();
  return useSyncExternalStore(store.subscribe, store.getSnapshot, store.getSnapshot);
}

/**
 * Keeps the product shell stable while one live assistant row only gains text.
 * Only the live Timeline row subscribes to the text; navigation, Composer, review,
 * and native attention must not rebuild for every provider chunk.
 */
export function useProjectionWithoutLiveAssistantText(): ProjectionSnapshot {
  const store = useProjectionStore();
  const selected = useRef<ProjectionSnapshot | undefined>(undefined);
  const read = useCallback(() => {
    const next = store.getSnapshot();
    const current = selected.current;
    if (current !== undefined && sameProjectionOutsideLiveAssistantText(current, next)) {
      return current;
    }
    selected.current = next;
    return next;
  }, [store]);
  return useSyncExternalStore(store.subscribe, read, read);
}

export function useProjectionStore(): ProjectionStore {
  const store = useContext(ProjectionContext);
  if (store === null) throw new Error("ProjectionProvider is missing");
  return store;
}

function sameProjectionOutsideLiveAssistantText(
  left: ProjectionSnapshot,
  right: ProjectionSnapshot,
): boolean {
  const leftRecord = left as unknown as Readonly<Record<string, unknown>>;
  const rightRecord = right as unknown as Readonly<Record<string, unknown>>;
  const keys = Object.keys(leftRecord);
  if (keys.length !== Object.keys(rightRecord).length) return false;
  for (const key of keys) {
    if (key === "revision" || key === "liveAssistant") continue;
    if (leftRecord[key] !== rightRecord[key]) return false;
  }
  const leftLive = left.liveAssistant;
  const rightLive = right.liveAssistant;
  if (leftLive === undefined || rightLive === undefined) return leftLive === rightLive;
  return leftLive.id === rightLive.id
    && leftLive.sessionId === rightLive.sessionId
    && leftLive.runId === rightLive.runId
    && leftLive.occurredAt === rightLive.occurredAt
    && leftLive.kind === rightLive.kind
    && leftLive.phase === rightLive.phase
    && leftLive.streaming === rightLive.streaming
    && leftLive.sessionVersion === rightLive.sessionVersion;
}
