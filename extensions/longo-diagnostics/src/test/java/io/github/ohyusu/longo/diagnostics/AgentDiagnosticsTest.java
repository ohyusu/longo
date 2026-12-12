package io.github.ohyusu.longo.diagnostics;

import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.util.function.BiFunction;
import java.util.function.Function;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.core.*;
import io.github.ohyusu.longo.core.causal.*;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import io.github.ohyusu.longo.core.diagnostics.DiagnosticValues;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AgentDiagnosticsTest {
    @TempDir Path temporary;
    private static final String SECRET="PRIVATE-prompt-tool-key-example";
    private static final JsonOutputSchema SCHEMA=JsonOutputSchema.of("Result","{\"type\":\"integer\"}");

    @Test void optionsDefaultOffCopyRetainsSharedCapabilityAcrossIndependentRunners() {
        assertTrue(AgentRunnerOptions.defaults().diagnostics().isEmpty());
        AgentDiagnostics recording=AgentDiagnostics.recording(AgentDiagnostics.Limits.defaults());
        AgentRunnerOptions original=AgentRunnerOptions.builder().diagnostics(recording).build();
        assertSame(recording,original.toBuilder().build().diagnostics().orElseThrow());
        AtomicInteger calls=new AtomicInteger();
        try(AgentRunner first=AgentRunners.create(original);AgentRunner second=AgentRunners.create(original)) {
            assertEquals(0,calls.get());
            AgentResult result=first.run(definition(calls),AgentRequest.text(SECRET));
            assertEquals(RunTermination.MODEL_FAILURE,result.termination());assertEquals(1,calls.get());
            first.close();
            AgentResult other=second.run(definition(calls),AgentRequest.text(SECRET));
            assertEquals(RunTermination.MODEL_FAILURE,other.termination());assertEquals(2,calls.get());
            assertNotEquals(result.runId(),other.runId());
            assertTrue(new String(recording.share(result.runId()),StandardCharsets.UTF_8).contains("terminalObserved"));
            assertTrue(new String(recording.share(other.runId()),StandardCharsets.UTF_8).contains("terminalObserved"));
        }
    }
    @Test void realSchemaFailureKeepsOriginalResultAndSharesCausalBoundaryWithoutPayload() {
        AtomicInteger calls=new AtomicInteger();AgentDiagnostics diagnostics=LocalDiagnostics.recording(AgentDiagnostics.Limits.defaults());
        AgentResult original,recorded;
        try(AgentRunner runner=AgentRunners.create()) {original=runner.run(definition(calls),AgentRequest.text(SECRET));}
        try(AgentRunner runner=AgentRunners.create(AgentRunnerOptions.builder().diagnostics(diagnostics).build())) {
            recorded=runner.run(definition(calls),AgentRequest.text(SECRET));
        }
        assertEquals(2,calls.get());assertEquals(original.termination(),recorded.termination());
        assertEquals(original.terminalFailure().orElseThrow().reasonCode(),recorded.terminalFailure().orElseThrow().reasonCode());
        String share=new String(diagnostics.share(recorded.runId()),StandardCharsets.UTF_8);
        assertFalse(share.contains(SECRET));assertFalse(share.contains(recorded.runId().value()));
        assertTrue(share.contains("PROVIDER_REDUCTION"));assertTrue(share.contains("REJECTED_BY_REDUCER"));
        // Component classes are not an original closed JAR distribution. No invented qualification.
        assertTrue(share.contains("REPLAY_IDENTITY_UNAVAILABLE"));
        assertThrows(IllegalStateException.class,()->diagnostics.sensitiveReplay(recorded.runId()));
    }
    @Test void exhaustedCaptureIsGapAndCannotChangeActualFailure() {
        AgentDiagnostics recording=AgentDiagnostics.recording(new AgentDiagnostics.Limits(1,1,1024,256));
        AtomicInteger calls=new AtomicInteger();AgentResult result;
        try(AgentRunner runner=AgentRunners.create(AgentRunnerOptions.builder().diagnostics(recording).build())) {
            result=runner.run(definition(calls),AgentRequest.text(SECRET.repeat(100)));
        }
        assertEquals(RunTermination.MODEL_FAILURE,result.termination());assertEquals(1,calls.get());
        assertTrue(new String(recording.share(result.runId()),StandardCharsets.UTF_8).contains("CAPACITY"));
        assertThrows(IllegalStateException.class,()->recording.sensitiveReplay(result.runId()));
    }
    @Test void pureRecordedReducerFixtureMatchesAndCrossRunOrMissingBlockRefuses() {
        Map<String,Object> fixture=pureFixture();
        assertEquals(1,OfflineProviderReplay.reduceRecorded(fixture,"component-only").rejected());
        Map<String,Object> cross=new LinkedHashMap<>(fixture);cross.put("runId","another-run");
        assertThrows(IllegalArgumentException.class,()->OfflineProviderReplay.reduceRecorded(cross,"component-only"));
        Map<String,Object> missing=new LinkedHashMap<>(fixture);Map<String,Object> blocks=new LinkedHashMap<>(DiagnosticValues.map(fixture.get("blocks")));
        blocks.remove(blocks.keySet().iterator().next());missing.put("blocks",blocks);
        assertThrows(IllegalArgumentException.class,()->OfflineProviderReplay.reduceRecorded(missing,"component-only"));
        Map<String,Object> unknown=new LinkedHashMap<>(fixture);unknown.put("schema","longo.provider-replay/v99");
        assertThrows(IllegalArgumentException.class,()->OfflineProviderReplay.reduceRecorded(unknown,"component-only"));
    }
    @Test void typedCodecRetainsOpaqueStringsAndOriginalRequestOptionTypes() {
        AgentMessage message=AgentMessage.builder(MessageId.of("assistant"),MessageRole.ASSISTANT).text(SECRET)
                .providerContinuation(new ProviderContinuation("provider",Optional.of("model"),"opaque/v1","{\"inputTokens\":42}"))
                .metadata(Map.of("inputTokens","001","opaque","{\"cost\":0.20}")).build();
        ModelResponse response=ModelResponse.completed(message);
        assertEquals(AgentObservationCodec.encodeResponse(response),AgentObservationCodec.encodeResponse(DiagnosticValues.response(DiagnosticValues.response(response))));
        Map<String,AgentMessage> refs=new HashMap<>();Function<AgentMessage,String> retain=m->{String r=DiagnosticValues.digest(DiagnosticValues.encode(AgentObservationCodec.encodeMessage(m)));refs.put(r,m);return r;};
        ModelRequest request=new ModelRequest(List.of(message),List.of(),Map.of("float",0.25f,"long",42L,"decimal",new BigDecimal("0.20")));
        Map<String,Object> encoded=DiagnosticValues.request(request,retain);
        assertEquals(request,DiagnosticValues.request(encoded,refs::get));
        assertEquals(encoded,DiagnosticValues.read(DiagnosticValues.encode(encoded)));
    }
    @Test void privateExportNeverOverwritesAndDuplicateRunIdentityNeverMerges() throws Exception {
        AgentDiagnostics diagnostics=AgentDiagnostics.recording(AgentDiagnostics.Limits.defaults());diagnostics.bindToRunner(this);
        RunId id=RunId.of("same");diagnostics.beginRun(id);diagnostics.beginRun(id);
        assertThrows(IllegalArgumentException.class,()->diagnostics.share(id));
        AgentDiagnostics other=AgentDiagnostics.recording(AgentDiagnostics.Limits.defaults());
        AgentResult result;try(AgentRunner runner=AgentRunners.create(AgentRunnerOptions.builder().diagnostics(other).build())) {
            result=runner.run(definition(new AtomicInteger()),AgentRequest.text(SECRET));
        }
        Path directory=temporary.toRealPath();Files.setPosixFilePermissions(directory,PosixFilePermissions.fromString("rwx------"));
        Path destination=directory.resolve("share.json");var receipt=LocalDiagnostics.share(other,result.runId(),destination);
        assertEquals(receipt.digest(),DiagnosticValues.digest(Files.readAllBytes(destination)));
        assertEquals(PosixFilePermissions.fromString("rw-------"),Files.getPosixFilePermissions(destination));
        byte[] before=Files.readAllBytes(destination);
        assertThrows(FileAlreadyExistsException.class,()->LocalDiagnostics.share(other,result.runId(),destination));
        assertArrayEquals(before,Files.readAllBytes(destination));
    }
    @Test void simultaneousRunsKeepIndependentOriginalDecisions() throws Exception {
        AgentDiagnostics recording=AgentDiagnostics.recording(AgentDiagnostics.Limits.defaults());
        CountDownLatch entered=new CountDownLatch(2);
        Map<String,CompletableFuture<ModelResponse>> responses=Map.of("valid",new CompletableFuture<>(),"invalid",new CompletableFuture<>());
        AgentModel model=new AgentModel() {
            public String id(){return "parallel-controlled";}public ModelCapabilities capabilities(){return ModelCapabilities.structuredOutputModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink) {
                String input=request.messages().get(request.messages().size()-1).requireTextOnly();entered.countDown();return responses.get(input);
            }
        };
        Agent agent=Agent.builder().id("parallel").version("1").instructions("Original parallel inputs").model(model).outputSchema(SCHEMA).build();
        try(AgentRunner runner=AgentRunners.create(AgentRunnerOptions.builder().diagnostics(recording).build())) {
            AgentRunHandle valid=runner.start(agent,AgentRequest.text("valid")),invalid=runner.start(agent,AgentRequest.text("invalid"));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            responses.get("invalid").complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("invalid-response"),SECRET,List.of())));
            responses.get("valid").complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("valid-response"),"7",List.of())));
            assertEquals(RunTermination.COMPLETED,valid.result().toCompletableFuture().get(5,TimeUnit.SECONDS).termination());
            assertEquals(RunTermination.MODEL_FAILURE,invalid.result().toCompletableFuture().get(5,TimeUnit.SECONDS).termination());
            String a=new String(recording.share(valid.id()),StandardCharsets.UTF_8),b=new String(recording.share(invalid.id()),StandardCharsets.UTF_8);
            assertTrue(a.contains("FINAL_CANDIDATE"));assertFalse(a.contains("REJECTED_BY_REDUCER"));assertTrue(b.contains("REJECTED_BY_REDUCER"));
        }
    }
    @Test void identicalBytesAcrossDistinctCarriersConsumeRecordingBudget() {
        AgentDiagnostics diagnostics=AgentDiagnostics.recording(new AgentDiagnostics.Limits(1,8,32768,16384));
        diagnostics.bindToRunner(this);RunId run=RunId.of("identity-cache-budget");var recording=diagnostics.beginRun(run);
        Agent agent=definition(new AtomicInteger());List<AgentMessage> repeated=new ArrayList<>();
        for(int i=0;i<128;i++)repeated.add(AgentMessage.user(MessageId.of("same-rendered-message"),"x".repeat(4096)));
        assertNotSame(repeated.get(0),repeated.get(1));
        assertEquals(AgentObservationCodec.encodeMessage(repeated.get(0)),AgentObservationCodec.encodeMessage(repeated.get(1)));
        ModelRequest request=new ModelRequest(repeated,List.of(),Map.of(),Optional.of(SCHEMA));
        var step=new RunStepBinding(agent,repeated,request,"original-projection");
        AgentLoopState before=AgentLoopState.start(List.of(AgentMessage.system(MessageId.of("system"),"instructions"),
                AgentMessage.user(MessageId.of("input"),"input"))).beginProviderTurn(RunLimits.defaults());
        ModelResponse response=ModelResponse.completed(AgentMessage.assistant(MessageId.of("response"),"1",List.of()));
        assertEquals(-1,recording.providerObserved(TurnId.of("turn"),1,step,before,response,RunLimits.defaults()));
        assertTrue(new String(diagnostics.share(run),StandardCharsets.UTF_8).contains("CAPACITY"));
        assertThrows(IllegalStateException.class,()->diagnostics.sensitiveReplay(run));
    }
    @Test
    void ambiguousSealedRecordCanBeDiscardedWithoutBeingExported() {
        var diagnostics = AgentDiagnostics.recording(new AgentDiagnostics.Limits(1, 4, 36 * 1024, 16384));
        try (var runner = AgentRunners.create(AgentRunnerOptions.builder().diagnostics(diagnostics).build())) {
            var first = runner.run(definition(new AtomicInteger()), AgentRequest.text("first"));
            diagnostics.beginRun(first.runId());
            assertThrows(IllegalArgumentException.class, () -> diagnostics.share(first.runId()));
            diagnostics.discard(first.runId());
            var second = runner.run(definition(new AtomicInteger()), AgentRequest.text("second"));
            assertDoesNotThrow(() -> diagnostics.share(second.runId()));
        }
    }

    @Test
    void completedRecordingsReleaseCaptureOnlyReferencesWithoutLosingReplayMaterial() {
        AgentDiagnostics recording = AgentDiagnostics.recording(
                new AgentDiagnostics.Limits(2, 4, 36 * 1024, 16384), Map.of("scheme", "test-host-assertion"));
        AtomicInteger calls = new AtomicInteger();
        try (AgentRunner runner = AgentRunners.create(
                AgentRunnerOptions.builder().diagnostics(recording).build())) {
            AgentResult first = runner.run(definition(calls), AgentRequest.text("a".repeat(6000)));
            byte[] original = recording.sensitiveReplay(first.runId());
            AgentResult second = runner.run(definition(calls), AgentRequest.text("b".repeat(6000)));

            assertEquals(RunTermination.MODEL_FAILURE, first.termination());
            assertEquals(RunTermination.MODEL_FAILURE, second.termination());
            assertEquals(2, calls.get());
            assertArrayEquals(original, recording.sensitiveReplay(first.runId()));
            assertEquals("longo.provider-replay/v1",
                    DiagnosticValues.read(recording.sensitiveReplay(second.runId())).get("schema"));
            assertEquals("longo.diagnostic-bundle/v1",
                    DiagnosticValues.read(recording.share(second.runId())).get("schema"));
            recording.discard(first.runId());
            assertThrows(IllegalArgumentException.class, () -> recording.share(first.runId()));
            assertDoesNotThrow(() -> recording.sensitiveReplay(second.runId()));
        }
    }
    @Test void noncanonicalOrWrongDigestRefusesBeforeAnyReduction() {
        byte[] bytes=DiagnosticValues.encode(pureFixture());
        assertThrows(IllegalArgumentException.class,()->DiagnosticValues.read((" "+new String(bytes,StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class,()->OfflineProviderReplay.verify(bytes,"sha256:"+"0".repeat(64)));
    }
    @Test void hostIdentityIsDeeplyCopiedWithoutBecomingAuthenticatedProvenance() {
        Map<String,Object> artifact=new LinkedHashMap<>(Map.of("digest","original-host-fact"));
        List<Object> artifacts=new ArrayList<>(List.of(artifact));
        Map<String,Object> identity=new LinkedHashMap<>(Map.of("scheme","test-host-assertion","artifacts",artifacts));
        AgentDiagnostics recording=AgentDiagnostics.recording(AgentDiagnostics.Limits.defaults(),identity);
        artifact.put("digest","mutated");artifacts.clear();identity.clear();
        AgentResult result;
        try(AgentRunner runner=AgentRunners.create(AgentRunnerOptions.builder().diagnostics(recording).build())) {
            result=runner.run(definition(new AtomicInteger()),AgentRequest.text(SECRET));
        }
        Map<String,Object> bundle=DiagnosticValues.read(recording.sensitiveReplay(result.runId()));
        assertEquals(Map.of("scheme","test-host-assertion","artifacts",List.of(Map.of("digest","original-host-fact"))),
                bundle.get("runtimeIdentity"));
        assertFalse(new String(recording.share(result.runId()),StandardCharsets.UTF_8).contains("original-host-fact"));
        // This is an original Host assertion only. It is not passed off as a measured replay identity.
    }
    @Test void runtimeIdentityIsBoundedAndConsumesTheSharedRecordingBudget() {
        var limits=new AgentDiagnostics.Limits(2,1,1024,256);
        assertThrows(IllegalArgumentException.class,()->AgentDiagnostics.recording(
                AgentDiagnostics.Limits.defaults(),Map.of("value","x".repeat(65536))));
        assertThrows(IllegalArgumentException.class,()->AgentDiagnostics.recording(limits,Map.of("value","x".repeat(1024))));
        AgentDiagnostics recording=AgentDiagnostics.recording(limits,Map.of("value","x".repeat(300)));
        recording.bindToRunner(this);recording.beginRun(RunId.of("first"));recording.beginRun(RunId.of("second"));
        assertDoesNotThrow(()->recording.share(RunId.of("first")));
        assertThrows(IllegalArgumentException.class,()->recording.share(RunId.of("second")));
        AgentDiagnostics withoutIdentity=AgentDiagnostics.recording(limits);
        withoutIdentity.bindToRunner(this);withoutIdentity.beginRun(RunId.of("first"));withoutIdentity.beginRun(RunId.of("second"));
        assertDoesNotThrow(()->withoutIdentity.share(RunId.of("second")));
    }
    private static Agent definition(AtomicInteger calls) {
        AgentModel model=new AgentModel() {
            public String id(){return "controlled-local";}public ModelCapabilities capabilities(){return ModelCapabilities.structuredOutputModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink) {
                calls.incrementAndGet();return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("response-"+calls.get()),SECRET,List.of())));
            }
        };
        return Agent.builder().id("diagnostic-test").version("1").instructions(SECRET).model(model).outputSchema(SCHEMA).build();
    }
    // This fixture proves the pure codec/reducer association only; it is never supplied as a trusted runtime identity.
    private static Map<String,Object> pureFixture() {
        Map<String,Object> blocks=new LinkedHashMap<>();
        BiFunction<String,Map<String,Object>,String> retain=(kind,value)->{Map<String,Object> block=Map.of("kind",kind,"value",value);String ref=DiagnosticValues.digest(DiagnosticValues.encode(block));blocks.put(ref,block);return ref;};
        Function<AgentMessage,String> message=m->retain.apply("MESSAGE",AgentObservationCodec.encodeMessage(m));
        RunLimits limits=RunLimits.defaults();Agent agent=definition(new AtomicInteger());
        AgentLoopState before=AgentLoopState.start(List.of(AgentMessage.system(MessageId.of("system"),SECRET),AgentMessage.user(MessageId.of("user"),SECRET))).beginProviderTurn(limits);
        ModelResponse response=ModelResponse.completed(AgentMessage.assistant(MessageId.of("reply"),SECRET,List.of()));
        var decision=AgentCausalReducer.reduce(agent,before,response,limits,new OfflineJsonSchemaValidator());
        Map<String,Object> prepared=Map.of("snapshotIdentity","original-step","modelId",agent.modelId(),"agentId",agent.id().value(),
                "request",DiagnosticValues.request(new ModelRequest(before.messages(),List.of(),Map.of(),Optional.of(SCHEMA)),message));
        Map<String,Object> observation=Map.of("runId","run","ordinal","1","turnId","turn","beforeRef",retain.apply("STATE",DiagnosticValues.state(before,message)),
                "responseRef",retain.apply("RESPONSE",DiagnosticValues.response(response)),"limitsRef",retain.apply("LIMITS",DiagnosticValues.limits(limits)),
                "preparedRef",retain.apply("PREPARED_REQUEST",prepared),"decisionRef",retain.apply("DECISION",DiagnosticValues.decision(decision,message)));
        Map<String,Object> terminal=Map.of("runId","run","termination","MODEL_FAILURE","reasonCode","model.structured-output-invalid","commitOutcomeUnknown",false,
                "usage",DiagnosticValues.usage(decision.observedState().usage()),"stateRef",retain.apply("STATE",DiagnosticValues.state(decision.observedState(),message)),
                "startedAt",Instant.EPOCH.toString(),"finishedAt",Instant.EPOCH.toString());
        return Map.of("schema",AgentDiagnostics.REPLAY_SCHEMA,"sensitivity","LOCAL_SENSITIVE","runId","run","runtimeIdentity",Map.of("component","not-qualified"),
                "observations",List.of(observation),"terminal",terminal,"blocks",Map.copyOf(blocks));
    }
}
