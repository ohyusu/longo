package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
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

class DurableChildProcessActionsTest {
 static final String RUN="00000000-0000-0000-0000-000000000001";
 static final String OTHER="00000000-0000-0000-0000-000000000002";
 static final String LOAD="00000000-0000-0000-0000-000000000010";
 static final String READ="00000000-0000-0000-0000-000000000011";
 static final String RECORD="00000000-0000-0000-0000-000000000012";
 static final Instant NOW=Instant.parse("2026-10-28T00:00:00Z");
 static final Origin ORIGIN=new Origin(1,RUN,"a".repeat(64),NOW.plusSeconds(90));
 static final Work WORK=new Work(io.github.ohyusu.longo.api.session.CommandRef.of("scope","work-1"),io.github.ohyusu.longo.api.session.CommandRef.of("scope","work-1"),1,"b".repeat(64),NOW.plusSeconds(60),WorkAction.DISPATCH);
 final TestEvidenceStore store=new TestEvidenceStore();
 final FakeAuthority authority=new FakeAuthority();
 final DurableChildProcessActions actions=actions(NOW);
 DurableChildProcessActions actions(Instant at){return new DurableChildProcessActions(authority,store,Clock.fixed(at,ZoneOffset.UTC));}
 DurableChildContinuation readInput(){var initial=actions.initial(ORIGIN);return io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));}

 @Test void onlyNativeSameRunAuthorityCanSelectOrRead(){
  var initial=actions.initial(ORIGIN);
  assertThatThrownBy(()->actions.load(initial,LOAD)).hasMessageContaining("native Effect");
  assertThatThrownBy(()->io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(OTHER,LOAD,()->actions.load(initial,LOAD))).hasMessageContaining("another native Run");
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
  var selected=readInput();var result=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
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
 @Test void firstReadExpiredBeforeSourceIsRetainedByAuthority(){
  var selected=readInput();authority.blocked=Disposition.EXPIRED;
  var result=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions(WORK.deadline()).dispatch(selected,READ));
  assertThat(result.route()).isEqualTo("RECORD");assertThat(authority.dispatches.get()).isZero();
  assertThat(actions(NOW.plusSeconds(200)).dispatch(selected,READ)).isEqualTo(result);
 }
 @Test void alreadyStartedUnknownNeverBecomesExpiredFromLaterClock(){
  var selected=readInput();authority.unknown=true;
  assertThatThrownBy(()->io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions(NOW.plusSeconds(200)).dispatch(selected,READ))).hasMessageContaining("OUTCOME_UNKNOWN");
  assertThat(actions.reconcileDispatch(selected,READ)).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
  assertThat(store.receipts).doesNotContainKey(RUN+"/"+READ+"/child-work");
 }
 @Test void recordUsesOriginalReadEffectAndDistinctCurrentNativeEffect(){
  var selected=readInput();var recorded=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  var loading=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,RECORD,()->actions.recordResult(recorded,RECORD));
  assertThat(loading.route()).isEqualTo("LOAD");assertThat(authority.readId).isEqualTo(READ);
  assertThat(authority.recordId).isEqualTo(RECORD);assertThat(authority.observationRef).isEqualTo(actions.frame(recorded).observationRef());
  assertThat(actions.recordResult(recorded,RECORD)).isEqualTo(loading);assertThat(authority.records.get()).isEqualTo(1);
 }
 @Test void recordRejectsDocumentWithoutOriginalNativeReceipt(){
  var selected=readInput();var recorded=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  store.receipts.remove(RUN+"/"+READ+"/child-work");
  assertThatThrownBy(()->io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,RECORD,()->actions.recordResult(recorded,RECORD))).hasMessageContaining("original work receipt");
  assertThat(authority.records.get()).isZero();
 }
 @Test void retainedObservationRecoversAfterResultConfirmationLoss(){
  var selected=readInput();var recorded=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  store.receipts.remove(RUN+"/"+READ+"/child-work:result");
  assertThat(actions(NOW.plusSeconds(200)).dispatch(selected,READ)).isEqualTo(recorded);
  assertThat(authority.dispatches.get()).isEqualTo(1);
 }
 @Test void closedRequiresExplicitAuthorityProofAndNoWork(){
  authority.selection=new Selection(SelectionKind.CLOSED,null,"f".repeat(64));
  var initial=actions.initial(ORIGIN);var closed=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  assertThat(closed.route()).isEqualTo("CLOSED");assertThat(actions.frame(closed).closureRef()).isEqualTo("f".repeat(64));
  assertThatThrownBy(()->new Selection(SelectionKind.CLOSED,WORK,"f".repeat(64))).isInstanceOf(IllegalArgumentException.class);
 }
 @Test void waitIsBoundedByOriginalDeadlineAndExactPreparedRequest(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var waiting=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  assertThat(actions.waitDeadline(waiting)).isEqualTo(ORIGIN.deadline());
  var wake=new Wake(1,RUN,waiting.frameRef(),"c".repeat(64),waiting.waitRequestId());
  var metadata=WaitOutcome.COMPLETED;
  var loading=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(waiting,wake,metadata,RECORD));
  assertThat(loading.route()).isEqualTo("LOAD");assertThat(authority.wake).isEqualTo(wake);assertThat(authority.metadata.outcome()).isEqualTo(metadata);assertThat(authority.metadata.requestId()).isEqualTo(waiting.waitRequestId());
  assertThat(wake.processVariables()).containsOnlyKeys("childWake");
 }
 @Test void expiryIgnoresStalePayloadAndDoesNotRefreshOriginalDeadline(){
  authority.selection=new Selection(SelectionKind.WAIT,null,null);var initial=actions.initial(ORIGIN);
  var waiting=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  var stale=new Wake(1,OTHER,"e".repeat(64),"c".repeat(64),waiting.waitRequestId());
  var metadata=WaitOutcome.TIMED_OUT;
  var loading=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,RECORD,()->actions.wake(waiting,stale,metadata,RECORD));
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
 @Test void contextStateRejectsCrossRouteFactsAndPreservesIndependentDeadlines(){
  assertThatThrownBy(()->new DurableChildFrame(1,ORIGIN,DurableChildFrame.Route.LOAD,WORK,null,null,null,null)).isInstanceOf(IllegalArgumentException.class);
  var extended=new Work(WORK.workCommand(),WORK.linkCommand(),1,"b".repeat(64),ORIGIN.deadline().plusSeconds(1),WorkAction.OBSERVE);
  assertThat(new DurableChildFrame(1,ORIGIN,DurableChildFrame.Route.EXECUTE,extended,null,null,null,null).work()).isEqualTo(extended);
  assertThatThrownBy(()->new Origin(2,RUN,"a".repeat(64),ORIGIN.deadline())).hasMessageContaining("schema");
 }
 @Test void missingChildCaptureImportsOnlyOriginalRecoveredOutcomeAfterDeadline(){
  var selected=readInput();authority.recovered=Optional.of(new Observation(Disposition.DELIVERED,"c".repeat(64),"d".repeat(64),NOW.plusSeconds(1)));
  var outcome=actions(NOW.plusSeconds(200)).reconcileDispatch(selected,READ);
  assertThat(outcome).isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
  assertThat(authority.dispatches.get()).isZero();assertThat(authority.recoveries.get()).isEqualTo(1);
  assertThat(store.receipts).containsKey(RUN+"/"+READ+"/child-work");
  actions(NOW.plusSeconds(300)).reconcileDispatch(selected,READ);assertThat(authority.recoveries.get()).isEqualTo(1);
 }
 @Test void absentOriginalResponseNeverCreatesChildReceipt(){
  var selected=readInput();assertThat(actions.reconcileDispatch(selected,READ)).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
  assertThat(authority.dispatches.get()).isZero();assertThat(store.receipts).doesNotContainKey(RUN+"/"+READ+"/child-work");
 }

 @Test void actualMicrosecondWorkSurvivesLoadAndCheckpointWithoutChangingIdentity(){
  Instant deadline=Instant.parse("2026-10-28T18:00:42.304039Z");
  var origin=new Origin(1,RUN,"a".repeat(64),deadline.truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
  var work=new Work(WORK.workCommand(),WORK.linkCommand(),1,WORK.requestRef(),deadline,WorkAction.DISPATCH);
  authority.selection=new Selection(SelectionKind.WORK,work,null);
  var initial=actions.initial(origin);
  var selected=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,LOAD,()->actions.load(initial,LOAD));
  assertThat(actions.frame(selected).work()).isEqualTo(work);
  assertThat(new EvidenceDocuments(store).read(selected.frameRef(),DurableChildFrame.class).work().deadline()).isEqualTo(deadline);
  var recorded=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions.dispatch(selected,READ));
  assertThat(authority.dispatchEffect.deadline()).isEqualTo(origin.deadline());
  assertThat(authority.dispatchedWork).isEqualTo(work);
  assertThat(actions.frame(recorded).work()).isEqualTo(work);
  assertThat(actions(deadline.plusSeconds(1)).load(initial,LOAD)).isEqualTo(selected);
  assertThat(authority.loads.get()).isEqualTo(1);
 }
 @Test void executionAndReconciliationIntersectBothDeadlineDirectionsForEveryWorkAction(){
  int sequence=100;
  for(var action:WorkAction.values())for(Instant deadline:List.of(ORIGIN.deadline().minusNanos(39_000),ORIGIN.deadline().plusNanos(39_000))){
   var work=new Work(WORK.workCommand(),WORK.linkCommand(),1,WORK.requestRef(),deadline,action);
   var selection=new Selection(SelectionKind.WORK,work,null);authority.selection=selection;
   String loadId=new UUID(0,sequence++).toString(),readId=new UUID(0,sequence++).toString(),reconcileId=new UUID(0,sequence++).toString();
   var initial=actions.initial(ORIGIN);
   var selected=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,loadId,()->actions.load(initial,loadId));
   Instant expected=deadline.isBefore(ORIGIN.deadline())?deadline:ORIGIN.deadline();
   io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,readId,()->actions.dispatch(selected,readId));
   assertThat(authority.dispatchEffect.deadline()).isEqualTo(expected);assertThat(authority.dispatchedWork).isEqualTo(work);
   assertThat(actions(NOW.plusSeconds(200)).reconcileDispatch(selected,reconcileId)).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
   assertThat(authority.recoverEffect.deadline()).isEqualTo(expected);assertThat(authority.recoveredWork).isEqualTo(work);
  }
 }
 @Test void nativeExpiryWindowNeverAuthorizesTheLaterBusinessDeadline(){
  var work=new Work(WORK.workCommand(),WORK.linkCommand(),1,WORK.requestRef(),ORIGIN.deadline().plusNanos(39_000),WorkAction.DISPATCH);
  authority.selection=new Selection(SelectionKind.WORK,work,null);authority.invocationAt=ORIGIN.deadline().plusNanos(1);
  var selected=readInput();
  var recorded=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions(authority.invocationAt).dispatch(selected,READ));
  assertThat(authority.dispatches.get()).isZero();assertThat(authority.dispatchEffect.deadline()).isEqualTo(ORIGIN.deadline());
  var observed=new EvidenceDocuments(store).read(actions.frame(recorded).observationRef(),DurableChildProcessActions.WorkObservation.class);
  assertThat(observed.work()).isEqualTo(work);assertThat(observed.observation().disposition()).isEqualTo(Disposition.EXPIRED);
  assertThat(actions(NOW.plusSeconds(200)).dispatch(selected,READ)).isEqualTo(recorded);
 }
 @Test void businessExpiryWindowNeverBorrowsTheLaterNativeDeadline(){
  var work=new Work(WORK.workCommand(),WORK.linkCommand(),1,WORK.requestRef(),ORIGIN.deadline().minusNanos(39_000),WorkAction.OBSERVE);
  authority.selection=new Selection(SelectionKind.WORK,work,null);authority.invocationAt=work.deadline();
  var selected=readInput();
  var recorded=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,READ,()->actions(authority.invocationAt).dispatch(selected,READ));
  assertThat(authority.dispatches.get()).isZero();assertThat(authority.dispatchEffect.deadline()).isEqualTo(work.deadline());
  assertThat(actions.frame(recorded).work()).isEqualTo(work);
 }
 @Test void lateRecoveryAndRecordingKeepOriginalFactsWithoutReopeningInvocation(){
  var work=new Work(WORK.workCommand(),WORK.linkCommand(),1,WORK.requestRef(),ORIGIN.deadline().plusSeconds(30),WorkAction.DISPATCH);
  authority.selection=new Selection(SelectionKind.WORK,work,null);
  var selected=readInput();authority.recovered=Optional.of(new Observation(Disposition.DISPATCHED,"c".repeat(64),null,NOW.plusSeconds(1)));
  var result=actions(NOW.plusSeconds(200)).reconcileDispatch(selected,READ);
  assertThat(result).isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
  var recorded=((EffectReconcileOutcome.ConfirmedResult<DurableChildContinuation>)result).value();
  var loading=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,RECORD,()->actions(NOW.plusSeconds(200)).recordResult(recorded,RECORD));
  assertThat(authority.recoveredWork).isEqualTo(work);assertThat(authority.recoverEffect.deadline()).isEqualTo(ORIGIN.deadline());
  assertThat(authority.dispatches.get()).isZero();assertThat(authority.recordEffect.deadline()).isEqualTo(ORIGIN.deadline());
  assertThat(actions.frame(loading).origin()).isEqualTo(ORIGIN);
  authority.selection=new Selection(SelectionKind.WAIT,null,null);
  String nextLoad=new UUID(0,200).toString();
  var waiting=io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(RUN,nextLoad,()->actions.load(loading,nextLoad));
  assertThat(actions.waitDeadline(waiting)).isEqualTo(ORIGIN.deadline());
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
    store.confirm(origin.runId(),effect.effectId(),"child-load",frameRef,
      documents.save(new Selection(SelectionKind.WAIT,null,null)));
    return new Selection(SelectionKind.WORK,WORK,null);
   }
  };
  var actor=new DurableChildProcessActions(racing,store,Clock.fixed(NOW,ZoneOffset.UTC));
  var initial=actor.initial(ORIGIN);
  assertThatThrownBy(()->ContextNativeTestScope.run(RUN,LOAD,()->actor.load(initial,LOAD)))
    .hasMessageContaining("Conflicting receipt");
  assertThat(store.receipt(RUN,LOAD,"child-load:result",initial.frameRef())).isEmpty();
  var recovered=ContextNativeTestScope.run(RUN,LOAD,()->actor.load(initial,LOAD));
  assertThat(recovered.route()).isEqualTo("WAIT");
  assertThat(recovered.waitRequestId()).isEqualTo(LOAD);
  assertThat(actor.waitDeadline(recovered)).isEqualTo(ORIGIN.deadline());
  assertThat(calls).hasValue(1);
 }
 static class FakeAuthority implements DurableChildControllerAuthority {
  Selection selection=new Selection(SelectionKind.WORK,WORK,null);final AtomicInteger loads=new AtomicInteger(),dispatches=new AtomicInteger(),records=new AtomicInteger(),wakes=new AtomicInteger();
  Disposition blocked;boolean unknown;Optional<Observation> recovered=Optional.empty();final AtomicInteger recoveries=new AtomicInteger();
  public Optional<Observation> recover(Origin o,Work w,DurableEffectContext e){recoveries.incrementAndGet();recoverEffect=e;recoveredWork=w;return recovered;}
  boolean failAfterWake;String readId,recordId,observationRef;Wake wake;DurableWaitObservation metadata;
  DurableEffectContext dispatchEffect,recoverEffect,recordEffect;Work dispatchedWork,recoveredWork;Instant invocationAt;
  public Selection load(Origin o,String ref,DurableEffectContext e){loads.incrementAndGet();assertThat(e.invocationAuthority()).isPresent();return selection;}
  public Observation dispatch(Origin o,Work w,DurableEffectContext e){dispatchEffect=e;dispatchedWork=w;if(invocationAt!=null&&!invocationAt.isBefore(e.deadline()))return new Observation(Disposition.EXPIRED,"c".repeat(64),null,invocationAt);if(unknown)throw new IllegalStateException("OUTCOME_UNKNOWN");if(blocked!=null)return new Observation(blocked,"c".repeat(64),null,NOW);dispatches.incrementAndGet();assertThat(e.deadline()).isEqualTo(w.deadline().isBefore(o.deadline())?w.deadline():o.deadline());return new Observation(Disposition.DELIVERED,"c".repeat(64),"d".repeat(64),NOW.plusSeconds(1));}
  public void record(Origin o,Work w,String read,String ref,DurableEffectContext e){records.incrementAndGet();recordEffect=e;readId=read;recordId=e.effectId();observationRef=ref;}
  public void wakeAccepted(Origin o,DurableWaitObservation m,Wake w,DurableEffectContext e){wakes.incrementAndGet();wake=w;metadata=m;if(failAfterWake)throw new IllegalStateException("after wake receipt");}
 }
}
