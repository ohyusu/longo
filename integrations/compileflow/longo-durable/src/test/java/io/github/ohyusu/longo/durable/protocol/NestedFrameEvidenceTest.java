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

class NestedFrameEvidenceTest {
    private static final Instant NOW = Instant.parse("2026-11-16T00:00:00Z");
    private static final RunId RUN = RunId.of("00000000-0000-0000-0000-000000000002");
    // Persisted JSON identity excludes the boxed Number classes of untyped Map values.
    private final JsonMapper mapper = JsonMapper.builder()
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();
    private final AgentRequest request = new AgentRequest(
            List.of(AgentMessage.user(MessageId.of("input"), "Continue")), Map.of(),
            RunLimits.builder().maxDuration(Duration.ofSeconds(90)).build());
    private final DurableAgentInvocationHistory history = new DurableAgentInvocationHistory(
            SessionId.of("history"), 7,
            List.of(AgentMessage.user(MessageId.of("prior-user"), "Earlier question"),
                    AgentMessage.assistant(MessageId.of("prior-answer"), "Earlier answer", List.of())));
    private final DurableAgentDeployment deployment = deployment();

    @Test
    void missingInteractionFieldsCannotResetAnAlreadyUsedBudget() {
        var frame = historical().reserveInteraction().reserveInteraction()
                .withCurrentStep(Map.of("step", "next"));
        assertThat(frame.interactionCreatedCount()).isEqualTo(2);
        assertThat(frame.interactions().preparedCalls()).isEmpty();
        for (String field : List.of("createdCount", "preparedCalls")) {
            assertMissing(frame, "interactions", field);
        }
    }

    @Test
    void missingHistoryFieldsCannotChangeTheSelectedNonzeroBoundary() {
        var frame = historical();
        assertThat(frame.invocationHistory().snapshotHead()).isEqualTo(7);
        assertThat(frame.invocationHistory().initialHistoryMessageCount()).isEqualTo(2);
        for (String field : List.of("sessionId", "snapshotHead", "initialHistoryMessageCount")) {
            assertMissing(frame, "invocationHistory", field);
        }
    }

    @Test
    void emptyHistoryStillRequiresExplicitZeroFields() {
        var frame = DurableAgentProcess.initialFrame(deployment, request, RUN, NOW, emptyHistory());
        assertMissing(frame, "invocationHistory", "snapshotHead");
        assertMissing(frame, "invocationHistory", "initialHistoryMessageCount");
        assertMissing(frame, "interactions", "createdCount");
    }

    @Test
    void explicitNullCannotReplaceAnyNestedCausalField() {
        var frame = historical().reserveInteraction();
        var fields = Map.of("interactions", List.of("createdCount", "preparedCalls"),
                "invocationHistory", List.of("sessionId", "snapshotHead", "initialHistoryMessageCount"));
        fields.forEach((parent, children) -> {
            for (String field : children) {
                var invalid = (ObjectNode) mapper.valueToTree(frame);
                ((ObjectNode) invalid.get(parent)).putNull(field);
                var documents = new EvidenceDocuments(new TestEvidenceStore());
                String reference = documents.save(invalid);
                assertThatThrownBy(() -> documents.read(reference, DurableAgentFrame.class))
                        .as("explicit null %s.%s", parent, field).isInstanceOf(RuntimeException.class);
            }
        });
    }

    @Test
    void legalExplicitZeroShapesAndAbsentOrdinaryHistoryRoundTrip() {
        var direct = DurableAgentProcess.initialFrame(deployment, request, RUN, NOW);
        var frozenEmpty = DurableAgentProcess.initialFrame(deployment, request, RUN, NOW, emptyHistory());
        var sessionEmpty = DurableAgentProcess.initialSessionFrame(deployment, request, RUN, NOW,
                NOW.plusSeconds(60), emptyHistory());
        for (var original : List.of(direct, frozenEmpty, sessionEmpty)) {
            var restored = restore(original);
            assertCanonicalFrame(original, restored);
            assertThat(restored.interactionCreatedCount()).isZero();
            assertThat(restored.interactions().preparedCalls()).isEmpty();
            if (restored.invocationHistory() != null) {
                assertThat(restored.invocationHistory().snapshotHead()).isZero();
                assertThat(restored.invocationHistory().initialHistoryMessageCount()).isZero();
            }
        }
        assertThat(restore(direct).invocationHistory()).isNull();
        assertThat(restore(direct).acceptedAt()).isNull();
        assertThat(restore(frozenEmpty).acceptedAt()).isNull();
        assertThat(restore(sessionEmpty).acceptedAt()).isEqualTo(sessionEmpty.acceptedAt());
    }

    @Test
    void nonzeroBudgetAndHistoryRetainTheSameContentIdentityAfterRecovery() {
        var original = historical().reserveInteraction().reserveInteraction().reserveInteraction()
                .withCurrentStep(Map.of("step", "next"));
        var store = new TestEvidenceStore();
        String reference = new EvidenceDocuments(store).save(original);
        var reopened = new EvidenceDocuments(store);
        var restored = reopened.read(reference, DurableAgentFrame.class);
        assertThat(restored.interactionCreatedCount()).isEqualTo(3);
        assertThat(restored.invocationHistory()).isEqualTo(history.descriptor());
        assertCanonicalFrame(original, restored);
        assertThat(reopened.save(restored)).isEqualTo(reference);
    }

    private void assertMissing(DurableAgentFrame frame, String parent, String field) {
        var incomplete = (ObjectNode) mapper.valueToTree(frame);
        ((ObjectNode) incomplete.get(parent)).remove(field);
        var documents = new EvidenceDocuments(new TestEvidenceStore());
        String reference = documents.save(incomplete);
        assertThatThrownBy(() -> documents.read(reference, DurableAgentFrame.class))
                .as("missing nested field %s.%s", parent, field)
                .isInstanceOf(RuntimeException.class).hasMessageContaining(field);
    }

    private DurableAgentFrame historical() {
        return DurableAgentProcess.initialFrame(deployment, request, RUN, NOW, history);
    }

    private static DurableAgentInvocationHistory emptyHistory() {
        return new DurableAgentInvocationHistory(SessionId.of("empty-history"), 0, List.of());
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

    private static DurableAgentFrame restore(DurableAgentFrame frame) {
        var store = new TestEvidenceStore();
        String reference = new EvidenceDocuments(store).save(frame);
        var reopened = new EvidenceDocuments(store);
        var restored = reopened.read(reference, DurableAgentFrame.class);
        assertThat(reopened.save(restored)).as("original EvidenceDocuments frameRef").isEqualTo(reference);
        return restored;
    }

    private static DurableAgentDeployment deployment() {
        var agent = Agent.builder().id("nested-frame").version("1").instructions("Answer")
                .model(new ScriptedModel("model")).build();
        return new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))),
                List.of(), new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }
}
