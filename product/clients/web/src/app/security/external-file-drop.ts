/**
 * Prevents Chromium's default file-drop navigation for both the Browser Host
 * and Electron Renderer. Product surfaces may still handle the same event;
 * this guard cancels only the browser default and never reads file content.
 */
export function installExternalFileDropGuard(target: Window = window): () => void {
  const guard = (event: DragEvent) => {
    if (!hasFilePayload(event.dataTransfer)) return;
    event.preventDefault();
    if (event.type === "dragover" && event.dataTransfer !== null) {
      event.dataTransfer.dropEffect = "none";
    }
  };
  target.addEventListener("dragover", guard, { capture: true });
  target.addEventListener("drop", guard, { capture: true });
  return () => {
    target.removeEventListener("dragover", guard, { capture: true });
    target.removeEventListener("drop", guard, { capture: true });
  };
}

function hasFilePayload(transfer: DataTransfer | null): boolean {
  return transfer !== null && Array.from(transfer.types).includes("Files");
}
