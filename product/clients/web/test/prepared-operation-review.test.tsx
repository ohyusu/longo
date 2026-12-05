import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { resolve } from "node:path";
import { readFileSync } from "node:fs";
import { afterEach, expect, test, vi } from "vitest";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { PreparedOperationReview } from "@/product/session/prepared-operation-review";
import { sessionObject } from "@ohyusu/longo-app-client/client";
afterEach(cleanup);
test("exact public file states are visible and approval requires an explicit confirmation", () => {
  const view = sessionObject(JSON.parse(readFileSync(resolve(process.cwd(), "../../../longo-protocol/src/test/resources/approval-material/workspace-mutation.json"), "utf8")));
  // Display-only clock fixture; real request association and digest checks are covered by the consumer tests.
  const display = { ...view, approvalDeadline: "2099-11-30T00:00:00Z", privateBlob: "must-never-be-displayed" };
  const interaction = { interaction: { state: "PENDING", preparedCallViewRef: `sha256:${"f".repeat(64)}` } };
  const approve = vi.fn(); render(<ProductI18nProvider locale="en-US"><PreparedOperationReview review={{ interaction, view: display }} busy={false} onApprove={approve} /></ProductI18nProvider>);
  expect(screen.getByText("src/App.java")).toBeTruthy(); expect(screen.getByText("Absent")).toBeTruthy();
  expect(screen.getByText("Regular file · 12 bytes")).toBeTruthy();
  expect(screen.queryByText("must-never-be-displayed")).toBeNull();
  const button = screen.getByRole("button", { name: "Approve this original operation" });
  expect((button as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(screen.getByRole("checkbox")); fireEvent.click(button); expect(approve).toHaveBeenCalledTimes(1);
});
