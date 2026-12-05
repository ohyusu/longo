package io.github.ohyusu.longo.api.session;
import io.github.ohyusu.longo.api.wire.WireScalars;
/** Exact Host-approved target descriptor; possession grants no authority. */
public record ChildTargetRef(String targetId, String bindingRef) {
 /**
  * Validates the opaque target identity and immutable binding digest without granting access.
  *
  * @param targetId Host-assigned opaque target identifier
  * @param bindingRef SHA-256 digest of the exact target binding
  * @throws IllegalArgumentException if either identifier is malformed
  */
 public ChildTargetRef { targetId=WireScalars.opaqueRef(targetId,"targetId"); bindingRef=WireScalars.digest(bindingRef,"bindingRef"); }
 @Override public String toString(){return "ChildTargetRef[redacted]";}
}
