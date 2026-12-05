import type { AppErrorReason } from "../../protocol/generated/app-protocol.js";

export class AppProtocolViolation extends Error {
  readonly reasonCode: string;

  constructor(reasonCode: string, message: string, options?: ErrorOptions) {
    super(message, options);
    this.name = "AppProtocolViolation";
    this.reasonCode = reasonCode;
  }
}

export class AppRemoteError extends Error {
  readonly requestId: string | null;
  readonly rpcCode: number;
  readonly reasonCode: AppErrorReason;

  constructor(
    requestId: string | null,
    rpcCode: number,
    reasonCode: AppErrorReason,
    message: string,
  ) {
    super(message);
    this.name = "AppRemoteError";
    this.requestId = requestId;
    this.rpcCode = rpcCode;
    this.reasonCode = reasonCode;
  }
}

export class AppTransportClosed extends Error {
  constructor(message: string, options?: ErrorOptions) {
    super(message, options);
    this.name = "AppTransportClosed";
  }
}

/** A local admission rejection proving that no bytes of this request were sent. */
export class AppRequestNotSent extends Error {
  constructor(message: string) {
    super(message);
    this.name = "AppRequestNotSent";
  }
}
