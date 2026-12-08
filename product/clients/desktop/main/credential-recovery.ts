import { DesktopCredentialStoreAccessError } from "./secure-credential-store.js";

/** Gives a failed active credential one explicit settings action, then retries once. */
export async function launchWithCredentialRecovery<T>(
  launch: () => Promise<T>,
  recover: (failure: DesktopCredentialStoreAccessError) => Promise<boolean>,
  retry = launch,
): Promise<T | undefined> {
  try {
    return await launch();
  } catch (cause) {
    if (!(cause instanceof DesktopCredentialStoreAccessError)) throw cause;
    if (!await recover(cause)) return undefined;
    return retry();
  }
}
