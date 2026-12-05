package io.github.ohyusu.longo.harness.session;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import java.util.*;
/** Immutable trusted Host target. The original access and its current authorization are borrowed, never closed here. */
public record ChildSessionTarget(ChildTargetRef ref,SessionAccess access,ParentScopeRef creationScope,
 CreateSessionRequest creationRequest,RunLimits expectedRunLimits) {
 /**
  * Validates the exact Host target descriptor while borrowing its original access.
  *
  * @param ref target identity and digest matching the creation scope, request, and expected limits
  * @param access borrowed Session access; this value never closes or authenticates it
  * @param creationScope Host-selected scope for original child creation
  * @param creationRequest original child creation request
  * @param expectedRunLimits exact Run limits included in the descriptor digest
  * @throws IllegalArgumentException if the descriptor digest does not match its fields
  */
 public ChildSessionTarget {Objects.requireNonNull(ref);Objects.requireNonNull(access);Objects.requireNonNull(creationScope);Objects.requireNonNull(creationRequest);Objects.requireNonNull(expectedRunLimits);if(!ref.bindingRef().equals(binding(ref.targetId(),creationScope,creationRequest,expectedRunLimits)))throw new IllegalArgumentException("Target descriptor digest mismatch");}
 /**
  * Builds the canonical descriptor for a trusted, borrowed child target.
  *
  * @param id opaque target identity
  * @param access borrowed original Session access
  * @param scope Host-selected child creation scope
  * @param creation original child creation request
  * @param limits expected Run limits bound into the descriptor
  * @return a target whose reference identifies those exact creation fields
  */
 public static ChildSessionTarget of(String id,SessionAccess access,ParentScopeRef scope,CreateSessionRequest creation,RunLimits limits){return new ChildSessionTarget(new ChildTargetRef(id,binding(id,scope,creation,limits)),access,scope,creation,limits);}
 static void requireMemoryDisabled(ParentScopeView view,ParentScopeRef expected){if(!view.scope().equals(expected.value())||view.supportedProfiles().isEmpty()||view.supportedProfiles().stream().anyMatch(p->p.guarantees().stream().anyMatch(g->g.id().startsWith("cfa.memory."))))throw new SessionCommandRejectedException("CHILD_MEMORY_UNSUPPORTED");}
 private static String binding(String id,ParentScopeRef scope,CreateSessionRequest request,RunLimits limits){
  var actor=new CommandIntentInput.IntentActor("cfa-host-descriptor","descriptor",CommandIntentInput.ActorKind.SERVICE);
  var create=LocalSessionAccess.createRequest(request);
  var bytes=CommandIntentCodec.encodeRequest(new CommandIntentInput.CreateSession(scope.value(),actor,create,Optional.empty()));
  return InternalMaterialCodec.encode(Map.of("schema","cfa.child-target/1","targetId",id,"creationScope",scope.value(),"creationRequestRef",bytes.digest(),"expectedRunLimits",SessionConfigurationCodec.limits(limits)),1048576).digest();
 }
 @Override public String toString(){return "ChildSessionTarget[redacted]";}
}
