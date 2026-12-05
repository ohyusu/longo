const SEMANTIC_VERSION = /^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/u;

export function allowPrereleaseUpdates(currentVersion: string): boolean {
  const match = SEMANTIC_VERSION.exec(currentVersion);
  return match !== null && match[1] !== undefined;
}
