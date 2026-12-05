package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.context.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalSessionForkTest {
    @Test void forkRetainsClosedHistoryAcrossRunsReusingProviderCallIds() throws Exception {
        var providers = new AtomicInteger();
        var tools = new AtomicInteger();
        List<ModelRequest> requests = new CopyOnWriteArrayList<>();
        var read = io.github.ohyusu.longo.api.Tool.builder("read")
                .description("Read and finish").effect(io.github.ohyusu.longo.api.tool.EffectKind.READ_ONLY)
                .completesRun().synchronous((invocation, context) -> {
                    tools.incrementAndGet();
                    return io.github.ohyusu.longo.api.tool.ToolResult.success("original result");
                }).build();
        AgentModel model = new AgentModel() {
            public String id() { return "fork-reused-call"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                requests.add(request);
                int number = providers.incrementAndGet();
                var calls = number <= 2 ? List.of(new io.github.ohyusu.longo.api.tool.ToolCall(
                        io.github.ohyusu.longo.api.identity.ToolCallId.of("reused-call"), "read", "{}"))
                        : List.<io.github.ohyusu.longo.api.tool.ToolCall>of();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("fork-reused-" + number), calls.isEmpty() ? "done" : "", calls)));
            }
        };
        try (var owner = HarnessAgent.builder(Agent.builder().id("fork-reused-agent").instructions("read then answer")
                .model(model).tool(read).build(), AgentHarness.builder().build())
                .maxSessionUpdates(1).forks(LocalSessionForks.LOCAL_LIMITS).build()) {
            var access = owner.sessionAccess();
            var parent = ParentScopeRef.of(get(access.creationScope()).scope());
            var created = (CommandReceipt.SessionCreated) accepted(get(access.createSession(parent,
                    CreateSessionRequest.defaults(), CommandKey.of("source")))).result();
            var source = access.session(created.sessionRef());
            accepted(get(source.updateSession(new UpdateSessionRequest(0, OptionalLong.empty(), OptionalLong.empty(),
                    OptionalLong.empty(), OptionalLong.of(4), Set.of()), CommandKey.of("bounded-history"))));
            for (int number = 1; number <= 2; number++) {
                var accepted = (CommandReceipt.TurnAccepted) accepted(get(source.submit(
                        SubmitRequest.text("input-" + number), CommandKey.of("input-" + number)))).result();
                assertEquals(TurnView.Termination.Reason.COMPLETED,
                        settle(source, accepted.turnRef()).progress().termination().orElseThrow().reason());
            }
            var resolve = LocalSessionAccess.class.getDeclaredMethod("resolve", SessionRef.class, LocalSessionAccess.Permission.class);
            resolve.setAccessible(true);
            var original = (AgentSession) resolve.invoke(access, source.ref(), LocalSessionAccess.Permission.READ);
            var retained = List.copyOf(original.committed);
            assertEquals(8, retained.size());
            assertEquals(2, retained.stream().filter(entry -> !entry.message().toolCalls().isEmpty())
                    .map(SessionEntry::runId).distinct().count());
            var request = new ForkSessionRequest(source.ref(), new ForkSessionRequest.Prefix(8), CreateSessionRequest.defaults());
            var forkReply = get(access.forkSession(parent, request, CommandKey.of("fork-reused")));
            assertTrue(forkReply instanceof CommandReply.Accepted<?>, () -> forkReply instanceof CommandReply.Rejected rejected
                    ? rejected.error().code() : forkReply.toString());
            var receipt = accepted(forkReply);
            assertSame(receipt, accepted(get(access.forkSession(parent, request, CommandKey.of("fork-reused")))));
            var forked = (CommandReceipt.SessionForked) receipt.result();
            assertEquals(8, forked.targetInitialHistoryHead());
            var target = access.session(forked.sessionRef());
            var targetOwner = (AgentSession) resolve.invoke(access, target.ref(), LocalSessionAccess.Permission.READ);
            assertEquals(retained, targetOwner.committed);
            assertTrue(targetOwner.turns.isEmpty());
            var next = (CommandReceipt.TurnAccepted) accepted(get(target.submit(
                    SubmitRequest.text("use inherited"), CommandKey.of("next")))).result();
            assertEquals(TurnView.Termination.Reason.COMPLETED,
                    settle(target, next.turnRef()).progress().termination().orElseThrow().reason());
            assertAll(
                    () -> assertEquals(3, providers.get()),
                    () -> assertEquals(2, tools.get()),
                    () -> assertEquals(retained, original.committed),
                    () -> assertEquals(retained, targetOwner.committed.subList(0, retained.size())),
                    () -> assertTrue(requests.get(2).messages().stream().anyMatch(message -> message.id().value().equals("fork-reused-2"))),
                    () -> assertFalse(requests.get(2).messages().stream().anyMatch(message -> message.id().value().equals("fork-reused-1"))));
        }
    }
    @Test void sameKeyPublishesOneTargetAndNextProviderUsesExactOldPrefix() throws Exception {
        try(var f=new Fixture(false)) {
            var source=f.create("source"); f.finish(source,"A","a");
            long cut=f.original(source).historyHead;
            var old=List.copyOf(f.original(source).committed);
            f.finish(source,"B","b");
            var request=new ForkSessionRequest(source.ref(),new ForkSessionRequest.Prefix(cut),CreateSessionRequest.defaults());
            var pool=Executors.newFixedThreadPool(8); var start=new CountDownLatch(1);
            var results=new ArrayList<Future<CommandReceipt>>();
            try {
                for(int i=0;i<8;i++)results.add(pool.submit(()->{start.await();return accepted(get(f.access.forkSession(f.parent,request,CommandKey.of("fork"))));}));
                start.countDown();var receipt=results.get(0).get(8,TimeUnit.SECONDS);
                for(var result:results)assertSame(receipt,result.get(8,TimeUnit.SECONDS));
                assertEquals(CommandReceipt.Kind.FORK_SESSION,receipt.kind());
                var value=(CommandReceipt.SessionForked)receipt.result();
                assertEquals(cut,value.targetInitialHistoryHead());assertEquals(2,f.calls.get());
                var target=f.access.session(value.sessionRef());
                assertEquals(old,f.original(target).committed);assertTrue(f.original(target).turns.isEmpty());
                assertSame(receipt,get(f.access.creationCommand(CommandLookupRef.of(f.parent.value(),CommandKey.of("fork")))).commandView().orElseThrow().receipt());
                f.finish(target,"new","new");
                var actual=f.requests.get(2).messages();
                assertTrue(actual.stream().anyMatch(m->m.role()==MessageRole.USER&&m.requireTextOnly().equals("A")));
                assertFalse(actual.stream().anyMatch(m->m.role()==MessageRole.USER&&m.requireTextOnly().equals("B")));
                assertEquals(old,f.original(target).committed.subList(0,old.size()));
                assertEquals(4,f.original(source).historyHead);
            } finally {pool.shutdownNow();}
        }
    }
    @Test void tailReplacementKeepsEmptyFirstPrefixAndQueuedBLosesNoFactsOrKey() throws Exception {
        try(var f=new Fixture(false)) {
            var source=f.create("source");var first=f.finish(source,"A","a");var original=f.original(source);
            var replace=new ForkSessionRequest(source.ref(),new ForkSessionRequest.ReplaceTurn(first.turnRef(),original.historyHead,original.revision),CreateSessionRequest.defaults());
            var result=(CommandReceipt.SessionForked)accepted(get(f.access.forkSession(f.parent,replace,CommandKey.of("replace")))).result();
            assertEquals(0,result.targetInitialHistoryHead());
            var target=f.access.session(result.sessionRef());f.finish(target,"replacement","replacement");
            assertFalse(f.requests.get(1).messages().stream().anyMatch(m->m.role()==MessageRole.USER&&m.requireTextOnly().equals("A")));
            // Hold the real dispatch admission with the original lock while B is already accepted.
            synchronized(original.lock) {
                accepted(get(source.submit(SubmitRequest.text("B"),CommandKey.of("b"))));
                var stale=new ForkSessionRequest(source.ref(),new ForkSessionRequest.ReplaceTurn(first.turnRef(),original.historyHead,original.revision),CreateSessionRequest.defaults());
                var refusal=assertInstanceOf(CommandReply.Rejected.class,get(f.access.forkSession(f.parent,stale,CommandKey.of("must-remain-absent"))));
                assertEquals("PRECONDITION_FAILED",refusal.error().code());
                assertTrue(get(f.access.creationCommand(CommandLookupRef.of(f.parent.value(),CommandKey.of("must-remain-absent")))).commandView().isEmpty());
                assertEquals(2,original.committed.size());assertEquals(2,original.turns.size());
                accepted(get(f.access.forkSession(f.parent,new ForkSessionRequest(source.ref(),new ForkSessionRequest.Prefix(2),CreateSessionRequest.defaults()),CommandKey.of("explicit-prefix"))));
            }
        }
    }
    @Test void memoryProvenanceSurvivesForkAndRevocationRemovesDerivedHistoryOnly() throws Exception {
        try(var f=new Fixture(true)) {
            var material=f.create("material");var parent=f.create("parent");
            var input=accepted(get(material.submit(SubmitRequest.text("private source"),CommandKey.of("input"))));
            settle(material,((CommandReceipt.TurnAccepted)input.result()).turnRef());
            var scope=get(material.memory()).scope();var source=new MemorySourceRef.SubmissionSource(material.ref(),input.commandRef());
            var claim=((CommandReceipt.MemoryClaimCommitted)accepted(get(material.contributeMemory(new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,"preference",Optional.empty(),Optional.empty(),List.of(source)),CommandKey.of("claim")))).result()).claim();
            var used=accepted(get(parent.submit(SubmitRequest.text("use").withMemory(new MemoryUse(scope,List.of(claim.version()))),CommandKey.of("use"))));
            settle(parent,((CommandReceipt.TurnAccepted)used.result()).turnRef());
            var parentEntries=List.copyOf(f.original(parent).committed);
            var fork=f.fork(parent,"fork");f.finish(fork,"next","next");
            assertTrue(f.requests.get(2).messages().stream().anyMatch(m->m.id().value().equals("answer2")));
            accepted(get(material.revokeMemorySource(new MemoryRevokeRequest(scope,source,1),CommandKey.of("revoke"))));
            f.finish(fork,"independent","independent");
            assertFalse(f.requests.get(3).messages().stream().anyMatch(m->m.id().value().equals("answer2")||m.id().value().equals("answer3")));
            assertTrue(f.requests.get(3).messages().stream().anyMatch(m->m.role()==MessageRole.USER&&m.requireTextOnly().equals("use")));
            assertEquals(parentEntries,f.original(parent).committed);
            assertTrue(f.original(fork).committed.stream().anyMatch(e->e.message().id().value().equals("answer2")));
        }
    }
    @Test void forkOfForkRetainsOriginalIdentityAndDepthBoundRejectsWithoutKey() throws Exception {
        try(var f=new Fixture(false)) {
            var source=f.create("source");f.finish(source,"source","input");var original=List.copyOf(f.original(source).committed);
            var first=f.fork(source,"first");var second=f.fork(first,"second");
            assertEquals(original,f.original(second).committed);
            assertTrue(f.original(second).forkOrigin.origins.values().stream().allMatch(source.ref()::equals));
            var third=f.fork(second,"third");
            var bad=get(f.access.forkSession(f.parent,new ForkSessionRequest(third.ref(),new ForkSessionRequest.Prefix(2),CreateSessionRequest.defaults()),CommandKey.of("too-deep")));
            assertInstanceOf(CommandReply.Rejected.class,bad);
            assertTrue(get(f.access.creationCommand(CommandLookupRef.of(f.parent.value(),CommandKey.of("too-deep")))).commandView().isEmpty());
        }
    }
    @Test void inheritedContextUsesOriginalNonblockingFenceAndRejectsRevokedSource() throws Exception {
        try(var f=new ContextFixture()) {
            var parent=ParentScopeRef.of(get(f.access.creationScope()).scope());
            var original=f.original(f.source);long head=original.historyHead;
            var receipt=accepted(get(f.access.forkSession(parent,new ForkSessionRequest(f.source.ref(),new ForkSessionRequest.Prefix(head),CreateSessionRequest.defaults()),CommandKey.of("fork-context"))));
            var target=f.access.session(((CommandReceipt.SessionForked)receipt.result()).sessionRef());
            var first=f.submit(target,SubmitRequest.text("inherited"),"inherited");
            assertEquals(TurnView.Termination.Reason.COMPLETED,settle(target,first).progress().termination().orElseThrow().reason());
            assertEquals(3,f.providerEntries.get());
            assertFalse(LocalContextLineage.freeze(f.original(target),f.original(target).committed.stream().map(SessionEntry::message).toList(),List.of()).operations().isEmpty());
            f.documentAllowed.set(false);
            var blocked=f.submit(target,SubmitRequest.text("blocked"),"blocked");
            assertNotEquals(TurnView.Termination.Reason.COMPLETED,settle(target,blocked).progress().termination().orElseThrow().reason());
            assertEquals(3,f.providerEntries.get());assertEquals(head,original.historyHead);
        }
    }
    @Test void missingOriginalLineageIsRejectedBeforeTargetAllocation() throws Exception {
        try(var f=new Fixture(true)) {
            var source=f.create("source");f.finish(source,"input","input");var original=f.original(source);
            var owned=original.memoryLineage.get(MessageId.of("answer1"));original.privateEvidence.remove(owned.value().materialRef());
            var request=new ForkSessionRequest(source.ref(),new ForkSessionRequest.Prefix(original.historyHead),CreateSessionRequest.defaults());
            assertFalse(get(f.access.forkSession(f.parent,request,CommandKey.of("damaged"))) instanceof CommandReply.Accepted<?>);
            assertTrue(get(f.access.creationCommand(CommandLookupRef.of(f.parent.value(),CommandKey.of("damaged")))).commandView().isEmpty());
            assertEquals(1,f.calls.get());
        }
    }
    @Test void prefixRetainsOnlyItsProofClosureAndMissingForkRootBlocksNextProvider() throws Exception {
        try(var f=new Fixture(true)) {
            var source=f.create("source");f.finish(source,"A","a");
            var unrelated=InternalMaterialCodec.encode(Map.of("schema","private-later/1","value","later secret"),4096);
            f.original(source).privateEvidence.put(unrelated.digest(),unrelated.bytes());
            var target=f.fork(source,"fork");var original=f.original(target);
            assertFalse(original.privateEvidence.containsKey(unrelated.digest()));
            var encoded=new String(original.privateEvidence.get(original.forkOrigin.manifest.digest()),java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(encoded.contains("cfa.fork-source/1"));assertTrue(encoded.contains("LOCAL_SESSION_JOURNAL"));
            original.privateEvidence.remove(original.forkOrigin.manifest.digest());
            var result=f.finish(target,"blocked","blocked");
            assertNotEquals(TurnView.Termination.Reason.COMPLETED,result.progress().termination().orElseThrow().reason());
            assertEquals(1,f.calls.get());
        }
    }
    @Test void committedChildHistoryKeepsOriginalTargetReadFenceWithoutReadoptingOldWork() throws Exception {
        var childAllowed=new AtomicBoolean(true);var childCalls=new AtomicInteger();var parentCalls=new AtomicInteger();
        AgentModel childModel=new AgentModel(){public String id(){return "child-fork";}public ModelCapabilities capabilities(){return ModelCapabilities.minimal();}public CompletionStage<ModelResponse>generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent>e){return CompletableFuture.completedFuture(response(100+childCalls.incrementAndGet()));}};
        try(var child=HarnessAgent.builder(Agent.builder().id("child-fork-agent").instructions("child").model(childModel).build(), AgentHarness.builder().build())
                .maxSessionUpdates(4)
                .maxSessionPauseCauses(4)
                .build()) {
            var childAccess=child.sessionAccess(new CommandIntentInput.IntentActor("host","child",CommandIntentInput.ActorKind.HUMAN),"child-owner",p->p!=LocalSessionAccess.Permission.READ||childAllowed.get());
            var target=ChildSessionTarget.of("child-target",childAccess,ParentScopeRef.of(get(childAccess.creationScope()).scope()),CreateSessionRequest.defaults(),io.github.ohyusu.longo.api.RunLimits.defaults());
            AgentModel parentModel=new AgentModel(){public String id(){return "parent-fork";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}public CompletionStage<ModelResponse>generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent>e){
                int n=parentCalls.incrementAndGet();String name,input;
                if(n==1){name="child_submit";input=new String(InternalMaterialCodec.encode(Map.of("destination",Map.of("kind","NEW_SESSION","target",ChildWorkCodec.target(target.ref())),"input","goal"),1048576).bytes(),java.nio.charset.StandardCharsets.UTF_8);}
                else if(n==2){name="child_collect";var result=r.messages().stream().filter(m->m.role()==MessageRole.TOOL).reduce((a,b)->b).orElseThrow();var work=io.github.ohyusu.longo.protocol.decode.ChildWorkReader.read(result.toolResultPayload().orElseThrow().structuredJson().orElseThrow().getBytes(java.nio.charset.StandardCharsets.UTF_8));input=new String(InternalMaterialCodec.encode(Map.of("workCommand",ChildWorkCodec.command(work.workCommand()),"goalRevision","1"),1048576).bytes(),java.nio.charset.StandardCharsets.UTF_8);}
                else return CompletableFuture.completedFuture(response(n));
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("parent-tool-"+n),"",List.of(new io.github.ohyusu.longo.api.tool.ToolCall(io.github.ohyusu.longo.api.identity.ToolCallId.of("parent-call-"+n),name,input)))));
            }};
            try(var owner=HarnessAgent.builder(Agent.builder().id("parent-fork-agent").instructions("parent").model(parentModel).build(), AgentHarness.builder().build())
                .maxSessionUpdates(4)
                .maxSessionPauseCauses(4)
                .children(new ChildSessionOptions(List.of(target),2,4))
                .forks(LocalSessionForks.LOCAL_LIMITS)
                .build()) {
                var access=owner.sessionAccess();var scope=ParentScopeRef.of(get(access.creationScope()).scope());
                var created=accepted(get(access.createSession(scope,CreateSessionRequest.defaults(),CommandKey.of("create"))));var source=access.session(((CommandReceipt.SessionCreated)created.result()).sessionRef());
                var turn=((CommandReceipt.TurnAccepted)accepted(get(source.submit(SubmitRequest.text("parent goal"),CommandKey.of("parent-input")))).result()).turnRef();
                assertEquals(TurnView.Termination.Reason.COMPLETED,settle(source,turn).progress().termination().orElseThrow().reason());
                var snapshot=get(source.snapshot());
                var fork=(CommandReceipt.SessionForked)accepted(get(access.forkSession(scope,new ForkSessionRequest(source.ref(),new ForkSessionRequest.Prefix(snapshot.historyHead()),CreateSessionRequest.defaults()),CommandKey.of("fork")))).result();
                var handle=access.session(fork.sessionRef());var next=((CommandReceipt.TurnAccepted)accepted(get(handle.submit(SubmitRequest.text("use inherited result"),CommandKey.of("next")))).result()).turnRef();
                assertEquals(TurnView.Termination.Reason.COMPLETED,settle(handle,next).progress().termination().orElseThrow().reason());
                assertEquals(4,parentCalls.get());assertEquals(1,childCalls.get());
                var method=LocalSessionAccess.class.getDeclaredMethod("resolve",SessionRef.class,LocalSessionAccess.Permission.class);method.setAccessible(true);var original=(AgentSession)method.invoke(access,handle.ref(),LocalSessionAccess.Permission.READ);
                assertTrue(original.commands.values().stream().noneMatch(x->x.original.kind()==CommandReceipt.Kind.SUBMIT_CHILD));
                childAllowed.set(false);
                var denied=((CommandReceipt.TurnAccepted)accepted(get(handle.submit(SubmitRequest.text("revoked"),CommandKey.of("denied")))).result()).turnRef();
                assertNotEquals(TurnStatus.SUCCEEDED,get(original.completion(denied.turnId())).status());
                assertEquals(4,parentCalls.get());assertEquals(1,childCalls.get());
            }
        }
    }
    @Test void childResultCommittedBeforeCancellationRemainsUnavailableForFork() throws Exception {
        assertCancelledChildHistoryCannotFork(false);
    }
    @Test void startedChildResultAppendCommittingAfterCancellationRemainsUnavailableForFork() throws Exception {
        assertCancelledChildHistoryCannotFork(true);
    }
    private void assertCancelledChildHistoryCannotFork(boolean appendInFlight) throws Exception {
        var childAllowed=new AtomicBoolean(true);
        var childCalls=new AtomicInteger();var parentCalls=new AtomicInteger();
        var work=new AtomicReference<CommandRef>();
        var boundaryEntered=new CountDownLatch(1);var committed=new CountDownLatch(1);
        var appendBarrier=new Object();
        var projectedInput=new AtomicReference<List<AgentMessage>>();
        var projection=new CompletableFuture<List<AgentMessage>>();
        AgentModel childModel=new AgentModel(){
            public String id(){return "late-child-result";}
            public ModelCapabilities capabilities(){return ModelCapabilities.minimal();}
            public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
                return CompletableFuture.completedFuture(response(100+childCalls.incrementAndGet()));
            }
        };
        try(var child=HarnessAgent.builder(Agent.builder().id("late-child").instructions("child").model(childModel).build(), AgentHarness.builder().build())
                .maxSessionUpdates(4)
                .maxSessionPauseCauses(4)
                .build()){
            var childAccess=child.sessionAccess(new CommandIntentInput.IntentActor("host","child",CommandIntentInput.ActorKind.HUMAN),
                    "child-owner",permission->permission!=LocalSessionAccess.Permission.READ||childAllowed.get());
            var target=ChildSessionTarget.of("late-child-target",childAccess,ParentScopeRef.of(get(childAccess.creationScope()).scope()),
                    CreateSessionRequest.defaults(),io.github.ohyusu.longo.api.RunLimits.defaults());
            AgentModel parentModel=new AgentModel(){
                public String id(){return "late-child-parent";}
                public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
                public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
                    int number=parentCalls.incrementAndGet();String name,input;
                    if(number==1){
                        name="child_submit";input=LocalChildWorkBoundaryTest.json(Map.of("destination",
                                Map.of("kind","NEW_SESSION","target",ChildWorkCodec.target(target.ref())),"input","goal"));
                    }else if(number==2){
                        name="child_collect";
                        var message=request.messages().stream().filter(m->m.role()==MessageRole.TOOL).reduce((a,b)->b).orElseThrow();
                        var accepted=io.github.ohyusu.longo.protocol.decode.ChildWorkReader.read(
                                message.toolResultPayload().orElseThrow().structuredJson().orElseThrow().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        work.set(accepted.workCommand());
                        input=LocalChildWorkBoundaryTest.json(Map.of("workCommand",ChildWorkCodec.command(work.get()),"goalRevision","1"));
                    }else return CompletableFuture.completedFuture(response(number));
                    return CompletableFuture.completedFuture(LocalChildWorkBoundaryTest.tool(name,input));
                }
            };
            ContextProjector projector=new ContextProjector(){
                public io.github.ohyusu.longo.harness.step.ContributionIdentity identity(){
                    return io.github.ohyusu.longo.harness.step.ContributionIdentity.of("hold-child-step","v1");
                }
                public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,
                        io.github.ohyusu.longo.harness.step.HarnessStepContext context){
                    if(!appendInFlight&&messages.stream().anyMatch(LocalSessionForkTest::childCollection)){
                        projectedInput.set(List.copyOf(messages));boundaryEntered.countDown();return projection;
                    }
                    return CompletableFuture.completedFuture(messages);
                }
            };
            try(var owner=HarnessAgent.builder(Agent.builder().id("late-child-parent-agent").instructions("parent").model(parentModel).build(), AgentHarness.builder().contextProjector(projector).build())
                .maxSessionUpdates(4)
                .maxSessionPauseCauses(4)
                .children(new ChildSessionOptions(List.of(target),2,4))
                .forks(LocalSessionForks.LOCAL_LIMITS)
                .build()){
                var access=owner.sessionAccess();var scope=ParentScopeRef.of(get(access.creationScope()).scope());
                var created=accepted(get(access.createSession(scope,CreateSessionRequest.defaults(),CommandKey.of("create"))));
                var source=access.session(((CommandReceipt.SessionCreated)created.result()).sessionRef());
                var resolve=LocalSessionAccess.class.getDeclaredMethod("resolve",SessionRef.class,LocalSessionAccess.Permission.class);
                resolve.setAccessible(true);var original=(AgentSession)resolve.invoke(access,source.ref(),LocalSessionAccess.Permission.READ);
                if(appendInFlight)holdOriginalChildAppend(original,appendBarrier,boundaryEntered,committed);
                TurnRef turn;
                try {
                    synchronized(appendBarrier){
                        turn=((CommandReceipt.TurnAccepted)accepted(get(source.submit(SubmitRequest.text("parent goal"),CommandKey.of("parent-input")))).result()).turnRef();
                        assertTrue(boundaryEntered.await(5,TimeUnit.SECONDS),"The original selected child result reached its exact boundary");
                        accepted(get(source.cancelTurn(turn,CommandKey.of("cancel"))));
                        var stopped=get(source.childWork(work.get()));
                        assertTrue(stopped.adoption().isEmpty());
                        assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,stopped.settlement().orElseThrow().disposition());
                    }
                    if(appendInFlight)assertTrue(committed.await(5,TimeUnit.SECONDS),"The already-started original append must disclose its real committed fact");
                    else projection.complete(projectedInput.get());
                    assertNotEquals(TurnStatus.SUCCEEDED,get(original.completion(turn.turnId())).status());
                    synchronized(original.lock){
                        assertEquals(1,original.committed.stream().filter(entry->childCollection(entry.message())).count());
                    }
                    assertEquals(2,parentCalls.get());assertEquals(1,childCalls.get());
                    long head=get(source.snapshot()).historyHead();
                    var request=new ForkSessionRequest(source.ref(),new ForkSessionRequest.Prefix(head),CreateSessionRequest.defaults());
                    var available=get(access.forkSession(scope,request,CommandKey.of("fork-unselected")));
                    childAllowed.set(false);
                    var revoked=get(access.forkSession(scope,request,CommandKey.of("fork-revoked")));
                    assertAll(
                        ()->assertInstanceOf(CommandReply.Rejected.class,available,"Original NOT_ADOPTED source is unavailable even while READ remains allowed"),
                        ()->assertInstanceOf(CommandReply.Rejected.class,revoked,"Revoking child READ must not leave an unbound inherited result"));
                    assertTrue(get(access.creationCommand(CommandLookupRef.of(scope.value(),CommandKey.of("fork-unselected")))).commandView().isEmpty());
                    assertTrue(get(access.creationCommand(CommandLookupRef.of(scope.value(),CommandKey.of("fork-revoked")))).commandView().isEmpty());
                } finally {
                    projection.complete(projectedInput.get()==null?List.of():projectedInput.get());
                }
            }
        }
    }
    private static boolean childCollection(AgentMessage message){
        return message.role()==MessageRole.TOOL&&message.toolResult().filter(fact->fact.toolName().equals("child_collect")).isPresent();
    }
    private static void holdOriginalChildAppend(AgentSession owner,Object pause,CountDownLatch started,CountDownLatch committed) throws Exception {
        var runnerField=AgentSession.class.getDeclaredField("runner");runnerField.setAccessible(true);
        var runner=(SessionAgentRunner)runnerField.get(owner);
        var storeField=SessionAgentRunner.class.getDeclaredField("store");storeField.setAccessible(true);
        var original=(SessionStore)storeField.get(runner);
        // Test-only scheduling barrier after SessionBoundaryInvoker's STARTED CAS.
        // The exact original entries and owner transaction are forwarded unchanged;
        // no receipt, source state, journal row or cancellation fact is fabricated.
        storeField.set(runner,new SessionStore(){
            public CompletionStage<SessionHead> head(SessionId id){return original.head(id);}
            public CompletionStage<SessionPage> page(SessionCursor cursor,int limit){return original.page(cursor,limit);}
            public CompletionStage<SessionCommit> append(SessionId id,long expected,List<SessionEntry> entries){
                if(entries.stream().noneMatch(entry->childCollection(entry.message())))return original.append(id,expected,entries);
                started.countDown();
                // A monitor acquisition, like the real owner lock, is not cancelled by interruption.
                synchronized(pause){
                    var result=original.append(id,expected,entries);committed.countDown();return result;
                }
            }
        });
    }
    @Test void currentReadPrecedesReplayAndRevocationBeforeResponsePreventsInheritedPublication() throws Exception {
        var readAllowed = new AtomicBoolean(true);
        var calls = new AtomicInteger();
        var entered = new CompletableFuture<Void>();
        var response = new CompletableFuture<ModelResponse>();
        AgentModel model = new AgentModel() {
            public String id() { return "fork-read-boundary"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest r, ModelCallContext c, Consumer<ModelStreamEvent> sink) {
                if (calls.incrementAndGet() == 1) return CompletableFuture.completedFuture(response(1));
                entered.complete(null);
                return response;
            }
        };
        try (var owner = HarnessAgent.builder(Agent.builder().id("fork-read-agent").instructions("answer").model(model).build(), AgentHarness.builder().build())
                .forks(LocalSessionForks.LOCAL_LIMITS)
                .build()) {
            var access = owner.sessionAccess(new CommandIntentInput.IntentActor("host", "actor", CommandIntentInput.ActorKind.HUMAN),
                    "owner", p -> p != LocalSessionAccess.Permission.READ || readAllowed.get());
            var parent = ParentScopeRef.of(get(access.creationScope()).scope());
            var source = access.session(((CommandReceipt.SessionCreated) accepted(get(access.createSession(parent,
                    CreateSessionRequest.defaults(), CommandKey.of("create")))).result()).sessionRef());
            var input = (CommandReceipt.TurnAccepted) accepted(get(source.submit(SubmitRequest.text("source"), CommandKey.of("input")))).result();
            settle(source, input.turnRef());
            var request = new ForkSessionRequest(source.ref(), new ForkSessionRequest.Prefix(get(source.snapshot()).historyHead()), CreateSessionRequest.defaults());
            var receipt = accepted(get(access.forkSession(parent, request, CommandKey.of("fork"))));
            var target = access.session(((CommandReceipt.SessionForked) receipt.result()).sessionRef());
            var method = LocalSessionAccess.class.getDeclaredMethod("resolve", SessionRef.class, LocalSessionAccess.Permission.class);
            method.setAccessible(true);
            var original = (AgentSession) method.invoke(access, target.ref(), LocalSessionAccess.Permission.READ);
            readAllowed.set(false);
            var refusal = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, get(access.forkSession(parent, request, CommandKey.of("fork"))));
            assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDISCLOSED, refusal.reason());
            assertEquals("FORBIDDEN", ((io.github.ohyusu.longo.api.error.ErrorInfo) refusal.errorDeclaration().orElseThrow()).code());
            readAllowed.set(true);
            assertSame(receipt, accepted(get(access.forkSession(parent, request, CommandKey.of("fork")))));
            var next = (CommandReceipt.TurnAccepted) accepted(get(target.submit(SubmitRequest.text("next"), CommandKey.of("next")))).result();
            get(entered);
            readAllowed.set(false);
            response.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("revoked-answer"), "must not publish", List.of())));
            assertNotEquals(TurnStatus.SUCCEEDED, get(original.completion(next.turnRef().turnId())).status());
            assertEquals(2, calls.get());
            assertTrue(original.committed.stream().noneMatch(e -> e.message().id().value().equals("revoked-answer")));
        }
    }
    @Test void missingAncestorManifestBlocksForkOfForkProvider() throws Exception {
        try (var f = new Fixture(false)) {
            var source = f.create("source"); f.finish(source, "A", "a");
            var first = f.fork(source, "first");
            var second = f.fork(first, "second");
            var original = f.original(second);
            original.privateEvidence.remove(f.original(first).forkOrigin.manifest.digest());
            assertNotEquals(TurnView.Termination.Reason.COMPLETED,
                    f.finish(second, "blocked", "blocked").progress().termination().orElseThrow().reason());
            assertEquals(1, f.calls.get());
        }
    }
    static <T>T get(CompletionStage<T> value)throws Exception{return value.toCompletableFuture().get(10,TimeUnit.SECONDS);}
    static CommandReceipt accepted(CommandReply<?> reply){assertInstanceOf(CommandReply.Accepted.class,reply,()->reply.toString());return ((CommandReply.Accepted<?>)reply).receipt();}
    static ModelResponse response(int n){return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"+n),"answer "+n,List.of()));}
    static TurnView settle(SessionHandle session,TurnRef turn)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);do{var result=get(session.turn(turn)).turn();if(result.progress().state()==TurnView.Progress.State.TERMINAL)return result;Thread.sleep(5);}while(System.nanoTime()<end);throw new AssertionError("Turn did not settle");}
    private static void closeAfterFailure(AutoCloseable owned, Throwable failure) {
        try { owned.close(); }
        catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
    }

    static final class Fixture implements AutoCloseable {
        final AtomicInteger calls=new AtomicInteger();final List<ModelRequest> requests=new CopyOnWriteArrayList<>();
        final HarnessAgent owner;final LocalSessionAccess access;final ParentScopeRef parent;
        Fixture(boolean memory)throws Exception {
            AgentModel model=new AgentModel(){public String id(){return "fork-model";}public ModelCapabilities capabilities(){return ModelCapabilities.minimal();}public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> sink){requests.add(r);return CompletableFuture.completedFuture(response(calls.incrementAndGet()));}};
            var ownerBuilder = HarnessAgent.builder(Agent.builder().id("fork-agent").instructions("answer").model(model).build(), AgentHarness.builder().build())
                    .forks(new io.github.ohyusu.longo.api.profile.EffectiveProfile.ForkLimits(3,4096,4096,4_194_304));
            if (memory) {
                ownerBuilder.memory(MemoryOptions.enabled());
            }
            owner = ownerBuilder.build();
            try {
                access=owner.sessionAccess();parent=ParentScopeRef.of(get(access.creationScope()).scope());
            } catch (Exception | Error failure) {
                closeAfterFailure(owner, failure);
                throw failure;
            }
        }
        SessionHandle create(String key)throws Exception{return access.session(((CommandReceipt.SessionCreated)accepted(get(access.createSession(parent,CreateSessionRequest.defaults(),CommandKey.of(key)))).result()).sessionRef());}
        SessionHandle fork(SessionHandle source,String key)throws Exception{return access.session(((CommandReceipt.SessionForked)accepted(get(access.forkSession(parent,new ForkSessionRequest(source.ref(),new ForkSessionRequest.Prefix(original(source).historyHead),CreateSessionRequest.defaults()),CommandKey.of(key)))).result()).sessionRef());}
        TurnView finish(SessionHandle session,String text,String key)throws Exception{var receipt=accepted(get(session.submit(SubmitRequest.text(text),CommandKey.of(key))));return settle(session,((CommandReceipt.TurnAccepted)receipt.result()).turnRef());}
        AgentSession original(SessionHandle handle)throws Exception{var m=LocalSessionAccess.class.getDeclaredMethod("resolve",SessionRef.class,LocalSessionAccess.Permission.class);m.setAccessible(true);return (AgentSession)m.invoke(access,handle.ref(),LocalSessionAccess.Permission.READ);}
        public void close(){owner.close();}
    }
    static final class ContextFixture implements AutoCloseable {
        final AtomicInteger providerEntries = new AtomicInteger();
        final AtomicBoolean documentAllowed = new AtomicBoolean(true), contextAllowed = new AtomicBoolean(true), readAllowed = new AtomicBoolean(true);
        final CompletableFuture<Void> originEntered = new CompletableFuture<>(), lateEntered = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> originResponse = new CompletableFuture<>(), lateResponse = new CompletableFuture<>();
        final HarnessAgent owner; final LocalSessionAccess access; final SessionHandle source, target;
        final MemoryScopeRef scope; final CommandRef preparation; final MemorySourceRef sourceRef;
        ContextFixture() throws Exception {
            var binding = new ContextRetrievalBinding("records", "g1", q -> true,
                q -> CompletableFuture.completedFuture(List.of(new ContextRetrievedDocument("record", "v1", "original secret fact", Optional.empty()))),
                (q, d) -> documentAllowed.get(), (q, d) -> 1.0);
            var options = ContextOptions.of(List.of(new ContextOptions.SummaryPolicy("summary", "g1", "summarize", p -> true)),
                List.of(new ContextOptions.RetrievalPolicy("retrieve", "g1", List.of(binding), p -> true)));
            AgentModel model = new AgentModel() {
                public String id() { return "context-memory-bridge"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest r, ModelCallContext c, Consumer<ModelStreamEvent> sink) {
                    int n = providerEntries.incrementAndGet();
                    if (n == 1) { originEntered.complete(null); return originResponse; }
                    if (r.messages().stream().filter(m -> m.role() == MessageRole.USER).reduce((a,b) -> b).orElseThrow().requireTextOnly().equals("late")) { lateEntered.complete(null); return lateResponse; }
                    return CompletableFuture.completedFuture(response(n));
                }
            };
            owner = HarnessAgent.builder(Agent.builder().id("context-memory-bridge-agent").instructions("answer").model(model).build(), AgentHarness.builder().build())
                .memory(MemoryOptions.enabled())
                .context(options)
                .forks(new io.github.ohyusu.longo.api.profile.EffectiveProfile.ForkLimits(3,4096,4096,4_194_304))
                .build();
            try {
                access = owner.sessionAccess(new CommandIntentInput.IntentActor("host", "owner", CommandIntentInput.ActorKind.HUMAN), "owner",
                        p -> (p != LocalSessionAccess.Permission.USE_CONTEXT || contextAllowed.get())
                                && (p != LocalSessionAccess.Permission.READ || readAllowed.get()));
                source = create("source"); target = create("target"); scope = get(target.memory()).scope();
                var origin = submit(source, SubmitRequest.text("origin"), "origin"); originEntered.get(5, TimeUnit.SECONDS);
                var state = get(source.contextState());
                preparation = accepted(get(source.prepareContext(new ContextPreparationRequest.Retrieval(origin, state.contextRevision(), state.committedHistoryHead(), "retrieve", Optional.empty(), "find record", 1), CommandKey.of("retrieve")))).commandRef();
                ContextWorkResponse work = null; long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                do { work = get(source.contextWork(preparation)); if (work.execution() == ContextWorkResponse.Execution.SUCCEEDED) break; Thread.sleep(5); } while (System.nanoTime() < end);
                assertEquals(ContextWorkResponse.Execution.SUCCEEDED, work.execution());
                originResponse.complete(response(1)); assertEquals(TurnView.Termination.Reason.COMPLETED, settle(source, origin).progress().termination().orElseThrow().reason());
                var candidate = work.candidate().orElseThrow();
                var derived = submit(source, SubmitRequest.text("derive").withContext(new ContextUse(preparation, candidate.materialRef(), candidate.baseContextRevision())), "derive");
                assertEquals(TurnView.Termination.Reason.COMPLETED, settle(source, derived).progress().termination().orElseThrow().reason());
                sourceRef = outputSource(source, derived);
            } catch (Exception | Error failure) {
                closeAfterFailure(this, failure);
                throw failure;
            }
        }
        SessionHandle create(String key) throws Exception {
            var receipt = accepted(get(access.createSession(ParentScopeRef.of(get(access.creationScope()).scope()), CreateSessionRequest.defaults(), CommandKey.of(key))));
            return access.session(((CommandReceipt.SessionCreated)receipt.result()).sessionRef());
        }
        TurnRef submit(SessionHandle session, SubmitRequest request, String key) throws Exception { return ((CommandReceipt.TurnAccepted)accepted(get(session.submit(request, CommandKey.of(key)))).result()).turnRef(); }
        TurnView use(MemoryClaim claim, String key) throws Exception { return settle(target, submit(target, SubmitRequest.text(key).withMemory(new MemoryUse(scope, List.of(claim.version()))), key)); }
        MemoryWriteRequest writeRequest() { return new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.INFERENCE, "derived fact", Optional.empty(), Optional.empty(), List.of(sourceRef)); }
        MemoryClaim contribute() throws Exception { return ((CommandReceipt.MemoryClaimCommitted)accepted(get(target.contributeMemory(writeRequest(), CommandKey.of("write")))).result()).claim(); }
        AgentSession original(SessionHandle handle) throws Exception { var method = LocalSessionAccess.class.getDeclaredMethod("resolve", SessionRef.class, LocalSessionAccess.Permission.class); method.setAccessible(true); return (AgentSession)method.invoke(access, handle.ref(), LocalSessionAccess.Permission.READ); }
        MemorySourceRef outputSource(SessionHandle handle, TurnRef turn) throws Exception {
            var session = original(handle);
            synchronized (session.lock) {
                var actual = session.turns.get(turn.turnId());
                var entry = session.committed.stream().filter(e -> e.runId().value().equals(actual.executionId) && e.message().role() == MessageRole.ASSISTANT).reduce((a,b) -> b).orElseThrow();
                var material = PublicContentCodec.messagePayload(entry.message().content());
                return new MemorySourceRef.OutputSource(turn, OutputRef.of("output_" + entry.sequence(), OutputRef.Kind.MESSAGE, material.digest(), material.byteLength(), "application/json"));
            }
        }
        public void close() { originResponse.complete(response(1)); lateResponse.complete(response(3)); owner.close(); }
    }
}
