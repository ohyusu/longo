package io.github.ohyusu.longo.durable.context;

import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.*;
import com.alibaba.compileflow.durable.api.effect.*;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import io.github.ohyusu.longo.durable.context.ContextNativeTestScope;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DurableContextProcessActionsTest {
 static final String RUN="00000000-0000-0000-0000-000000000001";
 static final String OTHER="00000000-0000-0000-0000-000000000002";
 static final String LOAD="00000000-0000-0000-0000-000000000010";
 static final String READ="00000000-0000-0000-0000-000000000011";
 static final String RECORD="00000000-0000-0000-0000-000000000012";
 static final Instant NOW=Instant.parse("2026-10-28T00:00:00Z");
 static final Origin ORIGIN=new Origin(1,RUN,"a".repeat(64),NOW.plusSeconds(90));
 static final Work WORK=new Work("work-1","b".repeat(64),NOW.plusSeconds(60),null);
 final TestEvidenceStore store=new TestEvidenceStore();
 final FakeAuthority authority=new FakeAuthority();
 final DurableContextProcessActions actions=actions(NOW);
 DurableContextProcessActions actions(Instant at){return new DurableContextProcessActions(authority,store,Clock.fixed(at,ZoneOffset.UTC));}
 DurableContextContinuation readInput(){var initial=actions.initial(ORIGIN);return ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));}

 @Test void onlyNativeSameRunAuthorityCanSelectOrRead(){
  var initial=actions.initial(ORIGIN);
  assertThatThrownBy(()->actions.load(initial,LOAD)).hasMessageContaining("native Effect");
  assertThatThrownBy(()->ContextNativeTestScope.run(OTHER,LOAD,()->actions.load(initial,LOAD))).hasMessageContaining("another native Run");
  var selected=readInput();
  assertThatThrownBy(()->actions.dispatch(selected,READ)).hasMessageContaining("native Effect");
  assertThat(authority.dispatches.get()).isZero();
 }
 @Test void originalLoadChoiceWinsBeforeNewAuthorityAndTime(){
  var initial=actions.initial(ORIGIN);var selected=readInput();authority.selection=new Selection(SelectionKind.CLOSED,null,"e".repeat(64));
  assertThat(actions(NOW.plusSeconds(200)).load(initial,LOAD)).isEqualTo(selected);
  assertThat(authority.loads.get()).isEqualTo(1);
 }
 @Test void confirmedReadWinsAfterDeadlineAndDoesNotDispatchAgain(){
  var selected=readInput();var result=ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  assertThat(result.route()).isEqualTo("RECORD");
  assertThat(actions(NOW.plusSeconds(200)).dispatch(selected,READ)).isEqualTo(result);
  assertThat(authority.dispatches.get()).isEqualTo(1);
  assertThat(actions.reconcileDispatch(selected,READ)).isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
 }
 @Test void noReceiptMeansUnknownAndCannotAuthorizeReread(){
  var selected=readInput();
  assertThat(actions.reconcileDispatch(selected,READ)).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
  assertThat(actions.recovery(selected).mode()).isEqualTo(EffectRecoveryPlan.Mode.RECONCILE);
  assertThat(actions.recovery(selected).maxAttempts()).isEqualTo(1);
  assertThat(authority.dispatches.get()).isZero();
 }
 @Test void onlyFrozenSafeRereadProofEnablesBoundedRetry(){
  authority.selection=new Selection(SelectionKind.WORK,new Work(WORK.workId(),WORK.requestRef(),WORK.deadline(),"c".repeat(64)),null);
  var selected=readInput();
  assertThat(actions.recovery(selected).mode()).isEqualTo(EffectRecoveryPlan.Mode.RETRY);
  assertThat(actions.recovery(selected).maxAttempts()).isEqualTo(3);
  assertThat(actions.reconcileDispatch(selected,READ)).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
 }
 @Test void firstReadExpiredBeforeSourceIsRetainedByAuthority(){
  var selected=readInput();authority.blocked=Disposition.EXPIRED;
  var result=ContextNativeTestScope.run(RUN,READ,()->actions(WORK.deadline()).dispatch(selected,READ));
  assertThat(result.route()).isEqualTo("RECORD");assertThat(authority.dispatches.get()).isZero();
  assertThat(actions(NOW.plusSeconds(200)).dispatch(selected,READ)).isEqualTo(result);
 }
 @Test void alreadyStartedUnknownNeverBecomesExpiredFromLaterClock(){
  var selected=readInput();authority.unknown=true;
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,READ,()->actions(NOW.plusSeconds(200)).dispatch(selected,READ))).hasMessageContaining("OUTCOME_UNKNOWN");
  assertThat(actions.reconcileDispatch(selected,READ)).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
  assertThat(store.receipts).doesNotContainKey(RUN+"/"+READ+"/context-read");
 }
 @Test void recordUsesOriginalReadEffectAndDistinctCurrentNativeEffect(){
  var selected=readInput();var recorded=ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  var loading=ContextNativeTestScope.run(RUN,RECORD,()->actions.recordResult(recorded,RECORD));
  assertThat(loading.route()).isEqualTo("LOAD");assertThat(authority.readId).isEqualTo(READ);
  assertThat(authority.recordId).isEqualTo(RECORD);assertThat(authority.observationRef).isEqualTo(actions.frame(recorded).observationRef());
  assertThat(actions.recordResult(recorded,RECORD)).isEqualTo(loading);assertThat(authority.records.get()).isEqualTo(1);
 }
 @Test void recordRejectsDocumentWithoutOriginalNativeReceipt(){
  var selected=readInput();var recorded=ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  store.receipts.remove(RUN+"/"+READ+"/context-read");
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,RECORD,()->actions.recordResult(recorded,RECORD))).hasMessageContaining("original read receipt");
  assertThat(authority.records.get()).isZero();
 }
 @Test void retainedObservationRecoversAfterResultConfirmationLoss(){
  var selected=readInput();var recorded=ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  store.receipts.remove(RUN+"/"+READ+"/context-read:result");
  assertThat(actions(NOW.plusSeconds(200)).dispatch(selected,READ)).isEqualTo(recorded);
  assertThat(authority.dispatches.get()).isEqualTo(1);
 }
 @Test void closedRequiresExplicitAuthorityProofAndNoWork(){
  authority.selection=new Selection(SelectionKind.CLOSED,null,"f".repeat(64));
  var initial=actions.initial(ORIGIN);var closed=ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  assertThat(closed.route()).isEqualTo("CLOSED");assertThat(actions.frame(closed).closureRef()).isEqualTo("f".repeat(64));
  assertThatThrownBy(()->new Selection(SelectionKind.CLOSED,WORK,"f".repeat(64))).isInstanceOf(IllegalArgumentException.class);
 }
 @Test void waitIsBoundedByOriginalDeadlineAndExactPreparedRequest(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var waiting=ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  assertThat(actions.waitDeadline(waiting)).isEqualTo(ORIGIN.deadline());
  var wake=new Wake(1,RUN,waiting.frameRef(),"c".repeat(64),waiting.waitRequestId());
  var metadata=WaitOutcome.COMPLETED;
  var loading=ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(waiting,wake,metadata,RECORD));
  assertThat(loading.route()).isEqualTo("LOAD");assertThat(authority.wake).isEqualTo(wake);assertThat(authority.metadata.outcome()).isEqualTo(metadata);assertThat(authority.metadata.requestId()).isEqualTo(waiting.waitRequestId());
  assertThat(wake.processVariables()).containsOnlyKeys("contextWake");
 }
 @Test void expiryIgnoresStalePayloadAndDoesNotRefreshOriginalDeadline(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var waiting=ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  var stale=new Wake(1,OTHER,"e".repeat(64),"c".repeat(64),waiting.waitRequestId());
  var metadata=WaitOutcome.TIMED_OUT;
  var loading=ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(waiting,stale,metadata,RECORD));
  assertThat(authority.wake).isNull();assertThat(actions.frame(loading).origin().deadline()).isEqualTo(ORIGIN.deadline());
 }
 @Test void mismatchedWakeAndPreparedRequestAreRejectedBeforeAuthority(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var waiting=ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  var other=new Wake(1,OTHER,waiting.frameRef(),"c".repeat(64),waiting.waitRequestId());
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(waiting,other,WaitOutcome.COMPLETED,RECORD))).hasMessageContaining("another Run");
  var stale=new Wake(1,RUN,waiting.frameRef(),"c".repeat(64),READ);
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(waiting,stale,WaitOutcome.COMPLETED,RECORD))).hasMessageContaining("prepared Wait request");
  assertThat(authority.wakes.get()).isZero();
 }
 @Test void contextStateRejectsCrossRouteFactsAndExtendedDeadline(){
  assertThatThrownBy(()->new DurableContextFrame(1,ORIGIN,DurableContextFrame.Route.LOAD,WORK,null,null,null,null)).isInstanceOf(IllegalArgumentException.class);
  var extended=new Work("work-2","b".repeat(64),ORIGIN.deadline().plusSeconds(1),null);
  assertThatThrownBy(()->new DurableContextFrame(1,ORIGIN,DurableContextFrame.Route.READ,extended,null,null,null,null)).hasMessageContaining("extend");
  assertThatThrownBy(()->new Origin(2,RUN,"a".repeat(64),ORIGIN.deadline())).hasMessageContaining("schema");
 }
 @Test void missingContextCaptureImportsOnlyOriginalRecoveredOutcomeAfterDeadline(){
  var selected=readInput();authority.recovered=Optional.of(new Observation(Disposition.CANDIDATE,"c".repeat(64),"d".repeat(64),NOW.plusSeconds(1)));
  var outcome=actions(NOW.plusSeconds(200)).reconcileDispatch(selected,READ);
  assertThat(outcome).isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
  assertThat(authority.dispatches.get()).isZero();assertThat(authority.recoveries.get()).isEqualTo(1);
  assertThat(store.receipts).containsKey(RUN+"/"+READ+"/context-read");
  actions(NOW.plusSeconds(300)).reconcileDispatch(selected,READ);assertThat(authority.recoveries.get()).isEqualTo(1);
 }
 @Test void absentOriginalResponseNeverCreatesContextReceipt(){
  var selected=readInput();assertThat(actions.reconcileDispatch(selected,READ)).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
  assertThat(authority.dispatches.get()).isZero();assertThat(store.receipts).doesNotContainKey(RUN+"/"+READ+"/context-read");
 }
 @Test void missingCommittedWaitOutcomeCannotReachWakeAuthority(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var waiting=ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  var wake=new Wake(1,RUN,waiting.frameRef(),"c".repeat(64),waiting.waitRequestId());
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,RECORD,()->actions(NOW.plusSeconds(200))
    .wake(waiting,wake,null,RECORD))).hasMessageContaining("Committed Wait outcome is unavailable");
  assertThat(authority.wakes.get()).isZero();
 }
 @Test void repeatedWaitHasNewRequestAndRetryRetainsOriginalObservation(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var first=ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  var firstWake=new Wake(1,RUN,first.frameRef(),"c".repeat(64),first.waitRequestId());
  var loading=ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(first,firstWake,WaitOutcome.COMPLETED,RECORD));
  String nextLoad=java.util.UUID.randomUUID().toString();
  var second=ContextNativeTestScope.run(RUN,nextLoad,()->actions.load(loading,nextLoad));
  assertThat(second.waitRequestId()).isEqualTo(nextLoad).isNotEqualTo(first.waitRequestId());
  assertThat(second.frameRef()).isNotEqualTo(first.frameRef());
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,READ,()->actions.wake(second,firstWake,WaitOutcome.COMPLETED,READ)))
    .hasMessageContaining("prepared Wait request");
 }
 @Test void wakeObservationSurvivesAuthorityFailureWithoutNewTimeOrPayload(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var waiting=ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  var wake=new Wake(1,RUN,waiting.frameRef(),"c".repeat(64),waiting.waitRequestId());
  authority.failAfterWake=true;
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(waiting,wake,WaitOutcome.COMPLETED,RECORD)))
    .hasMessageContaining("after wake receipt");
  var original=authority.metadata;
  authority.failAfterWake=false;
  var next=ContextNativeTestScope.run(RUN,RECORD,()->actions(NOW.plusSeconds(3600)).wake(waiting,null,null,RECORD));
  assertThat(next.route()).isEqualTo("LOAD");
  assertThat(authority.metadata).isEqualTo(original);assertThat(authority.metadata.observedAt()).isEqualTo(NOW);
  assertThat(authority.wake).isEqualTo(wake);
 }
 @Test void concurrentLoadReceiptWinsAndConflictingLocalChoiceCannotPublishAResult(){
  var documents=new io.github.ohyusu.longo.durable.evidence.EvidenceDocuments(store);
  var calls=new AtomicInteger();
  var racing=new FakeAuthority(){
   @Override public Selection load(Origin origin,String frameRef,DurableEffectContext effect){
    calls.incrementAndGet();
    // Another invocation commits after this caller read no receipt, before its confirm.
    store.confirm(origin.runId(),effect.effectId(),"context-load",frameRef,
      documents.save(new Selection(SelectionKind.WAIT,null,null)));
    return new Selection(SelectionKind.WORK,WORK,null);
   }
  };
  var actor=new DurableContextProcessActions(racing,store,Clock.fixed(NOW,ZoneOffset.UTC));
  var initial=actor.initial(ORIGIN);
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,LOAD,()->actor.load(initial,LOAD)))
    .hasMessageContaining("Conflicting receipt");
  assertThat(store.receipt(RUN,LOAD,"context-load:result",initial.frameRef())).isEmpty();
  var recovered=ContextNativeTestScope.run(RUN,LOAD,()->actor.load(initial,LOAD));
  assertThat(recovered.route()).isEqualTo("WAIT");
  assertThat(recovered.waitRequestId()).isEqualTo(LOAD);
  assertThat(actor.waitDeadline(recovered)).isEqualTo(ORIGIN.deadline());
  assertThat(calls).hasValue(1);
 }
 static class FakeAuthority implements DurableContextControllerAuthority {
  Selection selection=new Selection(SelectionKind.WORK,WORK,null);final AtomicInteger loads=new AtomicInteger(),dispatches=new AtomicInteger(),records=new AtomicInteger(),wakes=new AtomicInteger();
  Disposition blocked;boolean unknown;Optional<Observation> recovered=Optional.empty();final AtomicInteger recoveries=new AtomicInteger();
  public Optional<Observation> recover(Origin o,Work w,DurableEffectContext e){recoveries.incrementAndGet();return recovered;}
  boolean failAfterWake;String readId,recordId,observationRef;Wake wake;DurableWaitObservation metadata;
  public Selection load(Origin o,String ref,DurableEffectContext e){loads.incrementAndGet();assertThat(e.invocationAuthority()).isPresent();return selection;}
  public Observation dispatch(Origin o,Work w,DurableEffectContext e){if(unknown)throw new IllegalStateException("OUTCOME_UNKNOWN");if(blocked!=null)return new Observation(blocked,"c".repeat(64),null,NOW);dispatches.incrementAndGet();assertThat(e.deadline()).isEqualTo(w.deadline());return new Observation(Disposition.CANDIDATE,"c".repeat(64),"d".repeat(64),NOW.plusSeconds(1));}
  public void record(Origin o,Work w,String read,String ref,DurableEffectContext e){records.incrementAndGet();readId=read;recordId=e.effectId();observationRef=ref;}
  public void wakeAccepted(Origin o,DurableWaitObservation m,Wake w,DurableEffectContext e){wakes.incrementAndGet();wake=w;metadata=m;if(failAfterWake)throw new IllegalStateException("after wake receipt");}
 }
}
