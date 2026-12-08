import type { WebContents } from "electron";

/** Content-free native-input observations for the disposable Desktop fixture. */
const observeSmokeComposerInput = `(editor => {
  const events = [];
  window.__longoComposerInput = events;
  const record = (event) => {
    if (events.length >= 24) return;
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
})(editor)`;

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

/** Wait for Lexical to receive the owned selection before issuing one browser edit. */
export async function enterSmokeComposerText(contents: WebContents, text: string, action: string): Promise<void> {
  const result = await contents.executeJavaScript(`(async () => {
    const selector = 'main[data-product-state-ready="true"] [data-composer-draft-identity^="new:"] [data-composer-input="true"][contenteditable="true"]';
    const expected = ${JSON.stringify(text)};
    const pause = () => new Promise(resolve => setTimeout(resolve, 50));
    const ownsCaret = root => root && root.isConnected && document.activeElement === root
      && document.getSelection()?.isCollapsed && root.contains(document.getSelection()?.anchorNode);
    let bound, selected, reason = 'editor', attempts = 0;
    const onSelection = event => {
      selected = event.isTrusted && ownsCaret(bound) ? bound : undefined;
    };
    document.addEventListener('selectionchange', onSelection);
    try {
      const deadline = performance.now() + 15000;
      while (performance.now() < deadline) {
        const roots = document.querySelectorAll(selector);
        const editor = roots.length === 1 ? roots[0] : null;
        if (!(editor instanceof HTMLElement) || !editor.isContentEditable || !document.hasFocus()
            || editor.closest('[inert]') || editor.innerText.trim() !== '') {
          bound = selected = undefined;
          reason = 'editor';
        } else if (editor !== bound || !ownsCaret(editor)) {
          bound = editor;
          selected = undefined;
          editor.focus();
          const selection = document.getSelection();
          // Rebind even an already-collapsed DOM range so Lexical observes a fresh selectionchange.
          selection.removeAllRanges();
          selection.collapse(editor.firstElementChild ?? editor, 0);
          reason = 'selectionchange';
        } else if (selected === editor) {
          reason = 'command-disabled';
          if (document.queryCommandEnabled('insertText')) {
            ${observeSmokeComposerInput};
            attempts++;
            if (!document.execCommand('insertText', false, expected)) return {reason: 'command-rejected', attempts};
            // A transient browser edit can be reconciled away. Verify after the app processes input.
            const settleBy = performance.now() + 15000;
            do {
              await pause();
              if (document.querySelector(selector) === editor && editor.innerText === expected
                  && window.__longoComposerInput.some(e => e.trusted && e.inComposer && (e.type === 'beforeinput' || e.type === 'input'))) {
                return {reason: 'verified', attempts};
              }
            } while (performance.now() < settleBy);
            return {reason: 'accepted-without-trusted-draft', attempts};
          }
        }
        await pause();
      }
      return {reason, attempts, selectionSeen: !!selected, caretInEditor: !!ownsCaret(bound),
        firstChild: bound?.firstElementChild?.tagName ?? null, hasLayout: !!bound?.getClientRects().length,
        commandEnabled: document.queryCommandEnabled('insertText')};
    } finally {
      document.removeEventListener('selectionchange', onSelection);
    }
  })()`, true);
  if (result.reason !== "verified") {
    throw new Error(`${action} Composer input failed ${JSON.stringify(result)}`);
  }
}
