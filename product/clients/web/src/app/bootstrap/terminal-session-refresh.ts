export function startTerminalSessionRefresh<T>({
  refreshCatalogs,
  openSession,
  applyOpened,
}: {
  readonly refreshCatalogs: () => Promise<void>;
  readonly openSession?: () => Promise<T>;
  readonly applyOpened: (opened: T) => void;
}): {
  readonly catalogs: Promise<void>;
  readonly session?: Promise<void>;
} {
  const catalogs = refreshCatalogs();
  const session = openSession?.().then(applyOpened);
  return session === undefined ? { catalogs } : { catalogs, session };
}
