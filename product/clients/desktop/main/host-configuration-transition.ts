import type { PlatformResult } from "@ohyusu/longo-app-client/platform";

/**
 * Changes Host configuration only after its old admission owner has stopped.
 * The replacement must read the changed configuration before success returns.
 */
export async function runHostConfigurationTransition({
  stop,
  change,
  restart,
}: {
  readonly stop: () => Promise<PlatformResult<void>>;
  readonly change: () => Promise<PlatformResult<void>>;
  readonly restart: () => Promise<PlatformResult<void>>;
}): Promise<PlatformResult<void>> {
  const stopped = await stop();
  if (!stopped.supported) return stopped;
  let changed: PlatformResult<void>;
  try {
    changed = await change();
  } catch (cause) {
    await restart();
    throw cause;
  }
  const restarted = await restart();
  return restarted.supported ? changed : restarted;
}
/** Releases the exact owner only after its physical resources have stopped. */
export async function stopHostOwner<Owner>({
  owner,
  currentOwner,
  stop,
  releaseOwner,
}: {
  readonly owner: Owner;
  readonly currentOwner: () => Owner | undefined;
  readonly stop: (owner: Owner) => Promise<void>;
  readonly releaseOwner: () => void;
}): Promise<void> {
  await stop(owner);
  if (currentOwner() === owner) releaseOwner();
}
