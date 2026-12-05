import {
  productCopyByKey,
  type ProductI18n,
} from "@/product/i18n/product-i18n";
import {
  AppProtocolViolation,
  AppRemoteError,
  AppTransportClosed,
} from "@ohyusu/longo-app-client/client";
import { technicalFailureEvidence } from "@/product/errors/technical-evidence";

export interface StartupFailurePresentation {
  readonly message: string;
  readonly technicalEvidence: string;
}

export function startupFailurePresentation(
  failure: unknown,
  i18n: ProductI18n,
): StartupFailurePresentation {
  if (!(failure instanceof Error)) {
    return Object.freeze({
      message: i18n.t("startup.unknown"),
      technicalEvidence: "",
    });
  }
  const known = productCopyByKey(i18n, failure.message, "");
  const versionMismatch = failure instanceof AppProtocolViolation
    ? failure.reasonCode === "client.version-mismatch"
    : failure instanceof AppRemoteError
      && failure.reasonCode === "protocol.version-mismatch";
  const classified = versionMismatch
    ? i18n.t("startup.protocolMismatch")
    : failure instanceof AppTransportClosed
      ? i18n.t("startup.javaHostUnavailable")
      : "";
  return Object.freeze({
    message: known.length > 0
      ? known
      : classified.length > 0 ? classified : i18n.t("startup.safeRecoveryFailed"),
    technicalEvidence: technicalFailureEvidence(failure),
  });
}
