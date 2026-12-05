export const REQUIRED_BUN_VERSION = "1.3.14";

export function verifyBunVersion(actualVersion = process.versions.bun ?? "unavailable"): void {
  if (actualVersion === REQUIRED_BUN_VERSION) return;
  throw new Error(
    `Longo Code requires Bun ${REQUIRED_BUN_VERSION}; received ${actualVersion}. `
      + `Run this command with Bun ${REQUIRED_BUN_VERSION} before any build or smoke work.`,
  );
}

if (import.meta.main) verifyBunVersion();
