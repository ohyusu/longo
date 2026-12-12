package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import io.github.ohyusu.longo.protocol.decode.ChildWorkReader;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Required work subordinate to one original Session command/Turn authority. */
final class LocalChildWork {
    // Cleanup observation has a separate bound: a late business ACK may reveal
    // the original child Turn after its business deadline has already elapsed.
    private static final Duration CANCELLATION_OBSERVATION_BUDGET = Duration.ofSeconds(10);
    private final AgentSession owner;
    private final ChildSessionRuntime runtime;
    private final Map<CommandRef,Work> work=new LinkedHashMap<>();
    private int childSessions;
    LocalChildWork(AgentSession owner,ChildSessionRuntime runtime){this.owner=owner;this.runtime=runtime;}

    static final class Work {
        final AgentSession.TurnEntry parent;
        final CommandReceipt accepted;
        final CommandRef link;
        final long goal;
        final ChildSessionTarget target;
        final ChildSubmitRequest request;
        final Instant deadline;
        final CommandLookupRef createLookup;
        final Runnable authorization;
        final CompletableFuture<ChildWorkResponse.Delivery> delivered=new CompletableFuture<>();
        CommandReceipt creation,submission;
        CommandLookupRef submitLookup;
        SessionConfiguration configuration;
        ChildWorkResponse.Delivery delivery;
        Instant deliveryObservedAt;
        ChildWorkResponse.Settlement settlement;
        ChildWorkResponse.Adoption adoption;
        boolean closed,createDispatched,submitDispatched;
        CommandRef parentCancelCause;
        Cancellation cancellation;
        String failure;
        // Bounded by this original Run's Tool calls. Keep every exact selection until its
        // journal commit, including late commits after cancellation; committed entries share
        // the retained transcript's lifetime and never duplicate its payload material.
        final Map<String,ToolResultPayload> selectedResults=new LinkedHashMap<>();
        final Map<String,SessionEntry> committedResults=new LinkedHashMap<>();
        Work(AgentSession.TurnEntry parent,CommandReceipt accepted,
             CommandRef link,long goal,ChildSessionTarget target,ChildSubmitRequest request,Instant deadline,
             CommandLookupRef createLookup,Runnable authorization){
            this.parent=parent;this.accepted=accepted;this.link=link;this.goal=goal;this.target=target;this.request=request;this.deadline=deadline;this.createLookup=createLookup;this.authorization=authorization;
        }
    }

