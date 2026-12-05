import { render, screen } from "@testing-library/react";
import { describe, expect, test } from "vitest";
import { NotificationCenter } from "@/product/notifications/notification-center";
import { ProductNoticeStore } from "@/product/notifications/product-notice-store";

describe("NotificationCenter product failure language", () => {
  test("shows localized guidance and keeps diagnostics out of the notification body", () => {
    const store = new ProductNoticeStore();
    store.push({
      title: "",
      titleCopy: { key: "notification.productStateRestore" },
      detail: "The runtime could not complete the request",
      detailCopy: { key: "notification.operationIncomplete" },
      tone: "warning",
    });
    render(<NotificationCenter store={store} />);

    expect(screen.getByText("偏好或任务草稿未能恢复")).toBeTruthy();
    expect(screen.getByText("无法确认这项操作已完成。请核对当前状态和相关记录后再决定下一步。")).toBeTruthy();
    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText("The runtime could not complete the request")).toBeNull();
  });
});
