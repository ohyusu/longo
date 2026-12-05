import type { ProjectionCopyRef } from "@ohyusu/longo-app-client/projection";

export interface ProductNotice {
  readonly id: string;
  readonly title: string;
  readonly titleCopy?: ProjectionCopyRef;
  readonly detail: string;
  readonly detailCopy?: ProjectionCopyRef;
  readonly tone: "neutral" | "warning" | "danger";
}

export class ProductNoticeStore {
  private value: readonly ProductNotice[] = Object.freeze([]);
  private readonly listeners = new Set<() => void>();

  readonly getSnapshot = (): readonly ProductNotice[] => this.value;

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  push(notice: Omit<ProductNotice, "id">): void {
    const duplicate = this.value.find(
      (candidate) => candidate.title === notice.title
        && candidate.titleCopy?.key === notice.titleCopy?.key
        && candidate.detail === notice.detail
        && candidate.detailCopy?.key === notice.detailCopy?.key,
    );
    const incoming = Object.freeze({
      ...notice,
      id: duplicate?.id ?? crypto.randomUUID(),
    });
    this.publish(Object.freeze([
      incoming,
      ...this.value.filter((candidate) => candidate.id !== incoming.id),
    ].slice(0, 3)));
  }

  dismiss(id: string): void {
    this.publish(Object.freeze(this.value.filter((notice) => notice.id !== id)));
  }

  private publish(value: readonly ProductNotice[]): void {
    this.value = value;
    for (const listener of this.listeners) listener();
  }
}
