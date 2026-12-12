/** Collects visible product text across light DOM and open mechanical renderer roots. */
export function smokeRenderedTextExpression(selector?: string): string {
  const root = selector === undefined ? "document.body" : `document.querySelector(${JSON.stringify(selector)})`;
  return `(() => {
    const collect = (root) => {
      // ShadowRoot is a DocumentFragment, not an HTMLElement. Reading only
      // HTMLElement.innerText silently drops settled renderer content.
      let text = root instanceof HTMLElement
        ? root.innerText
        : root instanceof ShadowRoot
          ? root.textContent ?? ''
          : '';
      // Include collapsed evidence only in bounded smoke diagnostics.
      for (const details of root.querySelectorAll('details:not([open])')) {
        text += '\\n[collapsed technical evidence] ' + (details.textContent ?? '');
      }
      for (const element of root.querySelectorAll('*')) {
        if (element.shadowRoot !== null) text += '\\n' + collect(element.shadowRoot);
      }
      return text;
    };
    const root = ${root};
    return root === null ? '' : collect(root);
  })()`;
}

export function boundedDiagnostic(value: string): string {
  return value.replace(/[\u0000-\u001f\u007f]/gu, " ").slice(0, 2_048);
}

export function reportNativeDiagnostic(scope: string, detail: string): void {
  process.stderr.write(`[longo:${scope}] ${boundedDiagnostic(detail)}\n`);
}

/** React's title request can precede its first commit and retained draft hydration. */
export const smokeStartupReadyExpression = `(() => {
  const main = document.querySelector('#root main');
  return main instanceof HTMLElement
    && (main.dataset.productStateReady === 'true'
      || main.dataset.productStateReady === undefined && main.querySelector('textarea#session-input') !== null)
    && getComputedStyle(main).visibility === 'visible'
    && main.getClientRects().length > 0;
})()`;

/** Keep navigation-relative durations separate from the Electron main-process clock. */
export const smokeStartupNavigationMetrics = Object.freeze([
  "renderer-navigation-response-end-ms",
  "renderer-navigation-dom-interactive-ms",
  "renderer-navigation-dom-content-loaded-ms",
  "renderer-navigation-load-end-ms",
  "renderer-navigation-visible-ms",
] as const);

/** Collect only numeric timing evidence from the same probe that observes readiness. */
export const smokeStartupObservationExpression = `(() => {
  if (!(${smokeStartupReadyExpression})) return null;
  try {
    const navigation = performance.getEntriesByType('navigation')[0];
    return {
      'renderer-navigation-response-end-ms': navigation?.responseEnd,
      'renderer-navigation-dom-interactive-ms': navigation?.domInteractive,
      'renderer-navigation-dom-content-loaded-ms': navigation?.domContentLoadedEventEnd,
      'renderer-navigation-load-end-ms': navigation?.loadEventEnd,
      'renderer-navigation-visible-ms': performance.now(),
    };
  } catch {
    // Missing timing support is not a failure to observe visible readiness.
    return {};
  }
})()`;

/** Read-only state captured after a packaged smoke times out. */
export const smokeReadinessExpression = `(() => ({
  completion: [...document.querySelectorAll('[data-task-completion]')].map((element) => ({
    outcome: element.getAttribute('data-task-completion'),
    readiness: element.getAttribute('data-completion-readiness'),
    presentation: element.getAttribute('data-completion-presentation'),
  })),
  recoveryButtons: [...document.querySelectorAll('button')]
    .filter((button) => /^(Continue task|继续任务)$/u.test(button.textContent?.trim() ?? ''))
    .map((button) => ({ visible: button instanceof HTMLElement && button.offsetParent !== null, disabled: button instanceof HTMLButtonElement && button.disabled })),
  timelineRecoveryActions: document.querySelectorAll('[data-timeline-recovery-action]').length,
  reviewSurface: document.querySelector('[data-review-surface]') !== null,
  composer: (() => {
    const editor = document.querySelector('[data-composer-input="true"][contenteditable="true"]');
    const selection = document.getSelection();
    return {
      ready: document.querySelector('main[data-product-state-ready="true"]') !== null,
      focusedDocument: document.hasFocus(),
      focusedEditor: editor !== null && document.activeElement === editor,
      characters: editor instanceof HTMLElement ? editor.innerText.trim().length : null,
      caretInEditor: editor !== null && selection !== null && selection.rangeCount === 1
        && selection.isCollapsed && editor.contains(selection.anchorNode),
    };
  })(),
}))()`;
