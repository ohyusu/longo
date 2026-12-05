/** Minimal shape used to keep IPC authorization independently testable. */
export interface IpcSenderFacts {
  readonly senderId: number;
  readonly mainFrameId: number;
  readonly senderFrameId: number | undefined;
  readonly senderFrameUrl: string | undefined;
}

/**
 * Electron IPC is accepted only from the top-level, currently owned product
 * renderer. Origin checks alone are insufficient because a same-origin child
 * frame must not inherit the DesktopBridge authority.
 */
export function isTrustedIpcSender(
  facts: IpcSenderFacts,
  expectedWebContentsId: number,
  expectedOrigin: string,
): boolean {
  if (facts.senderId !== expectedWebContentsId
      || facts.senderFrameId === undefined
      || facts.senderFrameId !== facts.mainFrameId
      || facts.senderFrameUrl === undefined) {
    return false;
  }
  try {
    const actual = new URL(facts.senderFrameUrl);
    const expected = new URL(expectedOrigin);
    return actual.protocol === expected.protocol
      && actual.hostname === expected.hostname
      && actual.port === expected.port
      && actual.username === ""
      && actual.password === "";
  } catch {
    return false;
  }
}
