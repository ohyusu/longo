package io.github.ohyusu.longo.durable.conformance;

import org.postgresql.ds.PGSimpleDataSource;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.durable.postgres.DurableAgentEmissionSource;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentHistory;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.runtime.DefaultDurableProcessEngine;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real native publication, seal and PostgreSQL fact reconstruction across host recreation.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_PROTOCOL_TEST_URL", matches = ".+")
class PostgresDurableAgentHistoryConformanceTest {
    private static DataSource database;
    private static final ProcessDefinition DEFINITION = ProcessDefinition.inline(ProcessModelType.TBBPM,
            "history-publication",
            """
            <bpm code="history-publication" name="History publication">
              <start id="start"><transition to="end"/></start><end id="end"/>
            </bpm>
            """);

    @BeforeAll
    static void schema() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("LONGO_PROTOCOL_TEST_URL"));
        source.setUser(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_PASSWORD", ""));
        source.setConnectTimeout(3);
        source.setSocketTimeout(10);
        database = source;
        DurablePostgresFixture.migrate(database);
    }

    @Test
    void nextTurnReadsExactClosedHistoryAndOldHeadSurvivesLaterAppends() {
        try (Fixture fixture = new Fixture()) {
            AgentMessage firstInput = user("first_input");
            AgentMessage firstAnswer = answer("first_answer");
            DurableAgentReceipt first = fixture.submit("first", firstInput, 0);
            fixture.complete(first.runId(), 2, List.of(firstAnswer));
            fixture.protocol.project(first.runId(), 256);
            var captured = fixture.history().capture("session", 100);
            assertThat(captured.messages()).containsExactly(firstInput, firstAnswer);
            AgentMessage secondInput = user("second_input");
            DurableAgentReceipt second = fixture.submit("second", secondInput, captured.messages().size());
            fixture.complete(second.runId(), 4, List.of(answer("second_answer")));
            fixture.protocol.project(second.runId(), 256);
            assertThat(fixture.history().atSnapshot("session", captured.snapshotHead(), 100)).isEqualTo(captured);
            assertThat(fixture.history().capture("session", 100).messages())
                .containsExactly(firstInput, firstAnswer, secondInput, answer("second_answer"));
            assertLegalNextTurn(fixture.history().capture("session", 100).messages());
        }
    }

    @Test
    void boundedNativeSealKeepsCanonicalOpenToolEvidenceButNextTurnIsLegal() {
        try (Fixture fixture = new Fixture()) {
            AgentMessage input = user("cancelled_input");
            DurableAgentReceipt admitted = fixture.submit("cancelled", input, 0);
            var call = new ToolCall(ToolCallId.of("pending"), "ask_user", "{}");
            var open = AgentMessage.assistant(MessageId.of("open_call"), "", List.of(call));
            fixture.publish(admitted.runId(), List.of(fact(admitted.runId(), 2, List.of(open))), false);
            fixture.protocol.project(admitted.runId(), 256);
            assertFailure(() -> fixture.history().capture("session", 100), Failure.SESSION_BUSY);
            assertFailure(() -> fixture.history().capture("session", 0), Failure.SESSION_BUSY);
            fixture.store.requestCancel(new DurableStore.CancelCommand(admitted.runId()));
            assertThat(fixture.store.commitRunTermination(fixture.claim(admitted.runId()).lease())).isTrue();
            assertThat(fixture.store.findRun(admitted.runId()).orElseThrow().status()).isEqualTo(
                    ProcessRunStatus.CANCELLED);
            assertThat(fixture.protocol.project(admitted.runId(), 256).settled()).isTrue();
            var recovered = fixture.history().capture("session", 100);
            assertThat(recovered.messages()).containsExactly(input);
            assertThat(fixture.protocol.sessionFacts("session", 0, 256)).hasSize(2);
            assertThat(fixture.store.listEmissions(admitted.runId(), 0, 256).items())
                .singleElement()
                .satisfies(item -> assertThat(new String(item.payload().payload(), StandardCharsets.UTF_8))
                    .contains("open_call"));
            assertLegalNextTurn(recovered.messages());
            DurableAgentReceipt next = fixture.submit("next", user("next_input"), recovered.messages().size());
            fixture.complete(next.runId(), 3, List.of(answer("next_answer")));
            fixture.protocol.project(next.runId(), 256);
            assertThat(fixture.history().capture("session", 100).messages())
                .containsExactly(input, user("next_input"), answer("next_answer"));
        }
    }

    @Test
    void fixedHorizonInsideSettledRunIsRejectedInsteadOfInventingCompletion() throws Exception {
        try (Fixture fixture = new Fixture()) {
            DurableAgentReceipt receipt = fixture.submit("partial", user("input"), 0);
            fixture.publish(receipt.runId(),
                    List.of(fact(receipt.runId(), 2, List.of(answer("one"))),
                            fact(receipt.runId(), 3, List.of(answer("two")))), true);
            fixture.protocol.project(receipt.runId(), 256);
            for (int budget : new int[] {0, 100}) {
                assertThatThrownBy(() -> fixture.history().atSnapshot("session", 2, budget))
                    .isInstanceOf(PostgresDurableAgentHistory.InvalidHistoryHeadException.class);
            }
            assertThat(fixture.history().atSnapshot("session", 3, 0).messages()).isEmpty();
            assertThat(fixture.history().atSnapshot("session", 3, 100).messages())
                .containsExactly(user("input"), answer("one"), answer("two"));
            try (var connection = database.getConnection();
                    var delete =
                    connection.prepareStatement("DELETE FROM cfa_durable_session_fact WHERE scope_id=? AND position=2")) {
                delete.setString(1, fixture.scope);
                assertThat(delete.executeUpdate()).isOne();
            }
            assertFailure(() -> fixture.history().atSnapshot("session", 2, 0), Failure.PROTOCOL_CONFLICT);
        }
    }

    @Test
    void boundedSuffixDropsOrphanToolResultsButKeepsCompleteBatchWhenItFits() {
        try (Fixture fixture = new Fixture()) {
            DurableAgentReceipt receipt = fixture.submit("tools", user("input"), 0);
            var call = new ToolCall(ToolCallId.of("read"), "read", "{}");
            var invocation = AgentMessage.assistant(MessageId.of("tool_call"), "", List.of(call));
            var result = AgentMessage.tool(MessageId.of("tool_result"), call.id(), "real",
                    ToolResultFact.from("read", ToolResult.success("real")), Map.of());
            fixture.complete(receipt.runId(), 2, List.of(invocation, result, answer("answer")));
            fixture.protocol.project(receipt.runId(), 256);
            assertThat(fixture.history().capture("session", 2).messages()).containsExactly(answer("answer"));
            assertThat(fixture.history().capture("session", 3).messages()).containsExactly(invocation, result,
                    answer("answer"));
        }
    }

    @Test
    void manyRunGroupsKeepChronologicalOrderAcrossPagesAndCausalSuffixCuts() {
        try (Fixture fixture = new Fixture()) {
            List<AgentMessage> expected = new ArrayList<>();
            // Three canonical facts per Run put the reverse page boundary inside an older Run.
            for (int index = 0; index < 90; index++) {
                String prefix = "paged_" + index;
                AgentMessage input = user(prefix + "_input");
                var call = new ToolCall(ToolCallId.of(prefix + "_read"), "read", "{}");
                AgentMessage invocation = AgentMessage.assistant(MessageId.of(prefix + "_call"), "", List.of(call));
                AgentMessage result = AgentMessage.tool(MessageId.of(prefix + "_result"), call.id(), "real",
                        ToolResultFact.from("read", ToolResult.success("real")), Map.of());
                AgentMessage response = answer(prefix + "_answer");
                int from = expected.size() + 2;
                DurableAgentReceipt receipt = fixture.submit(prefix, input, expected.size());
                fixture.publish(receipt.runId(), List.of(fact(receipt.runId(), from, List.of(invocation)),
                        fact(receipt.runId(), from + 1, List.of(result, response))), true);
                fixture.protocol.project(receipt.runId(), 256);
                expected.addAll(List.of(input, invocation, result, response));
            }
            var snapshot = fixture.history().capture("session", 1_000);
            assertThat(snapshot.snapshotHead()).isEqualTo(270);
            assertThat(snapshot.messages()).containsExactlyElementsOf(expected);
            assertThat(fixture.history().atSnapshot("session", snapshot.snapshotHead(), 6).messages())
                    .containsExactlyElementsOf(expected.subList(expected.size() - 5, expected.size()));
            assertThat(fixture.history().atSnapshot("session", snapshot.snapshotHead(), 7).messages())
                    .containsExactlyElementsOf(expected.subList(expected.size() - 7, expected.size()));
            assertLegalNextTurn(snapshot.messages());
        }
    }

    @Test
    void reversePaginationPreservesStateOnlyFactsAndRejectsMissingCanonicalPosition() throws Exception {
        try (Fixture fixture = new Fixture()) {
            DurableAgentReceipt receipt = fixture.submit("paged", user("input"), 0);
            List<DurableStore.Emission> first = new ArrayList<>();
            for (int index = 0; index < 256; index++) {
                first.add(fact(receipt.runId(), 2, List.of()));
            }
            fixture.publish(receipt.runId(), first, false);
            fixture.complete(receipt.runId(), 2, List.of(answer("answer")));
            fixture.protocol.project(receipt.runId(), 256);
            fixture.protocol.project(receipt.runId(), 256);
            assertThat(fixture.protocol.sessionHead("session")).isEqualTo(258);
            assertThat(fixture.history().capture("session", 100).messages()).containsExactly(user("input"),
                    answer("answer"));
            try (var connection = database.getConnection();
                    var delete =
                    connection.prepareStatement(
                            "DELETE FROM cfa_durable_session_fact WHERE scope_id=? AND position=200")) {
                delete.setString(1, fixture.scope);
                assertThat(delete.executeUpdate()).isOne();
            }
            assertFailure(() -> fixture.history().capture("session", 100), Failure.PROTOCOL_CONFLICT);
        }
    }

    @Test
    void unknownMutationFailsOnlyWhenRequestedHistoryNeedsToCrossIt() {
        try (Fixture fixture = new Fixture()) {
            fixture.protocol.mutate("notice", new SessionTarget("session", 0), bytes("notice"),
                    new DurableStore.Emission("app.notice/v1", new DurableStore.Envelope(bytes("notice"))));
            assertFailure(() -> fixture.history().capture("session", 0), Failure.PROTOCOL_CONFLICT);
            DurableAgentReceipt receipt = fixture.submit("after_notice", user("input"), 0);
            fixture.complete(receipt.runId(), 2, List.of(answer("answer")));
            fixture.protocol.project(receipt.runId(), 256);
            assertThat(fixture.history().capture("session", 2).messages()).containsExactly(user("input"),
                    answer("answer"));
            assertFailure(() -> fixture.history().capture("session", 100), Failure.PROTOCOL_CONFLICT);
            var other = new PostgresDurableAgentHistory(
                    new PostgresDurableAgentProtocol("other_" + fixture.scope, fixture.admission));
            assertThat(other.capture("session", 100).messages()).isEmpty();
        }
    }

    private static void assertLegalNextTurn(List<AgentMessage> history) {
        List<AgentMessage> next = new ArrayList<>();
        next.add(AgentMessage.system(MessageId.of("next_system"), "Instructions"));
        next.addAll(history);
        next.add(user("next_request"));
        AgentTranscript.effectiveModelContext(next);
    }

    private static AgentMessage user(String id) {
        return AgentMessage.user(MessageId.of(id), id);
    }

    private static AgentMessage answer(String id) {
        return AgentMessage.assistant(MessageId.of(id), id, List.of());
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static DurableStore.Emission fact(ProcessRunId run, int from, List<AgentMessage> messages) {
        return new DurableStore.Emission(DurableAgentEmissionSource.SCHEMA,
                new DurableStore.Envelope(JsonMapper
                    .builder()
                    .build()
                    .writeValueAsBytes(Map.of("schemaVersion", 1, "runId", run.value(), "sourceFrame", "frame",
                            "fromMessage", from, "toMessage", from + messages.size(), "messages",
                            AgentObservationCodec.encodeMessages(messages), "usage", Map.of(), "phase", "MODEL", "outcome",
                            Map.of()))));
    }

    private static void assertFailure(Runnable operation, Failure failure) {
        assertThatThrownBy(operation::run)
            .isInstanceOfSatisfying(DurableAgentProtocolException.class, problem -> assertThat(problem.failure())
                .isEqualTo(failure));
    }

    private static final class Fixture implements AutoCloseable {
        final String scope = UUID.randomUUID().toString();
        final PostgresDurableStore store = new PostgresDurableStore(database);
        final List<ProcessRunId> runs = new ArrayList<>();
        final DefaultDurableProcessEngine engine = (DefaultDurableProcessEngine) DurableProcessEngineFactory.create(DurableProcessEngineConfig
            .builder(store)
            .extensionResources(DurablePostgresFixture.controlOnlyResources(database, java.util.UUID.randomUUID().toString()))
            .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(1), "history-test"))
            .worker(
                    new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(30), Duration.ofMillis(100),
                            Duration.ofSeconds(1), 100, 16, 1, 1, 1))
            .build());
        final PostgresDurableAdmission admission = PostgresDurableAdmission.bind(engine);
        final PostgresDurableAgentProtocol protocol = new PostgresDurableAgentProtocol(scope, admission);

        PostgresDurableAgentHistory history() {
            return new PostgresDurableAgentHistory(new PostgresDurableAgentProtocol(scope, admission));
        }

        DurableAgentReceipt submit(String request, AgentMessage input, int priorMessages) {
            var run = admission.prepare(ProcessRunId.random(), DEFINITION, Map.of());
            DurableAgentReceipt receipt = protocol.submit(request, bytes(request), Optional.of(
                    new SessionTarget("session", protocol.sessionHead("session"))), () -> new PreparedAdmission(run,
                    PostgresDurableAgentHistory.inputFact(List.of(input), priorMessages)));
            runs.add(receipt.runId());
            return receipt;
        }

        DurableStore.RunClaim claim(ProcessRunId run) {
            var claim =
                    store
                .claimRun(new DurableStore.RunClaimRequest("history-test", Duration.ofMinutes(1)))
                .orElseThrow();
            assertThat(claim.lease().runId()).isEqualTo(run);
            return claim;
        }

        void complete(ProcessRunId run, int from, List<AgentMessage> messages) {
            publish(run, List.of(fact(run, from, messages)), true);
        }

        void publish(ProcessRunId run, List<DurableStore.Emission> facts, boolean terminal) {
            var claimed = claim(run);
            var disposition = terminal
                    ? new DurableStore.SucceededTurn(new DurableStore.Envelope(bytes("{}")))
                    : new DurableStore.RunnableTurn(claimed.continuation());
            assertThat(store.commitTurn(claimed.lease(),
                    new DurableStore.TurnCommit(List.of(), List.of(), disposition, facts)))
                .isTrue();
        }

        @Override
        public void close() {
            Throwable failure = null;
            for (ProcessRunId run : runs) {
                try {
                    if (!store.findRun(run).orElseThrow().status().isTerminal()) {
                        store.requestCancel(new DurableStore.CancelCommand(run));
                        store.commitRunTermination(claim(run).lease());
                    }
                } catch (RuntimeException | Error cleanup) {
                    if (failure == null) {
                        failure = cleanup;
                    } else if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            try {
                engine.close();
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) {
                    failure = cleanup;
                } else if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }
    }
}
