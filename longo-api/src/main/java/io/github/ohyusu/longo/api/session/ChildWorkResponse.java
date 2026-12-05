package io.github.ohyusu.longo.api.session;
import java.time.Instant;
import java.util.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
/**
 * One original parent-authority observation. Delivery and selection into a provider Step are separate facts.
 *
 * <p>The {@code deadline} bounds admission and the parent's first acceptance of a complete,
 * validated delivery. An eligible delivery must have been accepted strictly before this cutoff;
 * later collection does not resample that fact. Earlier limits on the original collect or parent
 * execution also apply.
 *
 * <p>Complete late deliveries remain visible as evidence for explicit settlement. A timely
 * delivery may be collected after its work cutoff while current parent authority remains valid.
 * The {@code admissionClosed} projection describes current admission, not historical delivery
 * eligibility or permission to execute a new operation.
 */
public record ChildWorkResponse(ReadCut readCut,TurnRef parentTurn,CommandRef workCommand,CommandRef linkCommand,
 long goalRevision,long workRevision,ChildTargetRef target,Instant deadline,CommandLookupRef createLookup,
 Optional<CommandReceipt> creation,Optional<CommandLookupRef> submitLookup,Optional<CommandReceipt> submission,
 Optional<SessionConfiguration> configuration,Optional<Delivery> delivery,Optional<Settlement> settlement,
 Optional<Adoption> adoption,Optional<String> failureCode,boolean admissionClosed) {
 /**
  * Validates one parent-authority observation and its original child bindings.
  * The cut must cover the work revision. A selected adoption requires the original
  * delivery and cannot coexist with failure settlement.
  *
  * @param readCut parent-authority read cut covering this observation
  * @param parentTurn original parent Turn
  * @param workCommand original child-work command in the parent scope
  * @param linkCommand original parent link command
  * @param goalRevision positive original goal revision
  * @param workRevision positive child-work revision covered by the cut
  * @param target original child destination reference
  * @param deadline microsecond-aligned original work cutoff
  * @param createLookup original child creation lookup
  * @param creation optional original CREATE_SESSION receipt
  * @param submitLookup optional submit lookup bound to the created child
  * @param submission optional original SUBMIT receipt for that child
  * @param configuration optional configuration of the same created child
  * @param delivery optional delivery from the original submitted child Turn
  * @param settlement optional explicit failure settlement in the parent scope
  * @param adoption optional original selection of the delivered result
  * @param failureCode optional opaque failure code
  * @param admissionClosed whether current admission is closed, independent of historical delivery eligibility
  * @throws IllegalArgumentException if identities, receipt kinds, coordinates, or association constraints disagree
  */
 public ChildWorkResponse {
  Objects.requireNonNull(readCut);Objects.requireNonNull(parentTurn);Objects.requireNonNull(workCommand);Objects.requireNonNull(linkCommand);
  WireScalars.positiveCount(goalRevision,"goalRevision");WireScalars.positiveCount(workRevision,"workRevision");Objects.requireNonNull(target);WireScalars.microInstant(deadline);Objects.requireNonNull(createLookup);
  creation=Objects.requireNonNull(creation);submitLookup=Objects.requireNonNull(submitLookup);submission=Objects.requireNonNull(submission);configuration=Objects.requireNonNull(configuration);delivery=Objects.requireNonNull(delivery);settlement=Objects.requireNonNull(settlement);adoption=Objects.requireNonNull(adoption);failureCode=Objects.requireNonNull(failureCode).map(v->WireScalars.opaqueRef(v,"failureCode"));
  if(!parentTurn.sessionRef().scope().equals(workCommand.scope())||!workCommand.scope().equals(linkCommand.scope())||!readCut.scope().equals(workCommand.scope()))throw new IllegalArgumentException("Child work authority mismatch");
  creation.ifPresent(v->{if(v.kind()!=CommandReceipt.Kind.CREATE_SESSION)throw new IllegalArgumentException("Child creation receipt kind");});
  submission.ifPresent(v->{if(v.kind()!=CommandReceipt.Kind.SUBMIT)throw new IllegalArgumentException("Child submission receipt kind");});
  if(workRevision>readCut.revision())throw new IllegalArgumentException("Child work cut is not covered");
  if(creation.isPresent()&&!creation.get().commandRef().scope().equals(createLookup.scope()))throw new IllegalArgumentException("Child creation lookup mismatch");
  if((submitLookup.isPresent()||submission.isPresent()||configuration.isPresent())&&creation.isEmpty())throw new IllegalArgumentException("Child binding without original creation");
  if(creation.isPresent()){
   SessionRef child=((CommandReceipt.SessionCreated)creation.get().result()).sessionRef();
   if(submitLookup.isPresent()&&!submitLookup.get().scope().equals(child.scope()))throw new IllegalArgumentException("Child submit lookup mismatch");
   if(configuration.isPresent()&&!configuration.get().sessionRef().equals(child))throw new IllegalArgumentException("Child configuration mismatch");
   if(submission.isPresent()&&(submitLookup.isEmpty()||!submission.get().commandRef().scope().equals(submitLookup.get().scope())||!((CommandReceipt.TurnAccepted)submission.get().result()).turnRef().sessionRef().equals(child)))throw new IllegalArgumentException("Child submission identity mismatch");
  }
  if(delivery.isPresent()&&(submission.isEmpty()||!delivery.get().source().turn().turnRef().equals(((CommandReceipt.TurnAccepted)submission.get().result()).turnRef())))throw new IllegalArgumentException("Child delivery identity mismatch");
  if(settlement.isPresent()&&!settlement.get().command().scope().equals(parentTurn.sessionRef().scope()))throw new IllegalArgumentException("Child settlement scope mismatch");
  if(adoption.isPresent()&&(delivery.isEmpty()||settlement.isPresent()))throw new IllegalArgumentException("Child adoption lacks original delivery");
 }
 /**
  * Immutable terminal source with its complete declared collection, including UNKNOWN effects.
  * PARTIAL source coverage does not permit dropping items from that collection.
  * These consistency checks grant no authority or external-effect guarantee.
  */
 public record Delivery(TurnResponse source,List<OutputRef> outputs,List<EffectObservation> effects,String text,String deliveryRef) {
  /**
   * Copies the complete declared output and effect collections of a terminal child source.
   * Effect classifications, including UNKNOWN and in-flight entries, must reproduce
   * the source summary; partial source coverage does not authorize dropping members.
   *
   * @param source original terminal Turn observation
   * @param outputs complete declared output membership, at most 4096 distinct output identities
   * @param effects complete declared effect membership, at most 4096 distinct operations
   * @param text delivered text, at most 1048576 code units
   * @param deliveryRef digest identifying the original delivery material
   * @throws IllegalArgumentException if bounds, terminal state, membership, or effect summary checks fail
   */
  public Delivery {
   Objects.requireNonNull(source);
   outputs=List.copyOf(outputs);
   effects=List.copyOf(effects);
   Objects.requireNonNull(text);
   deliveryRef=WireScalars.digest(deliveryRef,"deliveryRef");
   if(source.turn().progress().state()!=TurnView.Progress.State.TERMINAL
           ||outputs.size()>4096||effects.size()>4096||text.length()>1048576)
    throw new IllegalArgumentException("Child delivery bound");
   if(outputs.stream().map(OutputRef::outputId).distinct().count()!=outputs.size()
           ||source.turn().outputs().count()!=outputs.size())
    throw new IllegalArgumentException("Child delivery membership mismatch");
   Set<OperationRef> operations=new HashSet<>();
   long applied=0,notApplied=0,unknown=0,pending=0;
   for(var effect:effects) {
    if(!operations.add(effect.operationRef())
            ||!effect.operationRef().scope().equals(source.turn().turnRef().sessionRef().scope())
            ||effect.revision()>source.readCut().revision())
     throw new IllegalArgumentException("Child effect source mismatch");
    switch(effect.effectKnowledge()) {
     case APPLIED -> applied++;
     case NOT_APPLIED -> notApplied++;
     case UNKNOWN -> {
      if(effect.dispatchKnowledge()==EffectObservation.DispatchKnowledge.IN_FLIGHT)pending++;
      else unknown++;
     }
    }
   }
   var summary=source.turn().effects();
   if(summary.knownApplied()!=applied||summary.knownNotApplied()!=notApplied
           ||summary.unknown()!=unknown||summary.pending()!=pending)
    throw new IllegalArgumentException("Child effect collection mismatch");
  }
  @Override public String toString(){return "ChildDelivery[redacted]";}
 }
 /** Explicit failure cleanup, never an adoption or a claim that external work stopped. */
 public record Settlement(CommandRef command,ChildSettlementRequest.Disposition disposition,String reasonCode,Instant at) {
  /**
   * Records explicit failure cleanup without claiming adoption or physical stopping.
   *
   * @param command original settlement command
   * @param disposition declared failure disposition
   * @param reasonCode opaque reason code
   * @param at microsecond-aligned settlement time
   * @throws IllegalArgumentException if the reason code or timestamp is invalid
   */
  public Settlement {Objects.requireNonNull(command);Objects.requireNonNull(disposition);reasonCode=WireScalars.opaqueRef(reasonCode,"reasonCode");WireScalars.microInstant(at);}
  @Override public String toString(){return "ChildSettlement[redacted]";}
 }
 /** The coordinate domain is explicit: a Session entry is not a Run transcript index. */
 public sealed interface HistoryPosition permits SessionEntry,RunTranscript {}
 /** Original Session authority's committed entry sequence. */
 public record SessionEntry(long sequence) implements HistoryPosition {
  /**
   * Identifies an original committed Session entry.
   *
   * @param sequence positive entry sequence in the Session history domain
   * @throws IllegalArgumentException if the sequence is not positive
   */
  public SessionEntry {WireScalars.positiveCount(sequence,"sequence");}
 }
 /** One-based position in this adoption's original Run causal transcript, not a Session head. */
 public record RunTranscript(long messageIndex) implements HistoryPosition {
  /**
   * Identifies a position in the adoption's original Run transcript.
   *
   * @param messageIndex positive one-based transcript position, not a Session history head
   * @throws IllegalArgumentException if the position is not positive
   */
  public RunTranscript {WireScalars.positiveCount(messageIndex,"messageIndex");}
 }
 /**
  * Original committed Tool result selected verbatim into one subsequent original provider Step.
  * This immutable selection records the qualified input decision. It does not prove that a
  * Durable host accepted the materialization into its Run state or invoked the Provider.
  * Cancellation does not erase this selection, and it grants no authority for a new invocation.
  */
 public record Adoption(String runId,String callId,String messageId,HistoryPosition historyPosition,String stepRef,Instant at) {
  /**
   * Records the immutable selection into one original provider Step.
   * This declaration alone does not prove that the host materialized or invoked that Step.
   *
   * @param runId opaque original Run identity
   * @param callId opaque original logical-call identity
   * @param messageId opaque selected message identity
   * @param historyPosition original position with an explicit history coordinate domain
   * @param stepRef opaque original provider Step reference
   * @param at microsecond-aligned selection time
   * @throws IllegalArgumentException if an identity or timestamp is invalid
   */
  public Adoption {runId=WireScalars.opaqueRef(runId,"runId");callId=WireScalars.opaqueRef(callId,"callId");messageId=WireScalars.opaqueRef(messageId,"messageId");Objects.requireNonNull(historyPosition);stepRef=WireScalars.opaqueRef(stepRef,"stepRef");WireScalars.microInstant(at);}
  @Override public String toString(){return "ChildAdoption[redacted]";}
 }
 @Override public String toString(){return "ChildWorkResponse[redacted]";}
}
