/**
 * Pierre counts cached AST render results, not bytes. Keep this explicit so a
 * memory-size-looking value cannot silently turn into millions of retained entries.
 */
export const PIERRE_AST_CACHE_ENTRIES = 100;

/** Larger sides retain their full numbered diff and review actions without per-token styling. */
export const PIERRE_MAX_TOKENIZED_LINES = 2_000;

/**
 * Longo renders one review surface at a time. Two workers preserve parallel
 * highlighting without multiplying Shiki/WASM memory on high-core developer machines.
 */
export const PIERRE_DIFF_WORKERS = 2;

/**
 * Starting the Shiki/WASM worker pool costs more than rendering a small review
 * hunk locally and introduces an avoidable cold-start settlement boundary.
 * Large patches still leave the main thread; normal focused edits render
 * synchronously so the review surface is immediately usable.
 */
export const PIERRE_WORKER_PATCH_BYTES = 16 * 1024;
export const PIERRE_WORKER_PATCH_LINES = 240;

export function shouldUsePierreWorker(patch: string): boolean {
  if (patch.length >= PIERRE_WORKER_PATCH_BYTES) return true;
  let lines = 1;
  for (let index = 0; index < patch.length; index += 1) {
    if (patch.charCodeAt(index) !== 10) continue;
    lines += 1;
    if (lines >= PIERRE_WORKER_PATCH_LINES) return true;
  }
  return false;
}
