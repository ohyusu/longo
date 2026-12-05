import {
  INITIAL_ARTIFACT_DECODE_STATE, type ArtifactDecodeState, type ArtifactPageReadOptions,
  type ProjectedArtifactPage, type TerminalArtifactPageView,
} from "@ohyusu/longo-app-client/artifact-viewer";
import type { ArtifactRef } from "@ohyusu/longo-app-client/projection";
import { useCallback, useEffect, useRef, useState } from "react";
import { ArtifactPageCache } from "./artifact-page-cache";

export type ArtifactPageReader = (artifact: ArtifactRef, offset: number, state: ArtifactDecodeState,
  options?: ArtifactPageReadOptions) => Promise<ProjectedArtifactPage>;

export interface ArtifactViewerState {
  readonly artifact: ArtifactRef;
  readonly cache: ArtifactPageCache;
  readonly page: TerminalArtifactPageView | undefined;
  readonly selectedPage: number;
  readonly pageCount: number;
  readonly pageBytes: number;
  readonly frontier: number;
  readonly decodeState: ArtifactDecodeState;
  readonly firstBinaryPage: number | undefined;
  readonly endOfArtifact: boolean;
  readonly loading: boolean;
  readonly error: unknown;
  readonly failedPage: number;
  readonly failureOrigin: number;
}

export function useArtifactNavigation(scope: string, read: ArtifactPageReader) {
  const [viewer, setViewer] = useState<ArtifactViewerState>();
  const generation = useRef(0);
  const reading = useRef(false);
  const close = useCallback(() => { generation.current++; reading.current = false; setViewer(undefined); }, []);
  useEffect(() => {
    close();
    return () => { generation.current++; };
  }, [scope, close]);

  const load = useCallback(async (current: ArtifactViewerState, index: number) => {
    const cached = current.cache.get(index);
    if (cached !== undefined) {
      setViewer({ ...current, page: cached, selectedPage: index });
      return;
    }
    const request = ++generation.current;
    reading.current = true;
    setViewer({ ...current, loading: true, error: undefined });
    const append = index === current.pageCount;
    const offset = append ? current.frontier : index * current.pageBytes;
    const state = append ? current.decodeState : {
      carry: [], binary: current.firstBinaryPage !== undefined && index > current.firstBinaryPage,
    };
    try {
      const projected = current.pageCount === 0
        ? await read(current.artifact, offset, state)
        : await read(current.artifact, offset, state, { pageBytes: current.pageBytes, seek: !append });
      if (request !== generation.current) return;
      const count = projected.page.fetchedEndOffset - offset;
      if (projected.page.fetchedOffset !== offset || count < 0
        || (count === 0 && !projected.page.endOfArtifact)
        || (current.pageCount > 0 && (count > current.pageBytes
          || (!projected.page.endOfArtifact && count !== current.pageBytes)))) {
        throw new Error("Artifact page disagrees with the requested byte window");
      }
      current.cache.set(index, projected.page);
      setViewer({
        ...current, page: projected.page, selectedPage: index,
        pageCount: current.pageCount + (append ? 1 : 0),
        pageBytes: current.pageCount === 0 ? Math.max(1, count) : current.pageBytes,
        frontier: append ? projected.page.fetchedEndOffset : current.frontier,
        decodeState: append ? projected.state : current.decodeState,
        firstBinaryPage: current.firstBinaryPage ?? (projected.state.binary ? index : undefined),
        endOfArtifact: append ? projected.page.endOfArtifact : current.endOfArtifact,
        loading: false, error: undefined,
      });
    } catch (error) {
      if (request !== generation.current) return;
      setViewer({ ...current, loading: false, error, failedPage: index, failureOrigin: current.selectedPage });
    } finally {
      if (request === generation.current) reading.current = false;
    }
  }, [read]);

  const open = useCallback(async (artifact: ArtifactRef) => {
    generation.current++;
    await load({
      artifact, cache: new ArtifactPageCache(), page: undefined, selectedPage: 0,
      pageCount: 0, pageBytes: 0, frontier: 0, decodeState: INITIAL_ARTIFACT_DECODE_STATE,
      firstBinaryPage: undefined, endOfArtifact: false, loading: false, error: undefined,
      failedPage: 0, failureOrigin: 0,
    }, 0);
  }, [load]);
  const move = useCallback(async (delta: -1 | 1) => {
    if (viewer === undefined || viewer.loading || reading.current) return;
    const index = viewer.selectedPage + delta;
    if (index < 0 || index > viewer.pageCount || (index === viewer.pageCount && viewer.endOfArtifact)) return;
    await load(viewer, index);
  }, [load, viewer]);
  const retry = useCallback(async () => {
    if (viewer !== undefined && !viewer.loading && !reading.current && viewer.error !== undefined) {
      await load(viewer, viewer.failedPage);
    }
  }, [load, viewer]);
  return { viewer, open, close, move, retry };
}
