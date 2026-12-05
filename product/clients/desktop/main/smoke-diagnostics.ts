/** Collects visible product text across light DOM and open mechanical renderer roots. */
export function smokeRenderedTextExpression(): string {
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
    return document.body === null ? '' : collect(document.body);
  })()`;
}

export function boundedDiagnostic(value: string): string {
  return value.replace(/[\u0000-\u001f\u007f]/gu, " ").slice(0, 2_048);
}

export function reportNativeDiagnostic(scope: string, detail: string): void {
  process.stderr.write(`[longo:${scope}] ${boundedDiagnostic(detail)}\n`);
}
