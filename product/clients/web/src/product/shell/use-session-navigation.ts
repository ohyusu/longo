import { useCallback, type Dispatch, type RefObject, type SetStateAction } from "react";
import { writeSessionNavigation } from "@/app/navigation/session-navigation";
import { useProjectionStore } from "@/projection/react/projection-context";
import { acknowledgeDraftRecovery } from "@/product/state/draft-recovery-buffer";
import type { WorkbenchProductState } from "@/product/state/product-state";
import type { WorkbenchActions } from "./workbench-actions";

export function usePersistDraftBeforeNavigation({
  actions, productState, enabled, dirty, draftRecoveryToken, loadGeneration, setProductState,
}: {
  readonly actions: Pick<WorkbenchActions, "saveProductState">;
  readonly productState: WorkbenchProductState;
  readonly enabled: boolean;
  readonly dirty: boolean;
  readonly draftRecoveryToken: RefObject<string | undefined>;
  readonly loadGeneration: RefObject<number>;
  readonly setProductState: Dispatch<SetStateAction<WorkbenchProductState>>;
}) {
  return useCallback(async (): Promise<boolean> => {
    if (!enabled || !dirty) return true;
    // Navigation is a persistence boundary even when the quiet typing debounce
    // has not fired. A later edit must inherit this acknowledged base revision.
    const loadedGeneration = loadGeneration.current;
    const recoveryToken = draftRecoveryToken.current;
    const saved = await actions.saveProductState(productState);
    if (saved === undefined) return false;
    setProductState(current => loadedGeneration === loadGeneration.current
      && current.sessionId === saved.sessionId && current.revision < saved.revision
      ? { ...current, revision: saved.revision } : current);
    if (recoveryToken !== undefined) {
      acknowledgeDraftRecovery(window.sessionStorage, saved.sessionId, recoveryToken, saved.revision);
      if (draftRecoveryToken.current === recoveryToken) draftRecoveryToken.current = undefined;
    }
    return true;
  }, [actions, productState, enabled, dirty, draftRecoveryToken, loadGeneration, setProductState]);
}

export function useSessionRemoval(
  actions: Pick<WorkbenchActions, "archiveSession" | "deleteSession">,
  beginNavigation: () => number,
  navigationGeneration: RefObject<number>,
  persistDraft: () => Promise<boolean>,
) {
  const projection = useProjectionStore();
  const remove = useCallback(async (sessionId: string, mutation: () => Promise<boolean>, preserveDraft: boolean) => {
    if (sessionId !== projection.getSnapshot().selectedSessionId) return mutation();
    const generation = beginNavigation();
    if ((preserveDraft && !await persistDraft()) || generation !== navigationGeneration.current) return false;
    const accepted = await mutation();
    if (accepted && generation === navigationGeneration.current) {
      writeSessionNavigation(projection.getSnapshot().selectedSessionId, "replace");
    }
    return accepted;
  }, [beginNavigation, navigationGeneration, persistDraft, projection]);
  const archiveSession = useCallback(async (sessionId: string, archived: boolean) => {
    const archive = actions.archiveSession;
    if (archive === undefined) return false;
    if (!archived) return archive(sessionId, false);
    return remove(sessionId, () => archive(sessionId, true), true);
  }, [actions, remove]);
  const deleteSession = useCallback(async (sessionId: string) => {
    const removeSession = actions.deleteSession;
    if (removeSession === undefined) return false;
    return remove(sessionId, () => removeSession(sessionId), false);
  }, [actions, remove]);
  return { archiveSession, deleteSession };
}
