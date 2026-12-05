package io.github.ohyusu.longo.durable;

import com.alibaba.compileflow.durable.runtime.kernel.WaitRequest;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.runtime.codec.DurableValueSerializer;
import com.alibaba.compileflow.durable.runtime.machine.DurableProcessCompiler;
import com.alibaba.compileflow.durable.runtime.program.DurableJavaProgramCompiler;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig;
import com.alibaba.compileflow.engine.core.source.FlowSource;
import com.alibaba.compileflow.engine.tbbpm.parser.TbbpmXmlParser;
import com.alibaba.compileflow.engine.tbbpm.semantic.TbbpmSemanticFrontend;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class DurableAgentContextPreparationTest {
    static final Instant AT = Instant.parse("2026-10-28T00:00:00Z");
    static final Instant DEADLINE = AT.plusSeconds(60), CONTEXT_DEADLINE = AT.plusSeconds(30);
    static final RunId RUN = RunId.of("00000000-0000-0000-0000-000000000081");
    static final String OTHER = "00000000-0000-0000-0000-000000000082", ARTIFACT = "e".repeat(64);
    final TestEvidenceStore evidence = new TestEvidenceStore();
    final ScriptedModel model = new ScriptedModel("model");
    final Agent agent = Agent.builder().id("context-preparation").version("1").instructions("Answer").model(model).build();
    final DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
            AgentHarness.builder().clock(clock(AT)).build(), "0".repeat(64),
            List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64)).withResponseWindow(Duration.ofSeconds(10))),
            List.of(), new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    final DurableAgentDeploymentSource deployments = digest -> digest.value().equals(
            DurableAgentBindingIdentity.create(deployment).digest()) ? Optional.of(deployment) : Optional.empty();
    final DurableProcessEngine processes = (DurableProcessEngine) Proxy.newProxyInstance(
            DurableProcessEngine.class.getClassLoader(), new Class<?>[]{DurableProcessEngine.class},
            (proxy, method, args) -> { throw new AssertionError("Preparation must not call native engine: " + method); });
    final DurableAgentInvocationHistory history = new DurableAgentInvocationHistory(SessionId.of("session"), 7,
            List.of(AgentMessage.user(MessageId.of("previous"), "Prior")));
    final EvidenceDocuments documents = new EvidenceDocuments(evidence);

    @Test void microsecondAdmissionConservativelyFreezesOneNativeWaitDeadline() {
        Instant accepted = AT.plusNanos(123_456_000);
        Instant originalDeadline = accepted.plusSeconds(60);
        Instant requestedContextDeadline = accepted.plusSeconds(30);
        Instant nativeDeadline = AT.plusSeconds(30).plusNanos(123_000_000);
        var prepared = service(accepted).prepareSessionManaged(RUN, deployment, request(), accepted,
                originalDeadline, history, requestedContextDeadline, true, false);
        assertEquals(nativeDeadline, prepared.contextOrigin().deadline());
        assertEquals(accepted, prepared.foreground().acceptedAt());
        assertEquals(originalDeadline, prepared.foreground().deadline());
        assertEquals(DurableContextFrame.loading(prepared.contextOrigin()),
                documents.read(prepared.context().orElseThrow().frameRef(), DurableContextFrame.class));
        var wait = new WaitRequest(
                DurableManagedProcess.CONTEXT_WAIT_NODE, "contextChanged", null, prepared.contextOrigin().deadline(), Map.of());
        assertEquals(nativeDeadline, wait.deadlineAt());
        assertTrue(wait.deadlineAt().isBefore(requestedContextDeadline));
        assertThrows(IllegalArgumentException.class, () -> new WaitRequest(
                DurableManagedProcess.CONTEXT_WAIT_NODE, "contextChanged", null, requestedContextDeadline, Map.of()));
        var mapper = JsonMapper.builder().build();
        var restored = mapper.readValue(mapper.writeValueAsBytes(prepared), DurableAgentManagedPreparedStart.class);
        assertEquals(prepared, restored);
        assertEquals(prepared.context().orElseThrow(), service(accepted.plusSeconds(3600)).prepareNative(restored).input().get("contextController"));
    }

    @Test void contextWindowWithoutOneWholeFutureMillisecondIsRejectedBeforeRetainingEvidence() {
        Instant accepted = AT.plusNanos(123_456_000);
        assertThrows(IllegalArgumentException.class, () -> service(accepted).prepareSessionManaged(RUN, deployment,
                request(), accepted, accepted.plusSeconds(60), history, AT.plusNanos(123_999_000), true, false));
        assertTrue(evidence.content.isEmpty());
        assertTrue(evidence.receipts.isEmpty());
        assertTrue(model.requests().isEmpty());
    }

    @Test void originCannotBypassNativeWaitPrecisionAfterAdmission() {
        assertThrows(IllegalArgumentException.class,
                () -> new Origin(1, RUN.value(), "a".repeat(64), CONTEXT_DEADLINE.plusNanos(1_000)));
        assertEquals(CONTEXT_DEADLINE, new Origin(1, RUN.value(), "a".repeat(64), CONTEXT_DEADLINE).deadline());
    }

    @Test void serializedEnvelopeRestoresBothInitialRootsWithoutChangingOriginalBudgets() {
        var prepared = prepare(DEADLINE);
        var mapper = JsonMapper.builder().build();
        var restored = mapper.readValue(mapper.writeValueAsBytes(prepared), DurableAgentManagedPreparedStart.class);
        assertEquals(prepared, restored);
        var foreground = new DurableAgentProcessActions(deployments, evidence, clock(AT)).frame(restored.foreground().continuation());
        assertEquals(DurableAgentFrame.SCHEMA_VERSION, foreground.schemaVersion());
        assertEquals(history.descriptor(), foreground.invocationHistory());
        assertEquals(DEADLINE, Instant.parse(foreground.deadline()));
        assertEquals(AT, restored.foreground().acceptedAt());
        assertEquals(new Origin(1, RUN.value(), restored.foreground().continuation().frameRef(), CONTEXT_DEADLINE), restored.contextOrigin());
        assertEquals(DurableContextFrame.loading(restored.contextOrigin()), documents.read(restored.context().orElseThrow().frameRef(), DurableContextFrame.class));
        int retained = evidence.content.size();
        var later = service(AT.plusSeconds(86400)).prepareNative(restored);
        assertEquals(restored.foreground().continuation(), later.input().get("continuation"));
        assertEquals(restored.context().orElseThrow(), later.input().get("contextController"));
        assertEquals(retained, evidence.content.size());
        assertTrue(evidence.receipts.isEmpty());
        assertTrue(model.requests().isEmpty());
        assertTrue(deployment.executionRegistration().isEmpty());
        assertEquals(DurableAgentBindingIdentity.create(deployment).digest(), prepared.foreground().bindingDigest());
    }

    @Test void actualCfCompilerAndInitialInputSerializerAcceptBothOriginalContinuations() {
        var prepared = prepare(DEADLINE);
        var input = service(AT).prepareNative(prepared);
        var definition = (ProcessDefinition.Inline) input.definition();
        assertEquals(DurableManagedProcess.DEFINITION.code(), definition.code());
        assertEquals(EvidenceDigests.sha256(definition.content().getBytes(StandardCharsets.UTF_8)),
                prepared.foreground().processDefinitionDigest());
        var parsed = TbbpmXmlParser.getInstance().parse(FlowSource.of(definition.code(), definition.content().getBytes(StandardCharsets.UTF_8)));
        var machine = new DurableProcessCompiler().lower(new TbbpmSemanticFrontend().compile(parsed));
        assertNotNull(new DurableJavaProgramCompiler(JavaDiagnosticsConfig.defaults()).compile(machine, getClass().getClassLoader()));
        var serializer = new DurableValueSerializer(machine);
        var decoded = serializer.decode(serializer.encodeStart(serializer.encodeInput(input.input())));
        assertEquals(input.input(), decoded.onlyFrontier().variables());
        assertEquals(Set.of("continuation", "managedBranches", "contextController"), input.input().keySet());
        assertEquals(RUN.value(), input.runId().value());
    }

    @Test void managedPreparationCannotUsePlainGraphAndPlainInputStaysMinimal() {
        var prepared = prepare(DEADLINE);
        assertThrows(IllegalStateException.class, () -> service(AT).prepareNative(prepared.foreground()));
        var plain = service(AT).prepareSession(RUN, deployment, request(), AT, DEADLINE, history);
        var old = service(AT).prepareNative(plain);
        assertEquals(DurableAgentProcess.DEFINITION.code(), old.definition().code());
        assertEquals(Set.of("continuation"), old.input().keySet());
        assertEquals(plain.continuation(), prepared.foreground().continuation());
        assertNotEquals(plain.processDefinitionDigest(), prepared.foreground().processDefinitionDigest());
        assertEquals(DurableAgentService.bundledProcessDefinitionDigest(), plain.processDefinitionDigest());
        assertEquals(7, JsonMapper.builder().build().valueToTree(plain).size());
        assertThrows(IllegalStateException.class, () -> service(AT).prepareNative(
                new DurableAgentManagedPreparedStart(1, plain, prepared.controllerDeadline(), prepared.context(), Optional.empty())));
    }

    @Test void invalidSchemaRunAndRouteFailClosedWithoutInventingDisabledOrigins() {
        var p = prepare(DEADLINE);
        assertThrows(IllegalArgumentException.class, () -> new DurableAgentManagedPreparedStart(
                2, p.foreground(), p.controllerDeadline(), p.context(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new DurableAgentManagedPreparedStart(
                1, p.foreground(), p.controllerDeadline(), Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new DurableAgentManagedPreparedStart(
                1, p.foreground(), p.controllerDeadline(), Optional.of(new DurableContextContinuation(
                        OTHER, p.context().orElseThrow().frameRef(), "LOAD", null)), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new DurableAgentManagedPreparedStart(
                1, p.foreground(), p.controllerDeadline(), Optional.of(new DurableContextContinuation(
                        RUN.value(), p.context().orElseThrow().frameRef(), "WAIT", RUN.value())), Optional.empty()));
        assertThrows(IllegalStateException.class, p::childOrigin);
    }

    @Test void everyPreparedFieldIsRequiredWhileDisabledChildRemainsExplicitlyAbsent() {
        var p = prepare(DEADLINE);
        var mapper = JsonMapper.builder().build();
        var original = mapper.valueToTree(p);
        assertEquals(5, original.size());
        assertTrue(original.get("child").isNull());
        for (String field : List.of("schemaVersion", "foreground", "controllerDeadline", "context", "child")) {
            var changed = original.deepCopy();
            ((tools.jackson.databind.node.ObjectNode) changed).remove(field);
            assertThrows(RuntimeException.class, () -> mapper.treeToValue(changed, DurableAgentManagedPreparedStart.class));
        }
    }

    @Test void contextDeadlineMustBeExplicitBoundedAndCannotExtendOriginalAbsoluteDeadline() {
        for (Instant bad : List.of(AT, AT.minusSeconds(1), DEADLINE.plusNanos(1000), CONTEXT_DEADLINE.plusNanos(1), Instant.MAX)) {
            assertThrows(IllegalArgumentException.class, () -> service(AT).prepareSessionManaged(
                    RUN, deployment, request(), AT, DEADLINE, history, bad, true, false));
        }
        assertThrows(NullPointerException.class, () -> service(AT).prepareSessionManaged(
                RUN, deployment, request(), AT, DEADLINE, history, null, true, false));
        assertTrue(evidence.content.isEmpty());
        var p = prepare(DEADLINE);
        assertThrows(IllegalArgumentException.class, () -> new DurableAgentManagedPreparedStart(1, p.foreground(),
                DEADLINE.plusSeconds(1), p.context(), Optional.empty()));
    }

    @Test void substitutedControllerFrameCannotChangeFrozenOriginOrAdvanceInitialState() {
        var p = prepare(DEADLINE);
        for (var origin : List.of(new Origin(1, OTHER, p.contextOrigin().foregroundFrameRef(), CONTEXT_DEADLINE),
                new Origin(1, RUN.value(), "b".repeat(64), CONTEXT_DEADLINE),
                new Origin(1, RUN.value(), p.contextOrigin().foregroundFrameRef(), CONTEXT_DEADLINE.plusSeconds(1)))) {
            var c = new DurableContextContinuation(RUN.value(),documents.save(DurableContextFrame.loading(origin)),"LOAD",null);
            assertThrows(IllegalArgumentException.class, () -> service(AT).prepareNative(
                    new DurableAgentManagedPreparedStart(1, p.foreground(), p.controllerDeadline(), Optional.of(c), Optional.empty())));
        }
        var progressed = new DurableContextFrame(1,p.contextOrigin(),DurableContextFrame.Route.WAIT,null,null,null,null,RUN.value());
        var c = new DurableContextContinuation(RUN.value(),documents.save(progressed),"LOAD",null);
        assertThrows(IllegalArgumentException.class, () -> service(AT).prepareNative(
                new DurableAgentManagedPreparedStart(1, p.foreground(), p.controllerDeadline(), Optional.of(c), Optional.empty())));
    }

    @Test void changedForegroundBudgetDefinitionAndMissingHistoricalMaterialRefuseNativeInput() {
        var p = prepare(DEADLINE); var f = p.foreground();
        var extended = new DurableAgentPreparedStart(f.runId(), f.acceptedAt(), DEADLINE.plusSeconds(1),
                f.bindingDigest(), f.applicationArtifactDigest(), f.processDefinitionDigest(), f.continuation());
        assertThrows(IllegalArgumentException.class, () -> service(AT).prepareNative(
                new DurableAgentManagedPreparedStart(1, extended, p.controllerDeadline(), p.context(), Optional.empty())));
        var definition = new DurableAgentPreparedStart(f.runId(), f.acceptedAt(), f.deadline(),
                f.bindingDigest(), f.applicationArtifactDigest(), "b".repeat(64), f.continuation());
        assertThrows(IllegalStateException.class, () -> service(AT).prepareNative(
                new DurableAgentManagedPreparedStart(1, definition, p.controllerDeadline(), p.context(), Optional.empty())));
        var missing = new DurableAgentService(processes, digest -> Optional.empty(), evidence, clock(AT), ARTIFACT);
        assertThrows(IllegalArgumentException.class, () -> missing.prepareNative(p));
        var changedArtifact = new DurableAgentService(processes, deployments, evidence, clock(AT), "f".repeat(64));
        assertThrows(IllegalStateException.class, () -> changedArtifact.prepareNative(p));
        evidence.content.remove(p.context().orElseThrow().frameRef());
        assertThrows(IllegalStateException.class, () -> service(AT).prepareNative(p));
    }

    @Test void absentForegroundAbsoluteDeadlineStaysAbsentWhileContextKeepsItsOwnFrozenBound() {
        var p = prepare(null);
        assertNull(p.foreground().deadline());
        assertNull(new DurableAgentProcessActions(deployments, evidence, clock(AT)).frame(p.foreground().continuation()).deadline());
        assertEquals(CONTEXT_DEADLINE, p.contextOrigin().deadline());
        assertEquals(p.context().orElseThrow(), service(AT.plusSeconds(10000)).prepareNative(p).input().get("contextController"));
    }

    @Test void restoredManagedRootsCannotExtendTheOriginalRequestDuration() {
        Instant budgetEnd = AT.plus(request().limits().maxDuration());
        for (int mask : List.of(1, 2, 3)) {
            var original = service(AT).prepareSessionManaged(RUN, deployment, request(), AT, null, history,
                    budgetEnd, (mask & 1) != 0, (mask & 2) != 0);
            var recovered = service(budgetEnd.plusSeconds(3600)).prepareNative(original);
            assertEquals(original.foreground().continuation(), recovered.input().get("continuation"));
            assertNull(original.foreground().deadline());
            Instant extended = budgetEnd.plusMillis(1);
            Optional<DurableContextContinuation> context = original.context().map(value -> {
                var origin = new Origin(1, RUN.value(), original.foreground().continuation().frameRef(), extended);
                return new DurableContextContinuation(RUN.value(),
                        documents.save(DurableContextFrame.loading(origin)), "LOAD", null);
            });
            Optional<io.github.ohyusu.longo.durable.child.DurableChildContinuation> child = original.child().map(value -> {
                var origin = new io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.Origin(
                        1, RUN.value(), original.foreground().continuation().frameRef(), extended);
                return new io.github.ohyusu.longo.durable.child.DurableChildContinuation(RUN.value(),
                        documents.save(io.github.ohyusu.longo.durable.child.DurableChildFrame.loading(origin)), "LOAD", null);
            });
            var substituted = new DurableAgentManagedPreparedStart(1, original.foreground(), extended, context, child);
            assertEquals(original.foreground(), substituted.foreground());
            assertThrows(IllegalArgumentException.class, () -> service(AT).prepareNative(substituted), "mask " + mask);
        }
        assertTrue(evidence.receipts.isEmpty());
        assertTrue(model.requests().isEmpty());
    }

    @Test void ordinaryForegroundFrameCannotBeRelabeledAsSessionContextPreparation() {
        var ordinary = service(AT).prepare(RUN, deployment, request(), AT);
        var renamed = new DurableAgentPreparedStart(ordinary.runId(), ordinary.acceptedAt(), ordinary.deadline(),
                ordinary.bindingDigest(), ordinary.applicationArtifactDigest(),
                DurableAgentService.bundledManagedProcessDefinitionDigest(), ordinary.continuation());
        var origin = new Origin(1, RUN.value(), renamed.continuation().frameRef(), CONTEXT_DEADLINE);
        var context = new DurableContextContinuation(RUN.value(),documents.save(DurableContextFrame.loading(origin)),"LOAD",null);
        assertThrows(IllegalArgumentException.class, () -> service(AT).prepareNative(
                new DurableAgentManagedPreparedStart(1, renamed, origin.deadline(), Optional.of(context), Optional.empty())));
    }

    DurableAgentManagedPreparedStart prepare(Instant deadline) {
        return service(AT).prepareSessionManaged(RUN, deployment, request(), AT, deadline, history, CONTEXT_DEADLINE, true, false);
    }
    DurableAgentService service(Instant at) { return new DurableAgentService(processes, deployments, evidence, clock(at), ARTIFACT); }
    static AgentRequest request() { return new AgentRequest(List.of(AgentMessage.user(MessageId.of("input"), "Go")), Map.of("inputId", "original")); }
    static Clock clock(Instant at) { return Clock.fixed(at, ZoneOffset.UTC); }
}
