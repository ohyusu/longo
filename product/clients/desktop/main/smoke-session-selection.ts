/** Renderer-side sampling only: a selected DOM row is not evidence of a paint. */
export function smokeSessionSelectionExpression(targetSessionId: string, action: string): string {
  return `(() => new Promise((resolve, reject) => {
    const target = ${JSON.stringify(targetSessionId)};
    const action = ${JSON.stringify(action)};
    const startedAt = performance.now();
    let active = true;
    let animationFrame;
    let afterFrame;
    const rowForTarget = () => [...document.querySelectorAll('[data-session-id]')].find((row) =>
      row instanceof HTMLElement && row.dataset.sessionId === target);
    const settled = () => {
      const row = rowForTarget();
      return row instanceof HTMLElement && row.dataset.sessionSelected === 'true'
        && row.dataset.sessionSwitching !== 'true';
    };
    const finish = (error) => {
      if (!active) return;
      active = false;
      window.clearTimeout(deadline);
      window.clearTimeout(afterFrame);
      cancelAnimationFrame(animationFrame);
      if (error) reject(error);
      else resolve(performance.now() - startedAt);
    };
    const deadline = window.setTimeout(() => finish(new Error(action + ' did not paint within 15000ms: '
      + JSON.stringify({ selected: settled(), visibility: document.visibilityState,
        focused: document.hasFocus(), elapsed: performance.now() - startedAt }))), 15000);
    const observePaint = () => {
      if (!active) return;
      if (!settled()) {
        animationFrame = requestAnimationFrame(observePaint);
        return;
      }
      // Observe the task immediately after a frame with the exact selection.
      afterFrame = window.setTimeout(() => {
        if (!active) return;
        if (settled()) finish();
        else animationFrame = requestAnimationFrame(observePaint);
      }, 0);
    };
    try {
      const trigger = rowForTarget()?.querySelector('button');
      if (!(trigger instanceof HTMLButtonElement) || trigger.disabled) {
        finish(new Error(action + ' target is not actionable'));
        return;
      }
      trigger.click();
      animationFrame = requestAnimationFrame(observePaint);
    } catch (error) {
      finish(error);
    }
  }))()`;
}
