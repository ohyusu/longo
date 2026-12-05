package io.github.ohyusu.longo.durable.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class DurableAgentFrameTest {
    private static final Instant NOW = Instant.parse("2026-11-16T00:00:00Z");
    private static final RunId RUN = RunId.of("00000000-0000-0000-0000-000000000001");
    private final TestEvidenceStore preparedEvidence = new TestEvidenceStore();
    private final String preparedCallRef = "sha256:" + new EvidenceDocuments(preparedEvidence)
            .save(Map.of("fixture", "prepared-call"));
    // Persisted JSON identity excludes the boxed Number classes of untyped Map values.
    private final JsonMapper mapper = JsonMapper.builder()
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();
    private final AgentRequest request = new AgentRequest(
            List.of(AgentMessage.user(MessageId.of("input"), "Continue")), Map.of("request", "original"),
            RunLimits.builder().maxDuration(Duration.ofSeconds(90)).build());
    private final DurableAgentInvocationHistory history = new DurableAgentInvocationHistory(
            SessionId.of("history"), 3,
            List.of(AgentMessage.user(MessageId.of("previous-user"), "Earlier question"),
                    AgentMessage.assistant(MessageId.of("previous-answer"), "Earlier answer", List.of())));
    private final DurableAgentDeployment deployment = deployment();

    @Test
    void everyInitialPathRestoresOneSchemaWithoutChangingItsInvocationBudget() {
        var ordinary = DurableAgentProcess.initialFrame(deployment, request, RUN, NOW);
        var historical = DurableAgentProcess.initialFrame(deployment, request, RUN, NOW, history);
        var bounded = DurableAgentProcess.initialSessionFrame(deployment, request, RUN, NOW,
                NOW.plusSeconds(120), history);
        var unbounded = DurableAgentProcess.initialSessionFrame(deployment, request, RUN, NOW, null, history);

        for (var original : List.of(ordinary, historical, bounded, unbounded)) {
            var restored = restore(original);
            assertCanonicalFrame(original, restored);
            assertThat(restored.schemaVersion()).isEqualTo(DurableAgentFrame.SCHEMA_VERSION);
            assertThat(restored.interactions()).isEqualTo(new DurableAgentInteractions(0, Map.of()));
            assertThat(restored.budgetOrigin()).isEqualTo(NOW);
        }
        assertThat(ordinary.invocationHistory()).isNull();
        assertThat(historical.invocationHistory()).isEqualTo(history.descriptor());
        assertThat(historical.acceptedAt()).isNull();
        assertThat(historical.deadlineBound()).isEqualTo(NOW.plusSeconds(90));
        assertThat(bounded.deadlineBound()).isEqualTo(NOW.plusSeconds(120));
        assertThat(unbounded.deadline()).isNull();
        assertThat(unbounded.deadlineExpired(NOW.plus(Duration.ofDays(8)))).isFalse();
    }

    @Test
    void everyCanonicalPropertyMustBePresentEvenWhenItsValueMayBeNull() {
        var frame = DurableAgentProcess.initialFrame(deployment, request, RUN, NOW);
        var canonical = (ObjectNode) mapper.valueToTree(frame);
        assertThat(canonical.size()).isEqualTo(23);
        assertThat(canonical.get("invocationHistory").isNull()).isTrue();
        assertThat(canonical.get("acceptedAt").isNull()).isTrue();
        var documents = new EvidenceDocuments(new TestEvidenceStore());

        for (String field : canonical.properties().stream().map(Map.Entry::getKey).toList()) {
            var incomplete = (ObjectNode) canonical.deepCopy();
            incomplete.remove(field);
            String reference = documents.save(incomplete);
            assertThatThrownBy(() -> documents.read(reference, DurableAgentFrame.class))
                    .as("missing canonical field %s", field)
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining(field);
        }
    }

    @Test
    void retiredAndUnknownSchemaVersionsFailThroughTheActualEvidenceReader() {
        var canonical = (ObjectNode) mapper.valueToTree(
                DurableAgentProcess.initialFrame(deployment, request, RUN, NOW));
        var documents = new EvidenceDocuments(new TestEvidenceStore());

        for (int version : new int[] {-1, 0, 1, 2, 3, 5, Integer.MAX_VALUE}) {
            var unsupported = (ObjectNode) canonical.deepCopy();
            unsupported.put("schemaVersion", version);
            String reference = documents.save(unsupported);
            assertThatThrownBy(() -> documents.read(reference, DurableAgentFrame.class))
                    .as("unsupported schema %s", version)
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("Unsupported Durable Agent frame schema: " + version);
        }
    }

    @Test
    void recoveryRetainsEveryCausalFieldAndStableEvidenceIdentity() {
        var initial = DurableAgentProcess.initialSessionFrame(deployment, request, RUN, NOW, null, history);
        var state = Map.<String, Object>of("messages",
                List.of(Map.of("toolCalls", List.of(Map.of("id", "first"), Map.of("id", "second")))));
        var original = new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION, initial.bindingDigest(), state,
                initial.agentRunId(), initial.deadline(), initial.runLimits(), initial.requestContext(),
                Map.of("step", "selected"), Map.of("provider", "observed"), Map.of("candidate", "retained"),
                Map.of("decision", "retained"), true, false, 1, Map.of("approval", "pending"), 1,
                Map.of("call", "second"), Map.of("result", "known"), List.of(Map.of("message", "first-result")),
                DurableAgentOutcome.active(), initial.invocationHistory(), initial.acceptedAt(),
                new DurableAgentInteractions(3, Map.of("second", preparedCallRef)));
        var store = new TestEvidenceStore();
        String reference = new EvidenceDocuments(store).save(original);
        var reopened = new EvidenceDocuments(store);
        var restored = reopened.read(reference, DurableAgentFrame.class);

        assertCanonicalFrame(original, restored);
        assertThat(reopened.save(restored)).isEqualTo(reference);
        var advanced = restore(restored.withState(state).replaceCurrentStep(Map.of("step", "compacted")));
        assertThat(advanced.interactions()).isEqualTo(original.interactions());
        assertThat(advanced.invocationHistory()).isEqualTo(original.invocationHistory());
        assertThat(advanced.acceptedAt()).isEqualTo(original.acceptedAt());
        assertThat(advanced.toolApprovalRequest()).isEqualTo(original.toolApprovalRequest());
        assertThat(advanced.currentToolResult()).isEqualTo(original.currentToolResult());
        assertThat(advanced.stagedToolMessages()).isEqualTo(original.stagedToolMessages());
    }

    @Test
    void stepRecoveryClearsOnlyStepPreparationsAndNeverResetsTheRunReservationCount() {
        var initial = DurableAgentProcess.initialFrame(deployment, request, RUN, NOW);
        assertThatThrownBy(() -> initial.withPreparedCall("call", preparedCallRef))
                .isInstanceOf(IllegalStateException.class);
        var reserved = restore(initial.reserveInteraction().withPreparedCall("call", preparedCallRef));
        assertThat(reserved.preparedCall("call")).contains(preparedCallRef);
        assertThat(new EvidenceDocuments(preparedEvidence).read(preparedCallRef.substring(7), Map.class))
                .isEqualTo(Map.of("fixture", "prepared-call"));
        var nextStep = restore(reserved.withCurrentStep(Map.of("step", "next")));
        assertThat(nextStep.schemaVersion()).isEqualTo(DurableAgentFrame.SCHEMA_VERSION);
        assertThat(nextStep.interactionCreatedCount()).isEqualTo(1);
        assertThat(nextStep.preparedCall("call")).isEmpty();

        for (int count = 1; count < DurableAgentInteractions.LIMIT; count++) {
            nextStep = restore(nextStep.reserveInteraction());
        }
        var exhausted = nextStep;
        assertThatThrownBy(exhausted::reserveInteraction).isInstanceOf(IllegalStateException.class);
        var terminal = restore(exhausted.complete(exhausted.agentState()));
        assertThat(terminal.interactionCreatedCount()).isEqualTo(DurableAgentInteractions.LIMIT);
        assertThat(terminal.done()).isTrue();
    }

    @Test
    void explicitNullCannotEraseRequiredSessionHistoryOrInteractionState() {
        var session = DurableAgentProcess.initialSessionFrame(deployment, request, RUN, NOW, null, history);
        var documents = new EvidenceDocuments(new TestEvidenceStore());
        for (String field : List.of("invocationHistory", "interactions")) {
            var invalid = (ObjectNode) mapper.valueToTree(session);
            invalid.putNull(field);
            String reference = documents.save(invalid);
            assertThatThrownBy(() -> documents.read(reference, DurableAgentFrame.class))
                    .as("null required state %s", field)
                    .isInstanceOf(RuntimeException.class);
        }
    }

    private void assertCanonicalFrame(DurableAgentFrame expected, DurableAgentFrame actual) {
        assertThat(mapper.writeValueAsBytes(actual)).as("complete canonical Frame bytes")
                .isEqualTo(mapper.writeValueAsBytes(expected));
        assertThat(actual.schemaVersion()).isEqualTo(expected.schemaVersion());
        assertThat(actual.bindingDigest()).isEqualTo(expected.bindingDigest());
        assertThat(actual.agentRunId()).isEqualTo(expected.agentRunId());
        assertThat(actual.requestContext()).isEqualTo(expected.requestContext());
        assertThat(actual.deadline()).isEqualTo(expected.deadline());
        assertThat(actual.acceptedAt()).isEqualTo(expected.acceptedAt());
        assertThat(actual.invocationHistory()).isEqualTo(expected.invocationHistory());
        assertThat(actual.interactions()).isEqualTo(expected.interactions());
        assertThat(actual.toolBatchTruncated()).isEqualTo(expected.toolBatchTruncated());
        assertThat(actual.toolBatchAdmitted()).isEqualTo(expected.toolBatchAdmitted());
        assertThat(actual.toolAdmissionIndex()).isEqualTo(expected.toolAdmissionIndex());
        assertThat(actual.toolIndex()).isEqualTo(expected.toolIndex());
        assertThat(actual.done()).isEqualTo(expected.done());
    }

    private DurableAgentFrame restore(DurableAgentFrame frame) {
        var store = new TestEvidenceStore();
        String reference = new EvidenceDocuments(store).save(frame);
        var reopened = new EvidenceDocuments(store);
        var restored = reopened.read(reference, DurableAgentFrame.class);
        assertThat(reopened.save(restored)).as("original EvidenceDocuments frameRef").isEqualTo(reference);
        return restored;
    }

    private static DurableAgentDeployment deployment() {
        var agent = Agent.builder().id("canonical-frame").version("1").instructions("Answer")
                .model(new ScriptedModel("model")).build();
        return new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))
                        .withResponseWindow(Duration.ofSeconds(30))),
                List.of(), new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }
}
