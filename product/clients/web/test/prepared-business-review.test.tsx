import { afterEach, expect, test, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { PreparedOperationReview } from "@/product/session/prepared-operation-review";
import { SessionControlStore } from "@/product/session/session-control-store";
import { sessionObject, type SessionDocument } from "@ohyusu/longo-app-client/client";
import { intentStorage, sessionAuthority, sessionClient, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";

afterEach(cleanup);
const interactionRef = { turnRef: { sessionRef: { scope: turnTarget.scope, sessionId: turnTarget.sessionId }, turnId: turnTarget.turnId }, interactionId: "write-review" };
const preparedCallRef = `sha256:${"a".repeat(64)}`, preparedCallViewRef = `sha256:${"b".repeat(64)}`;
const finalInput = ' { "amount" : "10.00", "note" : "<img src=x onerror=alert(1)>" }\n';
const view: SessionDocument = {
  schema: "cfa.prepared-business-view/1", kind: "BUSINESS_QUERYABLE_WRITE", interactionRef, interactionRevision: "7", preparedCallRef,
  releaseRef: `sha256:${"c".repeat(64)}`, toolBindingId: "adjust-order",
  implementationArtifactRef: `sha256:${"d".repeat(64)}`, implementationEntrypoint: "example.OrderAdjustment", implementationAbi: "business-write-v1",
  target: { authorityId: "orders-authority", tenantId: "tenant-1", applicationId: "orders", accountId: "account-1",
    namespace: "production", kind: "order", resourceId: "order-42" },
  businessScope: "order-adjustments", businessKey: " 订单 42 ", intentDigest: `sha256:${"e".repeat(64)}`,
  finalInput, effectKind: "WRITE", recoveryKind: "QUERY_ORIGINAL_PERMANENT_RECEIPT",
  callExpiresAt: "2099-11-18T02:00:00Z", approvalDeadline: "2099-11-18T01:00:00Z",
};
const observed = { interaction: { interactionRef, revision: "7", state: "PENDING", preparedCallRef, preparedCallViewRef } };

test("business review shows the exact complete fixed target, original key and unformatted input without executing text", () => {
  const approve = vi.fn();
  const { container } = render(<ProductI18nProvider locale="zh-CN"><PreparedOperationReview
    review={{ interaction: observed, view: { ...view, privateBlob: "not-public-material" } }} busy={false} onApprove={approve} /></ProductI18nProvider>);
  expect(screen.getByRole("heading", { name: "拟议业务写入" })).toBeTruthy();
  for (const value of Object.values(sessionObject(view.target))) expect(screen.getByText(value as string)).toBeTruthy();
  expect(screen.getByLabelText("业务键（原文）").textContent).toBe(" 订单 42 ");
  expect(screen.getByLabelText("最终输入（原文）").textContent).toBe(finalInput);
  expect(screen.getByText(view.intentDigest as string)).toBeTruthy();
  expect(screen.queryByText("not-public-material")).toBeNull();
  expect(container.querySelector("img")).toBeNull();
  const button = screen.getByRole("button", { name: "批准本次原操作" }) as HTMLButtonElement;
  expect(button.disabled).toBe(true);
  fireEvent.click(screen.getByRole("checkbox"));
  fireEvent.click(button);
  expect(approve).toHaveBeenCalledTimes(1);
});

test("confirmed business review submits only the original prepared reference and exact interaction revision", async () => {
  const pending = turnObservation();
  const { client, methods } = sessionClient({
    turn: vi.fn(async () => ({ declaration: { ...pending, turn: { ...sessionObject(pending.turn), progress: { state: "WAITING", interactionRefs: [interactionRef] } } } })),
    interaction: vi.fn(async () => ({ declaration: observed })),
    preparedView: vi.fn(async () => ({ declaration: view })),
  });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), vi.fn());
  await store.select(turnTarget); await store.review(observed);
  const review = store.getSnapshot().reviews[0]!;
  render(<ProductI18nProvider locale="en-US"><PreparedOperationReview review={review} busy={false} onApprove={() => void store.approve(review)} /></ProductI18nProvider>);
  expect(methods.offer).not.toHaveBeenCalled();
  await act(async () => { fireEvent.click(screen.getByRole("checkbox")); fireEvent.click(screen.getByRole("button", { name: "Approve this original operation" })); });
  expect(methods.offer).toHaveBeenCalledTimes(1);
  const original = methods.offer.mock.calls[0]![0];
  expect(original).toMatchObject({ method: "interaction/respond", params: { ...turnTarget, interactionId: "write-review",
    request: { expectedRevision: "7", decision: { kind: "APPROVE", preparedCallRef } } } });
  expect(JSON.stringify(original)).not.toContain(preparedCallViewRef);
  expect(JSON.stringify(original)).not.toContain(finalInput);
});
