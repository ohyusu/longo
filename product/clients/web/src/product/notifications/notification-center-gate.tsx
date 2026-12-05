import type { ProductNoticeStore } from "./product-notice-store";
import { NotificationCenter } from "./notification-center";

/** The formal error entrance must already be available when a feature load fails. */
export function NotificationCenterGate({ store }: { readonly store: ProductNoticeStore }) {
  return <NotificationCenter store={store} />;
}