    CommandReceipt submit(TurnRef parentRef,ChildSubmitRequest request,String key,
            CommandIntentInput.IntentActor actor,Runnable authorization){
        var intent=CommandIntentCodec.encode(new CommandIntentInput.SubmitChild(parentRef,actor,request,Optional.empty()));
        Work added;
        synchronized(owner.lock){
            authorization.run();var previous=owner.previous(CommandKeys.require(key),intent.digest());if(previous!=null)return previous.original;
            if(!parentRef.sessionRef().equals(owner.publicRef))throw reject("TARGET_NOT_FOUND");
            var parent=owner.turns.get(parentRef.turnId());if(parent==null)throw reject("TARGET_NOT_FOUND");
            if(owner.closed||owner.sealed||owner.newWorkClosed||parent.status.terminal()||parent.finalClosed||parent.outcome!=null||parent.stopCommand!=null)throw reject("CHILD_ADMISSION_CLOSED");
            if(request.submission().memory().isPresent() || request.submission().context().isPresent())throw reject("REQUIRED_GUARANTEE_UNSUPPORTED");
            if(owner.memory!=null&&(parent.memoryUse.isPresent()||parent.sourcePermit==null||!parent.sourcePermit.sourceEvidence().claims().isEmpty()))throw reject("REQUIRED_GUARANTEE_UNSUPPORTED");
            if(work.size()>=runtime.options.maxChildGoals())throw reject("CHILD_GOAL_CAPACITY");
            ChildSessionTarget target;CommandRef link;long goal;CommandLookupRef create;Work prior=null;
            var command=CommandRef.of(owner.publicRef.scope(),"command_"+UUID.randomUUID());
            if(request.destination() instanceof ChildDestination.NewSession n){
                if(childSessions>=runtime.options.maxChildSessions())throw reject("CHILD_SESSION_CAPACITY");
                target=runtime.target(n.target());link=command;goal=1;
                create=CommandLookupRef.of(target.creationScope().value(),CommandKey.of("child-create-"+UUID.randomUUID()));
            }else{
                var f=(ChildDestination.FollowUp)request.destination();prior=work.values().stream().filter(w->w.link.equals(f.linkCommand())).max(Comparator.comparingLong(w->w.goal)).orElseThrow(()->reject("CHILD_LINK_NOT_FOUND"));
                if(prior.goal!=f.expectedGoalRevision())throw reject("CHILD_GOAL_REVISION_CHANGED");
                // Follow-up is explicitly queued by the original child SUBMIT authority; it never answers an interaction.
                if(prior.creation==null)throw reject("CHILD_CREATION_UNCONFIRMED");
                target=prior.target;link=prior.link;goal=prior.goal+1;create=prior.createLookup;
            }
            Instant deadline=parent.authorizedDeadline;
            if(parent.executionDeadline!=null&&parent.executionDeadline.isBefore(deadline))deadline=parent.executionDeadline;
            deadline=deadline.truncatedTo(ChronoUnit.MICROS);
            if(request.submission().deadline().isPresent()&&request.submission().deadline().get().isBefore(deadline))deadline=request.submission().deadline().get();
            if(!owner.now().isBefore(deadline))throw reject("CHILD_DEADLINE_EXCEEDED");
            var original=CommandReceipt.of(command,CommandReceipt.Kind.SUBMIT_CHILD,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,intent.digest()),owner.revision+1,owner.now(),owner.profile,
                new CommandReceipt.ChildWorkAccepted(parentRef,link,goal));
            added=new Work(parent,original,link,goal,target,request,deadline,create,authorization);
            if(prior!=null)added.creation=prior.creation;else childSessions++;
            work.put(command,added);parent.workRevision++;
            var entry=new AgentSession.CommandEntry(parent,null,original,intent);owner.commands.put(key,entry);owner.append(parent,"command.accepted",entry);
        }
        Work exact=added;
        runtime.execute(()->{bridge(exact);return null;}).whenComplete((ignored,failure)->{if(failure!=null)failed(exact,"CHILD_ADAPTER_UNAVAILABLE",failure);});
        return added.accepted;
    }

    private void bridge(Work w){
        try{
            ChildSessionTarget.requireMemoryDisabled(await(w.target.access().creationScope(),w),w.target.creationScope());
            if(w.creation==null){
                var stage=dispatch(w,true,()->w.target.access().createSession(w.target.creationScope(),w.target.creationRequest(),w.createLookup.key()));
                stage.whenComplete((reply,failure)->{if(reply instanceof CommandReply.Accepted<?> a && reply.lookupRef().equals(w.createLookup))retainCreation(w,a.receipt());});
                CommandReceipt receipt=null;
                try{receipt=accepted(await(stage,w),w.createLookup,"CHILD_CREATION_MISMATCH");}catch(CompletionException uncertain){/* Preserve original lookup identity. */}
                if(receipt==null)receipt=recover(w,()->w.target.access().creationCommand(w.createLookup),true);
                if(receipt==null)throw reject("CHILD_CREATION_UNCONFIRMED");retainCreation(w,receipt);
            }
            SessionRef child=((CommandReceipt.SessionCreated)w.creation.result()).sessionRef();
            try(SessionHandle handle=w.target.access().session(child)){
                var config=await(handle.configuration(),w).configuration();
                if(!SessionConfigurationCodec.limits(config.runLimits()).equals(SessionConfigurationCodec.limits(w.target.expectedRunLimits())))throw reject("CHILD_BUDGET_REJECTED");
                if(w.request.submission().expectedConfigRevision().isPresent()&&w.request.submission().expectedConfigRevision().getAsLong()!=config.revision())throw reject("CHILD_CONFIG_REVISION_CHANGED");
                synchronized(owner.lock){w.configuration=config;w.submitLookup=CommandLookupRef.of(child.scope(),CommandKey.of("child-submit-"+w.accepted.commandRef().commandId()));owner.append(w.parent,"child.configuration",null);}
                var s=w.request.submission();var submission=SubmitRequest.of(s.content(),s.metadata(),s.history().isPresent()?s.history():Optional.of(SubmitRequest.History.serialCommittedAtStart()),OptionalLong.of(config.revision()),Optional.of(w.deadline));
                var stage=dispatch(w,false,()->handle.submit(submission,w.submitLookup.key()));
                stage.whenComplete((reply,failure)->{if(reply instanceof CommandReply.Accepted<?> a && reply.lookupRef().equals(w.submitLookup))retainSubmission(w,a.receipt());});
                CommandReceipt receipt=null;
                try{receipt=accepted(await(stage,w),w.submitLookup,"CHILD_SUBMISSION_MISMATCH");}catch(CompletionException uncertain){/* Original SUBMIT only. */}
                if(receipt==null)receipt=recover(w,()->handle.command(w.submitLookup.key()),false);
                if(receipt==null)throw reject("CHILD_SUBMISSION_UNCONFIRMED");retainSubmission(w,receipt);
                TurnRef turn=((CommandReceipt.TurnAccepted)receipt.result()).turnRef();
                while(!runtime.closed()){
                    var source=await(handle.turn(turn),w);
                    if(!source.turn().turnRef().equals(turn))throw reject("CHILD_SOURCE_MISMATCH");
                    if(source.turn().progress().state()==TurnView.Progress.State.TERMINAL){retainDelivery(w,readDelivery(handle,source,w));return;}
                    if(!owner.now().isBefore(w.deadline))throw reject("CHILD_DEADLINE_EXCEEDED");
                    Thread.sleep(20);
                }
                throw reject("CHILD_OWNER_CLOSED");
            }
        }catch(Throwable failure){failed(w,failure instanceof SessionCommandRejectedException r?r.code():"CHILD_ADMISSION_OR_OBSERVATION_UNKNOWN",failure);}
    }
    private <T>CompletionStage<T> dispatch(Work w,boolean create,Supplier<CompletionStage<T>> action){
        try(var permit=owner.acquireOrdinary(w.parent,w.deadline,()->runtime.closed()||w.closed)){
            admission(w,create);return action.get();
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new CompletionException(e);}
    }
    private CommandReceipt recover(Work w,Supplier<CompletionStage<CommandLookup>> query,boolean creation){
        while(!runtime.closed()&&owner.now().isBefore(w.deadline)){
            synchronized(owner.lock){var known=creation?w.creation:w.submission;if(known!=null)return known;}
            try{var result=await(query.get(),w);var receipt=result.commandView().map(CommandView::receipt).orElse(null);if(receipt!=null)return receipt;}catch(RuntimeException unavailable){/* A failed read is not absence or permission to re-admit. */}
            try{Thread.sleep(20);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new CompletionException(e);}
        }
        return null;
    }
    private void admission(Work w,boolean create){
        synchronized(owner.lock){
            w.authorization.run();
            if(w.closed||w.settlement!=null||owner.closed||runtime.closed()||w.parent.outcome!=null||w.parent.stopCommand!=null||!owner.now().isBefore(w.deadline))throw reject("CHILD_ADMISSION_CLOSED");
            if(create){if(w.createDispatched)throw reject("CHILD_CREATE_ALREADY_DISPATCHED");w.createDispatched=true;}
            else{if(w.submitDispatched)throw reject("CHILD_SUBMIT_ALREADY_DISPATCHED");w.submitDispatched=true;}
            // This is the same parent-lock admission race as settlement. A winner may already be externally in flight.
        }
    }
    private CommandReceipt queryCreation(Work w){var q=await(w.target.access().creationCommand(w.createLookup),w);return q.commandView().map(CommandView::receipt).orElse(null);}
    private static CommandReceipt accepted(CommandReply<?> reply,CommandLookupRef expected,String mismatchCode){
        if(reply==null||!reply.lookupRef().equals(expected))throw reject(mismatchCode);
        if(reply instanceof CommandReply.Accepted<?> a)return a.receipt();
        if(reply instanceof CommandReply.Rejected<?> r)throw reject("CHILD_COMMAND_REJECTED_"+r.error().code());
        return null;
    }
    private void retainCreation(Work w,CommandReceipt receipt){synchronized(owner.lock){
        if(receipt.kind()!=CommandReceipt.Kind.CREATE_SESSION||!receipt.commandRef().scope().equals(w.createLookup.scope()))throw reject("CHILD_CREATION_MISMATCH");
        if(!(receipt.effectiveProfile().value().execution() instanceof EffectiveProfile.LocalExecution))throw reject("CHILD_EXECUTION_PROFILE_UNSUPPORTED");
        if(w.creation!=null&&!w.creation.equals(receipt))throw reject("CHILD_CREATION_CHANGED");
        if(w.creation==null){w.creation=receipt;owner.append(w.parent,"child.created",null);}
    }}
    private void retainSubmission(Work w,CommandReceipt receipt){synchronized(owner.lock){
        if(w.submitLookup==null||receipt.kind()!=CommandReceipt.Kind.SUBMIT||!receipt.commandRef().scope().equals(w.submitLookup.scope()))throw reject("CHILD_SUBMISSION_MISMATCH");
        var child=((CommandReceipt.SessionCreated)w.creation.result()).sessionRef();
        if(!((CommandReceipt.TurnAccepted)receipt.result()).turnRef().sessionRef().equals(child))throw reject("CHILD_SUBMISSION_MISMATCH");
        if(w.submission!=null&&!w.submission.equals(receipt))throw reject("CHILD_SUBMISSION_CHANGED");
        if(w.submission==null){w.submission=receipt;owner.append(w.parent,"child.submitted",null);}
    }
        // Original admission facts remain useful after the parent stopped. They may
        // disclose the target of an already requested cancellation, never new business work.
        cancelOriginal(w);
    }
    private <T>T await(CompletionStage<T> stage,Work w){try{
        long millis=Math.max(1,Duration.between(owner.now(),w.deadline).toMillis());return stage.toCompletableFuture().get(millis,TimeUnit.MILLISECONDS);
    }catch(InterruptedException e){Thread.currentThread().interrupt();throw new CompletionException(e);}catch(ExecutionException|TimeoutException e){throw new CompletionException(e);}}
    private ChildWorkResponse.Delivery readDelivery(SessionHandle handle,TurnResponse source,Work w){
        List<OutputRef> outputs=new ArrayList<>();List<EffectObservation> effects=new ArrayList<>();StringBuilder text=new StringBuilder();
        Optional<OutputCursor> c=Optional.of(OutputCursor.first(source));
        while(c.isPresent()){
            var cursor=c.get();var page=await(handle.outputs(cursor,PageReadLimits.maximum()),w);cursor.requirePage(page);outputs.addAll(page.items());if(outputs.size()>4096)throw reject("CHILD_OUTPUT_LIMIT");
            for(var ref:page.items())if(ref.kind()==OutputRef.Kind.MESSAGE){
                var content=await(handle.content(PublicMaterialRef.of(ref.contentRef(),PublicMaterialRef.Kind.MESSAGE,ref.byteLength()),ContentReadOptions.of(1048576)),w);
                if(!(content instanceof PublicContent.Message message))throw reject("CHILD_SOURCE_MISMATCH");
                for(var part:message.content()){
                    if(!(part instanceof MessageContent.Text t))throw reject("CHILD_CONTENT_UNSUPPORTED");
                    if(text.length()>0)text.append('\n');text.append(t.value());if(text.length()>1048576)throw reject("CHILD_OUTPUT_LIMIT");
                }
            }
            c=cursor.next(page);
        }
        Optional<EffectCursor> e=Optional.of(EffectCursor.first(source));while(e.isPresent()){var cursor=e.get();var page=await(handle.effects(cursor,PageReadLimits.maximum()),w);cursor.requirePage(page);effects.addAll(page.items());if(effects.size()>4096)throw reject("CHILD_EFFECT_LIMIT");e=cursor.next(page);}
        var material=ChildWorkCodec.deliveryMaterial(source,outputs,effects,text.toString());return new ChildWorkResponse.Delivery(source,outputs,effects,text.toString(),material.digest());
    }
    private void retainDelivery(Work w,ChildWorkResponse.Delivery delivery){synchronized(owner.lock){
        if(w.delivery!=null&&!w.delivery.deliveryRef().equals(delivery.deliveryRef()))throw reject("CHILD_DELIVERY_CHANGED");
        if(w.delivery==null){
            // Sample after full delivery validation; retries and later collection retain this fact.
            w.deliveryObservedAt=owner.now();w.delivery=delivery;
            owner.append(w.parent,"child.delivered",null);
        }
    }w.delivered.complete(delivery);}
    private void failed(Work w,String code,Throwable failure){synchronized(owner.lock){if(w.failure==null){w.failure=code;owner.append(w.parent,"child.unknown",null);}}w.delivered.completeExceptionally(failure);}

    CompletionStage<ChildWorkResponse> authorizedObservation(CommandRef command,Runnable parentAuthorization){
        Work w;synchronized(owner.lock){parentAuthorization.run();w=require(command);}
        return authorizeSource(w).thenApply(ignored->{synchronized(owner.lock){parentAuthorization.run();return observe(command);}});
    }
    private CompletionStage<Void> authorizeSource(Work w){
        CommandReceipt creation,submission;
        synchronized(owner.lock){creation=w.creation;submission=w.submission;}
        if(creation==null)return w.target.access().creationScope().thenApply(ignored->null);
        var child=((CommandReceipt.SessionCreated)creation.result()).sessionRef();
        SessionHandle handle=w.target.access().session(child);
        CompletionStage<?> read;
        try {
            read=Objects.requireNonNull(submission==null?handle.configuration():handle.turn(((CommandReceipt.TurnAccepted)submission.result()).turnRef()));
        } catch (RuntimeException | Error failure) {
            read=CompletableFuture.failedFuture(failure);
        }
        return read.handle((ignored,failure)->{
            try {
                handle.close();
            } catch (RuntimeException | Error cleanup) {
                if(failure==null)throw cleanup;
                if(cleanup!=failure)failure.addSuppressed(cleanup);
            }
            if(failure!=null)throw new CompletionException(failure);
            return null;
        });
    }
    ChildWorkResponse observe(CommandRef command){synchronized(owner.lock){var w=require(command);return new ChildWorkResponse(owner.views.readCut(),TurnRef.of(owner.publicRef,w.parent.turnRef().turnId()),w.accepted.commandRef(),w.link,w.goal,w.parent.workRevision,w.target.ref(),w.deadline,w.createLookup,Optional.ofNullable(w.creation),Optional.ofNullable(w.submitLookup),Optional.ofNullable(w.submission),Optional.ofNullable(w.configuration),Optional.ofNullable(w.delivery),Optional.ofNullable(w.settlement),Optional.ofNullable(w.adoption),Optional.ofNullable(w.failure),w.closed||w.parent.outcome!=null||w.parent.finalClosed||!owner.now().isBefore(w.deadline));}}
    private Work require(CommandRef command){var w=work.get(command);if(w==null)throw reject("CHILD_WORK_NOT_FOUND");return w;}
    List<Runnable> forkChecks(List<SessionEntry> retained) {
        var checks=new ArrayList<Runnable>();
        var originals=new HashSet<>(retained);
        for(var value:work.values()){
            if(value.committedResults.values().stream().noneMatch(originals::contains))continue;
            if(value.delivery==null||value.adoption==null||value.settlement!=null
                    ||!(value.target.access() instanceof LocalSessionAccess local))throw reject("REQUIRED_GUARANTEE_UNSUPPORTED");
            checks.add(value.authorization);
            checks.add(local.forkReadFence());
        }
        return List.copyOf(checks);
    }
    private static boolean unresolved(Work work){return !work.closed&&work.adoption==null&&work.settlement==null;}
    boolean unresolved(AgentSession.TurnEntry turn){return work.values().stream().anyMatch(w->w.parent==turn&&unresolved(w));}
    boolean failedDisposition(AgentSession.TurnEntry turn){return work.values().stream().anyMatch(w->w.parent==turn&&(w.settlement!=null||(w.closed&&w.adoption==null)));}
    void beforeFinal(AgentSession.TurnEntry turn){if(unresolved(turn)||failedDisposition(turn))throw new SessionAppendRejectedException("CHILD_WORK_NOT_ADOPTED","Required child work was not adopted by this original Run");turn.finalClosed=true;}
    void committed(SessionEntry entry){
        if(entry.message().role()!=MessageRole.TOOL)return;
        var call=entry.message().inResponseTo().orElseThrow().value();
        for(var w:work.values()){
            if(w.parent.executionId==null||!w.parent.executionId.equals(entry.runId().value()))continue;
            var selected=w.selectedResults.get(call);
            if(selected==null||entry.message().toolResultPayload().filter(selected::equals).isEmpty())continue;
            // A real journal commit remains a source fact after cancellation; adoption stays closed.
            w.selectedResults.remove(call);
            if(w.committedResults.putIfAbsent(call,entry)==null)owner.append(w.parent,"child.source-committed",null);
        }
    }
    void step(AgentSession.TurnEntry parent,RunStepBinding binding){
        for(var w:work.values())if(w.parent==parent&&w.adoption==null&&w.settlement==null&&!w.closed){
            for(var source:w.committedResults.entrySet()){
                var exact=source.getValue();
                if(!binding.modelRequest().messages().contains(exact.message()))continue;
                w.adoption=new ChildWorkResponse.Adoption(parent.executionId,source.getKey(),exact.message().id().value(),new ChildWorkResponse.SessionEntry(exact.sequence()),binding.snapshotIdentity(),owner.now());
                owner.append(parent,"child.adopted",null);break;
            }
        }
    }
    CommandReceipt settle(TurnRef parentRef,ChildSettlementRequest request,String key,CommandIntentInput.IntentActor actor,Runnable authorization){
        var intent=CommandIntentCodec.encode(new CommandIntentInput.SettleChildWork(parentRef,actor,request,Optional.empty()));
        CommandReceipt original;
        synchronized(owner.lock){
            authorization.run();var prior=owner.previous(CommandKeys.require(key),intent.digest());if(prior!=null)return prior.original;
            if(!parentRef.sessionRef().equals(owner.publicRef))throw reject("TARGET_NOT_FOUND");var parent=owner.turns.get(parentRef.turnId());
            if(parent==null)throw reject("TARGET_NOT_FOUND");if(owner.closed||owner.sealed||parent.status.terminal())throw reject("CHILD_SETTLEMENT_CLOSED");
            if(parent.workRevision!=request.expectedWorkRevision())throw reject("CHILD_WORK_REVISION_CHANGED");
            var pending=work.values().stream().filter(w->w.parent==parent&&unresolved(w)).toList();
            if(!new HashSet<>(pending.stream().map(w->w.accepted.commandRef()).toList()).equals(new HashSet<>(request.items().stream().map(ChildSettlementRequest.Item::workCommand).toList())))throw reject("CHILD_WORK_COVERAGE_MISMATCH");
            for(var item:request.items()){var w=require(item.workCommand());if(!item.deliveryRef().equals(Optional.ofNullable(w.delivery).map(ChildWorkResponse.Delivery::deliveryRef)))throw reject("CHILD_DELIVERY_CHANGED");}
            original=owner.original(CommandReceipt.Kind.SETTLE_CHILD_WORK,new CommandReceipt.ChildWorkTargeted(parentRef,request.expectedWorkRevision()),intent);
            var command=new AgentSession.CommandEntry(parent,null,original,intent);owner.commands.put(key,command);
            for(var item:request.items()){
                var w=require(item.workCommand());w.closed=true;w.settlement=new ChildWorkResponse.Settlement(original.commandRef(),item.disposition(),item.reasonCode(),owner.now());
                w.delivered.completeExceptionally(reject("CHILD_WORK_NOT_ADOPTED"));
            }
            parent.workRevision++;owner.append(parent,"command.accepted",command);owner.finishChildBarrier(parent);
        }
        return original;
    }
    /** One original cancellation exchange, not a new child or business command authority. */
    private static final class Cancellation {
        final CommandLookupRef lookup;
        final TurnRef turn;
        CommandReceipt receipt;
        CommandLookup observation;
        private SessionHandle handle;
        private boolean detached;
        Cancellation(CommandLookupRef lookup, TurnRef turn) { this.lookup=lookup;this.turn=turn; }
        synchronized boolean attach(SessionHandle value) {
            if(detached){value.close();return false;}
            handle=value;return true;
        }
        synchronized SessionHandle handle(){return detached?null:handle;}
        void detach() {
            SessionHandle value;
            synchronized(this){detached=true;value=handle;handle=null;}
            if(value!=null)value.close();
        }
    }

    private void cancelOriginal(Work w){
        Cancellation attempt;
        synchronized(owner.lock){
            if(w.parentCancelCause==null||w.submission==null||w.cancellation!=null)return;
            var turn=((CommandReceipt.TurnAccepted)w.submission.result()).turnRef();
            attempt=new Cancellation(CommandLookupRef.of(turn.sessionRef().scope(),
                CommandKey.of("child-cancel-"+w.accepted.commandRef().commandId())),turn);
            w.cancellation=attempt;
            owner.append(w.parent,"child.cancel-requested",null);
        }
        // Never hold the parent lock while scheduling or invoking a borrowed authority.
        runtime.executeControl(()->dispatchCancellation(w,attempt),CANCELLATION_OBSERVATION_BUDGET,
            (ignored,failure)->{
                if(failure!=null){
                    Throwable cause=failure;
                    while(cause instanceof CompletionException && cause.getCause()!=null)cause=cause.getCause();
                    String code=cause instanceof SessionCommandRejectedException rejected?rejected.code()
                        :runtime.closed()?"CHILD_OWNER_CLOSED":"CHILD_CANCEL_ADMISSION_UNCONFIRMED";
                    String event=switch(code){
                        case "CHILD_CONTROL_CAPACITY" -> "child.cancel-control-capacity";
                        case "CHILD_CONTROL_DEADLINE_EXCEEDED" -> "child.cancel-deadline-exceeded";
                        case "CHILD_OWNER_CLOSED" -> "child.cancel-owner-closed";
                        case "CHILD_CANCEL_SOURCE_MISMATCH" -> "child.cancel-source-mismatch";
                        default -> "child.cancel-control-unconfirmed";
                    };
                    cancellationDiagnostic(w,code,event);
                }
                try{attempt.detach();}
                catch(Throwable closeFailure){cancellationDiagnostic(w,"CHILD_CANCEL_HANDLE_CLOSE_FAILED","child.cancel-detach-failed");}
            });
    }

    private CompletionStage<Void> dispatchCancellation(Work w,Cancellation attempt){
        SessionHandle handle=w.target.access().session(attempt.turn.sessionRef());
        if(!attempt.attach(handle))return CompletableFuture.failedFuture(reject("CHILD_CONTROL_DEADLINE_EXCEEDED"));
        if(!handle.ref().equals(attempt.turn.sessionRef()))throw reject("CHILD_CANCEL_SOURCE_MISMATCH");
        if(runtime.closed())throw reject("CHILD_OWNER_CLOSED");
        synchronized(owner.lock){owner.append(w.parent,"child.cancel-dispatched",null);}
        CompletionStage<CommandReply<CommandReceipt.TurnTargeted>> stage;
        try{stage=Objects.requireNonNull(handle.cancelTurn(attempt.turn,attempt.lookup.key()));}
        catch(Throwable uncertain){stage=CompletableFuture.failedFuture(uncertain);}
        // This callback belongs to the original stage. A local timeout/close may end
        // observation and detach the handle, but must never cancel away a late receipt.
        return stage.handle((reply,failure)->{
            if(failure!=null||reply==null){
                cancellationDiagnostic(w,"CHILD_CANCEL_ADMISSION_UNCONFIRMED","child.cancel-admission-unconfirmed");
            }else if(!reply.lookupRef().equals(attempt.lookup)){
                cancellationDiagnostic(w,"CHILD_CANCEL_SOURCE_MISMATCH","child.cancel-source-mismatch");
            }else if(reply instanceof CommandReply.Accepted<?> accepted){
                try{retainCancellation(w,attempt,accepted.receipt());}
                catch(RuntimeException mismatch){cancellationDiagnostic(w,"CHILD_CANCEL_SOURCE_MISMATCH","child.cancel-source-mismatch");}
            }else if(reply instanceof CommandReply.Rejected<?>){
                cancellationDiagnostic(w,"CHILD_CANCEL_REJECTED","child.cancel-rejected");
            }else{
                cancellationDiagnostic(w,"CHILD_CANCEL_ADMISSION_UNCONFIRMED","child.cancel-admission-unconfirmed");
            }
            return observeCancellation(w,attempt);
        }).thenCompose(observation->observation);
    }

    private CompletionStage<Void> observeCancellation(Work w,Cancellation attempt){
        SessionHandle handle=attempt.handle();
        if(handle==null||runtime.closed())return CompletableFuture.completedFuture(null);
        CompletionStage<CommandLookup> stage;
        try{stage=Objects.requireNonNull(handle.command(attempt.lookup.key()));}
        catch(Throwable unavailable){
            cancellationDiagnostic(w,"CHILD_CANCEL_LOOKUP_UNAVAILABLE","child.cancel-lookup-unavailable");
            return CompletableFuture.completedFuture(null);
        }
        return stage.handle((lookup,failure)->{
            if(failure!=null||lookup==null){
                cancellationDiagnostic(w,"CHILD_CANCEL_LOOKUP_UNAVAILABLE","child.cancel-lookup-unavailable");
                return null;
            }
            try{
                if(!lookup.scope().equals(attempt.lookup.scope()))throw reject("CHILD_CANCEL_SOURCE_MISMATCH");
                var command=lookup.commandView().orElse(null);
                if(command==null){
                    // Absence at this cut never proves non-admission or permits a new key.
                    cancellationDiagnostic(w,"CHILD_CANCEL_ADMISSION_UNCONFIRMED","child.cancel-lookup-unconfirmed");
                    return null;
                }
                retainCancellation(w,attempt,command.receipt());
                var control=command.control().orElseThrow(()->reject("CHILD_CANCEL_SOURCE_MISMATCH"));
                if(!control.commandRef().equals(command.receipt().commandRef())||!control.target().equals(command.receipt().result()))
                    throw reject("CHILD_CANCEL_SOURCE_MISMATCH");
                synchronized(owner.lock){
                    attempt.observation=lookup;
                    owner.append(w.parent,"child.cancel-observed-"+control.application().state().name().toLowerCase(Locale.ROOT),null);
                }
            }catch(RuntimeException mismatch){
                cancellationDiagnostic(w,"CHILD_CANCEL_SOURCE_MISMATCH","child.cancel-source-mismatch");
            }
            return null;
        });
    }

    private void retainCancellation(Work w,Cancellation attempt,CommandReceipt receipt){
        synchronized(owner.lock){
            if(receipt.kind()!=CommandReceipt.Kind.CANCEL_TURN
                ||!receipt.commandRef().scope().equals(attempt.lookup.scope())
                ||!(receipt.result() instanceof CommandReceipt.TurnTargeted target)
                ||!target.turnRef().equals(attempt.turn))throw reject("CHILD_CANCEL_SOURCE_MISMATCH");
            if(attempt.receipt!=null&&!attempt.receipt.equals(receipt))throw reject("CHILD_CANCEL_SOURCE_MISMATCH");
            if(attempt.receipt==null){attempt.receipt=receipt;owner.append(w.parent,"child.cancel-accepted",null);}
        }
    }

    private void cancellationDiagnostic(Work w,String code,String event){
        synchronized(owner.lock){
            // This existing field is a retained first diagnostic, not a current
            // cancellation state. Never replace a prior failure or the business delivery.
            if(w.failure==null)w.failure=code;
            owner.append(w.parent,event,null);
        }
    }

    void ownerClosed() {
        synchronized (owner.lock) {
            Set<AgentSession.TurnEntry> affected = new LinkedHashSet<>();
            for (Work w : work.values()) {
                if (!unresolved(w)) continue;
                w.closed = true;
                if (w.failure == null) w.failure = "CHILD_OWNER_CLOSED";
                // Ending this owner's barrier is neither child adoption nor a user settlement command.
                w.delivered.completeExceptionally(reject("CHILD_OWNER_CLOSED"));
                affected.add(w.parent);
            }
            for (AgentSession.TurnEntry parent : affected) {
                parent.workRevision++;
                owner.append(parent, "child.owner-closed", null);
                owner.finishChildBarrier(parent);
            }
        }
    }

    void cancelParent(AgentSession.TurnEntry turn,CommandRef cause){
        List<Work> originals;
        synchronized(owner.lock){
            originals=work.values().stream().filter(w->w.parent==turn&&unresolved(w)).toList();
            for(var w:originals){w.closed=true;w.parentCancelCause=cause;w.settlement=new ChildWorkResponse.Settlement(cause,ChildSettlementRequest.Disposition.NOT_ADOPTED,"PARENT_CANCELLED",owner.now());w.delivered.completeExceptionally(reject("CHILD_WORK_NOT_ADOPTED"));}
            if(!originals.isEmpty()){turn.workRevision++;owner.append(turn,"child.cancel-disposition",null);owner.finishChildBarrier(turn);}
        }
        for(var w:originals)cancelOriginal(w);
    }
    Agent tools(Agent base,AgentSession.TurnEntry parent){
        if(base.tools().stream().anyMatch(t->t.spec().name().equals("child_submit")||t.spec().name().equals("child_collect")))throw reject("CHILD_TOOL_NAME_CONFLICT");
        String command="{\"type\":\"object\",\"properties\":{\"scope\":{\"type\":\"string\"},\"commandId\":{\"type\":\"string\"}},\"required\":[\"scope\",\"commandId\"],\"additionalProperties\":false}";
        // The full target set can exceed the Tool description even with legal IDs.
        // Bind each id/digest pair together in the schema; admission still checks the actual target.
        String targets = new String(InternalMaterialCodec.encode(Map.of(
                "enum", runtime.options.targets().stream().map(t -> ChildWorkCodec.target(t.ref())).toList(),
                "type", "object", "additionalProperties", false, "required", List.of("targetId", "bindingRef"),
                "properties", Map.of("targetId", Map.of("type", "string"), "bindingRef", Map.of("type", "string"))),
                32_768).bytes(), StandardCharsets.UTF_8);
        String destination="{\"oneOf\":[{\"type\":\"object\",\"properties\":{\"kind\":{\"const\":\"NEW_SESSION\"},\"target\":" + targets + "},\"required\":[\"kind\",\"target\"],\"additionalProperties\":false},{\"type\":\"object\",\"properties\":{\"kind\":{\"const\":\"FOLLOW_UP\"},\"linkCommand\":"+command+",\"expectedGoalRevision\":{\"type\":\"string\",\"pattern\":\"^[1-9][0-9]*$\"}},\"required\":[\"kind\",\"linkCommand\",\"expectedGoalRevision\"],\"additionalProperties\":false}]}";
        String submitSchema="{\"type\":\"object\",\"properties\":{\"destination\":"+destination+",\"input\":{\"type\":\"string\"}},\"required\":[\"destination\",\"input\"],\"additionalProperties\":false}";
        String collectSchema="{\"type\":\"object\",\"properties\":{\"workCommand\":"+command+",\"goalRevision\":{\"type\":\"string\",\"pattern\":\"^[1-9][0-9]*$\"}},\"required\":[\"workCommand\",\"goalRevision\"],\"additionalProperties\":false}";
        var submit=Tool.builder("child_submit").description("Admit required work in a persistent child Session. "
                + "Use one exact approved target from the schema. Collect the exact returned work before finalizing.").inputSchema(submitSchema).effect(EffectKind.WRITE).timeout(Duration.ofHours(1)).handler((invocation,context)->{
            try{
                checkInvocation(parent,invocation);var request=ChildWorkReader.toolSubmit(invocation.input().raw());
                String key="child-tool-"+InternalMaterialCodec.encode(Map.of("sessionScope",owner.publicRef.scope(),"sessionId",owner.publicRef.sessionId(),"parentTurn",parent.turnRef().turnId(),"runId",invocation.runId().value(),"providerTurn",invocation.turnId().value(),"callId",invocation.callId().value()),16384).digest().substring(7);
                var accepted=submit(TurnRef.of(owner.publicRef,parent.turnRef().turnId()),request,key,owner.actor,parent.childAuthorization);
                var value=observe(accepted.commandRef());String json=new String(ChildWorkCodec.encode(value).bytes(),StandardCharsets.UTF_8);
                return CompletableFuture.completedFuture(ToolResult.successStructured("Required child work admitted; child acceptance is observed separately.",json));
            }catch(RuntimeException failure){return CompletableFuture.completedFuture(ToolResult.terminalFailure("CHILD_SUBMIT_REJECTED",failure instanceof SessionCommandRejectedException e?e.code():"Child submission failed"));}
        }).build();
        var collect=Tool.builder("child_collect").description("Collect exactly one original required child work and revision into this Run. A late earlier revision cannot satisfy another work item.").inputSchema(collectSchema).effect(EffectKind.READ_ONLY).timeout(Duration.ofHours(1)).handler((invocation,context)->{
            try{
                checkInvocation(parent,invocation);var input=ChildWorkReader.toolCollect(invocation.input().raw());Work w;
                synchronized(owner.lock){parent.childAuthorization.run();w=require(input.workCommand());if(w.parent!=parent||w.goal!=input.goalRevision()||w.closed||w.settlement!=null)throw reject("CHILD_COLLECT_TARGET_MISMATCH");}
                return w.delivered.thenCompose(delivery->authorizeSource(w).thenApply(ignored->{
                    synchronized(owner.lock){parent.childAuthorization.run();if(w.closed||w.settlement!=null||parent.outcome!=null)throw reject("CHILD_COLLECT_CLOSED");
                        if(!w.deliveryObservedAt.isBefore(w.deadline))return ToolResult.terminalFailure("CHILD_SOURCE_UNAVAILABLE","Original child collection deadline expired; explicit failure settlement is required");
                        var payload=new LinkedHashMap<String,Object>(ChildWorkCodec.delivery(delivery));payload.put("workCommand",ChildWorkCodec.command(w.accepted.commandRef()));payload.put("goalRevision",Long.toString(w.goal));
                        var result=ToolResult.successStructured(delivery.text(),new String(InternalMaterialCodec.encode(payload,1048576).bytes(),StandardCharsets.UTF_8));w.selectedResults.putIfAbsent(invocation.callId().value(),result.payload());return result;
                    }
                })).exceptionally(failure->ToolResult.terminalFailure("CHILD_SOURCE_UNAVAILABLE","Original child source unavailable; explicit failure settlement is required"));
            }catch(RuntimeException failure){return CompletableFuture.completedFuture(ToolResult.terminalFailure("CHILD_COLLECT_REJECTED","Exact child source could not be selected"));}
        }).build();
        List<Tool> tools=new ArrayList<>(base.tools());tools.add(submit);tools.add(collect);
        var builder=Agent.builder().id(base.id()).version(base.version()).instructions(base.instructions()).model(base.model()).tools(tools).modelOptions(base.modelOptions()).metadata(base.metadata());base.outputSchema().ifPresent(builder::outputSchema);return builder.build();
    }
    private void checkInvocation(AgentSession.TurnEntry parent,ToolInvocation invocation){synchronized(owner.lock){parent.childAuthorization.run();if(parent.executionId==null||!parent.executionId.equals(invocation.runId().value())||parent.outcome!=null||parent.status.terminal())throw reject("CHILD_PARENT_RUN_MISMATCH");}}
    private static SessionCommandRejectedException reject(String code){return new SessionCommandRejectedException(code);}
}
