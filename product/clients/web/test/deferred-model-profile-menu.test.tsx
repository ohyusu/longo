import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ComponentProps } from "react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { DeferredModelProfileMenu } from "@/product/composer/deferred-model-profile-menu";
import type { ModelProfileMenu } from "@/product/composer/model-profile-menu";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-base-fixture";

const loading = vi.hoisted(() => ({ load: vi.fn() }));
vi.mock("@/product/composer/model-profile-menu-loader", () => ({ loadModelProfileMenu: loading.load }));

const profiles = createWorkbenchFixture().productHost.modelProfiles;
const loaded = {
  ModelProfileMenu: (props: ComponentProps<typeof ModelProfileMenu>) =>
    <div data-testid="loaded-model-menu" data-profile={props.selectedProfile.profileId}
      data-open={String(props.defaultOpen)} />,
};
beforeEach(() => { loading.load.mockReset(); });
afterEach(() => cleanup());

function menu(profileIndex = 0, onProfileChange = vi.fn()) {
  return <ProductI18nProvider locale="en-US">
    <DeferredModelProfileMenu profiles={profiles} selectedProfile={profiles[profileIndex]!}
      selectedProfileAvailable existingSession={false} onProfileChange={onProfileChange} />
  </ProductI18nProvider>;
}

test("failed activation retains the selected model and only an explicit retry loads the menu", async () => {
  const first = deferred<typeof loaded>();
  const retry = deferred<typeof loaded>();
  loading.load.mockReturnValueOnce(first.promise).mockReturnValueOnce(retry.promise);
  const onProfileChange = vi.fn();
  render(menu(0, onProfileChange));
  const trigger = screen.getByRole("button") as HTMLButtonElement;
  fireEvent.click(trigger);
  await waitFor(() => expect(loading.load).toHaveBeenCalledTimes(1));
  await act(async () => first.reject(new Error("Chunk temporarily unavailable")));
  expect((await screen.findByRole("alert")).textContent).toBe("Menu unavailable. Click to retry.");
  expect(screen.getByRole("button")).toBe(trigger);
  expect(trigger.disabled).toBe(false);
  expect(trigger.textContent).toContain("Flash");
  expect(onProfileChange).not.toHaveBeenCalled();
  fireEvent.pointerEnter(trigger);
  fireEvent.focus(trigger);
  expect(loading.load).toHaveBeenCalledTimes(1);
  fireEvent.click(trigger);
  await waitFor(() => expect(loading.load).toHaveBeenCalledTimes(2));
  await act(async () => retry.resolve(loaded));
  expect((await screen.findByTestId("loaded-model-menu")).getAttribute("data-profile")).toBe(profiles[0]!.profileId);
  expect(screen.getByTestId("loaded-model-menu").getAttribute("data-open")).toBe("true");
  expect(onProfileChange).not.toHaveBeenCalled();
});

test.each(["pointer", "focus"] as const)("a rejected %s preload does not prevent explicit activation", async (intent) => {
  const preload = deferred<typeof loaded>();
  loading.load.mockReturnValueOnce(preload.promise).mockResolvedValueOnce(loaded);
  render(menu());
  const trigger = screen.getByRole("button");
  if (intent === "pointer") fireEvent.pointerEnter(trigger);
  else fireEvent.focus(trigger);
  expect(loading.load).toHaveBeenCalledTimes(1);
  await act(async () => preload.reject(new Error("Preload unavailable")));
  expect(screen.queryByRole("alert")).toBeNull();
  expect(screen.getByRole("button")).toBe(trigger);
  fireEvent.click(trigger);
  expect(await screen.findByTestId("loaded-model-menu")).toBeTruthy();
  expect(loading.load).toHaveBeenCalledTimes(2);
});

test("a retired activation cannot mount a menu in a newly mounted owner", async () => {
  const original = deferred<typeof loaded>();
  loading.load.mockReturnValueOnce(original.promise).mockResolvedValueOnce(loaded);
  const view = render(menu(0));
  fireEvent.click(screen.getByRole("button"));
  await waitFor(() => expect(loading.load).toHaveBeenCalledTimes(1));
  view.unmount();
  const onProfileChange = vi.fn();
  render(menu(1, onProfileChange));
  const currentTrigger = screen.getByRole("button");
  await act(async () => original.resolve(loaded));
  expect(screen.queryByTestId("loaded-model-menu")).toBeNull();
  expect(screen.getByRole("button")).toBe(currentTrigger);
  fireEvent.click(currentTrigger);
  expect((await screen.findByTestId("loaded-model-menu")).getAttribute("data-profile")).toBe(profiles[1]!.profileId);
  expect(onProfileChange).not.toHaveBeenCalled();
});

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (cause: unknown) => void;
  const promise = new Promise<T>((accept, fail) => { resolve = accept; reject = fail; });
  return { promise, resolve, reject };
}
