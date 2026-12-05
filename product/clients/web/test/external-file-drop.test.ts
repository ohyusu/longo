import { installExternalFileDropGuard } from "@/app/security/external-file-drop";
import { afterEach, describe, expect, test } from "vitest";

describe("external file drop guard", () => {
  let dispose: (() => void) | undefined;

  afterEach(() => {
    dispose?.();
    dispose = undefined;
  });

  test("cancels Chromium file navigation without swallowing the product event", () => {
    dispose = installExternalFileDropGuard();
    const observed: string[] = [];
    const surface = document.createElement("section");
    surface.addEventListener("drop", () => observed.push("surface"));
    document.body.append(surface);

    const event = fileDragEvent("drop");
    expect(surface.dispatchEvent(event)).toBe(false);
    expect(event.defaultPrevented).toBe(true);
    expect(observed).toEqual(["surface"]);
  });

  test("shows a forbidden cursor outside a Product-owned file target", () => {
    dispose = installExternalFileDropGuard();
    const event = fileDragEvent("dragover");
    window.dispatchEvent(event);

    expect(event.defaultPrevented).toBe(true);
    expect(event.dataTransfer?.dropEffect).toBe("none");
  });

  test("does not interfere with ordinary text drag payloads", () => {
    dispose = installExternalFileDropGuard();
    const event = dragEvent("drop", ["text/plain"]);
    window.dispatchEvent(event);

    expect(event.defaultPrevented).toBe(false);
  });
});

function fileDragEvent(type: "dragover" | "drop"): DragEvent {
  return dragEvent(type, ["Files"]);
}

function dragEvent(type: "dragover" | "drop", types: readonly string[]): DragEvent {
  const event = new Event(type, { bubbles: true, cancelable: true }) as DragEvent;
  const dataTransfer = { types, dropEffect: "copy" } as DataTransfer;
  Object.defineProperty(event, "dataTransfer", { value: dataTransfer });
  return event;
}
