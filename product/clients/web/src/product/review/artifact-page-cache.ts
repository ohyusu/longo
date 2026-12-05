import type { TerminalArtifactPageView } from "@ohyusu/longo-app-client/artifact-viewer";

export const ARTIFACT_CACHE_MAX_PAGES = 16;
export const ARTIFACT_CACHE_MAX_TEXT_BYTES = 2 * 1_024 * 1_024;

/** Per-open-view resource cache. Eviction never changes Java Artifact evidence. */
export class ArtifactPageCache {
  private readonly pages = new Map<number, TerminalArtifactPageView>();
  private textBytes = 0;

  get size(): number { return this.pages.size; }
  get retainedTextBytes(): number { return this.textBytes; }

  get(index: number): TerminalArtifactPageView | undefined {
    const page = this.pages.get(index);
    if (page !== undefined) {
      this.pages.delete(index);
      this.pages.set(index, page);
    }
    return page;
  }

  set(index: number, page: TerminalArtifactPageView): void {
    const bytes = page.content.length * 2;
    if (bytes > ARTIFACT_CACHE_MAX_TEXT_BYTES) throw new Error("Artifact page exceeds the text cache budget");
    const existing = this.pages.get(index);
    if (existing !== undefined) this.textBytes -= existing.content.length * 2;
    this.pages.delete(index);
    this.pages.set(index, page);
    this.textBytes += bytes;
    while (this.pages.size > ARTIFACT_CACHE_MAX_PAGES || this.textBytes > ARTIFACT_CACHE_MAX_TEXT_BYTES) {
      const oldest = this.pages.entries().next().value;
      if (oldest === undefined) break;
      this.pages.delete(oldest[0]);
      this.textBytes -= oldest[1].content.length * 2;
    }
  }
}
