import { smokeRenderedTextExpression } from "./smoke-diagnostics.js";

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

/** Samples the route, deferred Session Rail, and rendered transcript in a single Renderer turn. */
export function smokeProjectTaskRestorationExpression(sessionId: string, answer: string): string {
  const timeline = smokeRenderedTextExpression('[role="log"][data-timeline-scroll]');
  return `(() => {
    const expected = ${JSON.stringify(sessionId)};
    const route = new URL(location.href).searchParams.get('session');
    if (route !== expected) return route === null ? 'route missing' : 'different route';
    const rows = document.querySelectorAll('[data-session-selected="true"]');
    if (rows.length === 0) return 'selected row missing';
    if (rows.length > 1) return 'multiple selected rows';
    const row = rows[0];
    if (!(row instanceof HTMLElement) || !row.dataset.sessionId) return 'selected row identity missing';
    if (row.dataset.sessionId !== expected) return 'different selected row';
    if (row.dataset.sessionSwitching !== 'false') return 'selection unsettled';
    return ${timeline}.includes(${JSON.stringify(answer)}) ? 'restored' : 'transcript answer missing';
  })()`;
}
