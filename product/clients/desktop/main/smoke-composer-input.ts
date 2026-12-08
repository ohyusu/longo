import type { WebContents } from "electron";

/** Content-free native-input observations for the disposable Desktop fixture. */
export const observeSmokeComposerInput = `(() => {
  const events = [];
  window.__longoComposerInput = events;
  const record = (event) => {
    if (events.length >= 24) return;
    const editor = document.querySelector('[data-composer-input="true"]');
    const button = document.querySelector('button[data-composer-action]');
    events.push({ type: event.type, key: event.key === 'Enter' ? 'Enter' : undefined,
      trusted: event.isTrusted, inComposer: editor !== null && editor.contains(event.target),
      composing: event.isComposing, inputType: event.inputType,
      editorFocused: document.activeElement === editor,
      textLength: editor?.innerText.length ?? 0, disabled: button?.disabled,
      prevented: event.defaultPrevented, time: Math.round(performance.now()) });
  };
  for (const name of ['beforeinput', 'input', 'compositionstart', 'compositionend', 'keydown', 'keyup']) {
    document.addEventListener(name, record, true);
  }
})()`;

export const readSmokeComposerInput = `JSON.stringify(window.__longoComposerInput ?? [])`;

export async function sendSmokeComposerEnter(contents: WebContents): Promise<void> {
  const client = contents.debugger;
  client.attach("1.3");
  try {
    const enter = { key: "Enter", code: "Enter", windowsVirtualKeyCode: 13 };
    await client.sendCommand("Input.dispatchKeyEvent", { ...enter, type: "keyDown", text: "\r" });
    await client.sendCommand("Input.dispatchKeyEvent", { ...enter, type: "keyUp" });
  } finally {
    if (client.isAttached()) client.detach();
  }
}
