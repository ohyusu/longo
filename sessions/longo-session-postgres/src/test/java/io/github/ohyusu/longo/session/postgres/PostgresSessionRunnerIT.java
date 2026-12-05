package io.github.ohyusu.longo.session.postgres;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionPage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real PostgreSQL persistence through the public Session runner. The model is
 * a deterministic in-memory fixture, not an external provider quality test.
 */
class PostgresSessionRunnerIT {
    private static final String STRUCTURED =
            " \n{\"amount\":12.50,\"negativeZero\":-0," + "\"exponent\":1e2,\"escaped\":\"\\u0000\"}\t\r\n";
    private static final ToolCall CALL =
            new ToolCall(ToolCallId.of("lookup-once"), "lookup", "{}", Map.of("provider.call-id", "original-call"));
    private static final ToolResultFact FACT = new ToolResultFact("lookup", ToolResult.Outcome.SUCCEEDED,
            ToolResult.ResultAdmission.ACCEPTED, ToolResult.Disposition.CONTINUE, "", "");
    private DataSource dataSource;

    @BeforeEach
    void migrateDedicatedDatabase() {
        if (!Boolean.getBoolean("longo.test.postgres.allowClean")) {
            throw new IllegalStateException("PostgreSQL integration requires a dedicated database and allowClean=true");
        }
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        postgres.setUrl(requiredProperty("longo.test.postgres.url"));
        postgres.setUser(System.getProperty("longo.test.postgres.user", ""));
        postgres.setPassword(System.getProperty("longo.test.postgres.password", ""));
        dataSource = postgres;
        requireDedicatedDatabase(requiredProperty("longo.test.postgres.database"));
        FluentConfiguration configuration = Flyway
            .configure()
            .dataSource(dataSource)
            .locations(PostgresSessionStore.MIGRATION_LOCATION)
            .table(PostgresSessionStore.MIGRATION_HISTORY_TABLE)
            .initSql("SET statement_timeout = '10s'")
            .cleanDisabled(false);
        configuration.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
        Flyway flyway = configuration.load();
        flyway.clean();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
    }

    @Test
    void restoresExactToolHistoryThroughANewStoreAndRunnerWithoutExecutingAgain() {
        SessionId session = SessionId.of("runner-reopen");
        AtomicInteger dispatches = new AtomicInteger();
        AtomicInteger firstModelCalls = new AtomicInteger();
        AtomicInteger restoredModelCalls = new AtomicInteger();
        ToolResultPayload payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text(" \tpaid\r\n"),
                        new ToolResultPayload.Resource(ResourceDescriptor.embedded("application/octet-stream",
                                new byte[] {0, 1, (byte) 255, 10}, Optional.of("receipt.bin")))),
                Optional.of(STRUCTURED));
        Tool tool = new Tool(ToolSpec
            .builder("lookup")
            .description("Read the fixed order observation")
            .inputSchema("{\"type\":\"object\"}")
            .outputSchema("{\"type\":\"object\"}")
            .build(), EffectKind.READ_ONLY, Duration.ofSeconds(5), (invocation, context) -> {
            assertThat(dispatches.incrementAndGet()).isEqualTo(1);
            assertThat(invocation.callId()).isEqualTo(CALL.id());
            return CompletableFuture.completedFuture(ToolResult.of(ToolResult.Outcome.SUCCEEDED,
                    ToolResult.Disposition.CONTINUE, payload, "", Map.of("receipt", "original-observation")));
        });
        AgentModel firstModel = model(request -> {
            int turn = firstModelCalls.incrementAndGet();
            if (turn == 1) {
                assertThat(request.messages()).extracting(AgentMessage::role).containsExactly(MessageRole.SYSTEM,
                        MessageRole.USER);
                return ModelResponse.completed(AgentMessage.assistant(MessageId.of("lookup-intent"), "checking",
                        List.of(CALL)));
            }
            assertThat(turn).isEqualTo(2);
            assertToolHistory(request, payload);
            return answer("first-final", "first answer");
        });
        AgentResult first;
        PostgresSessionStore initialStore = new PostgresSessionStore(dataSource, "runner-tenant");
        try (SessionAgentRunner runner = new SessionAgentRunner(session, initialStore, AgentRunnerOptions.defaults())) {
            first = runner.run(agent(firstModel, tool), AgentRequest.text("first request"));
            assertThat(first.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(first.text()).isEqualTo("first answer");
        }
        assertThat(firstModelCalls).hasValue(2);
        assertThat(dispatches).hasValue(1);
        List<AgentMessage> committedHistory =
                first
            .messages()
            .stream()
            .filter(message -> message.role() != MessageRole.SYSTEM)
            .toList();
        assertThat(committedHistory)
            .extracting(AgentMessage::role)
            .containsExactly(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.ASSISTANT);

        PostgresSessionStore reopenedStore = new PostgresSessionStore(dataSource, "runner-tenant");
        SessionPage retained = reopenedStore.page(SessionCursor.start(session), 16).toCompletableFuture().join();
        assertThat(retained.complete()).isTrue();
        assertThat(retained.head().version()).isEqualTo(4);
        assertThat(retained.entries()).extracting(SessionEntry::message).containsExactlyElementsOf(committedHistory);
        AgentModel restoredModel = model(request -> {
            assertThat(restoredModelCalls.incrementAndGet()).isEqualTo(1);
            assertThat(request.messages()).hasSize(6);
            assertThat(request.messages().get(0).role()).isEqualTo(MessageRole.SYSTEM);
            assertThat(request.messages().subList(1, 5)).containsExactlyElementsOf(committedHistory);
            assertThat(request.messages().get(5).requireTextOnly()).isEqualTo("second request");
            assertToolHistory(request, payload);
            assertThat(dispatches).hasValue(1);
            return answer("second-final", "restored answer");
        });
        try (SessionAgentRunner runner = new SessionAgentRunner(session, reopenedStore, AgentRunnerOptions.defaults())) {
            AgentResult second = runner.run(agent(restoredModel, tool), AgentRequest.text("second request"));
            assertThat(second.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(second.text()).isEqualTo("restored answer");
        }
        assertThat(restoredModelCalls).hasValue(1);
        assertThat(dispatches).hasValue(1);
        assertThat(reopenedStore.head(session).toCompletableFuture().join().version()).isEqualTo(6);
        PostgresSessionStore isolatedStore = new PostgresSessionStore(dataSource, "other-runner-tenant");
        assertThat(isolatedStore.head(session).toCompletableFuture().join().version()).isZero();
        assertThat(isolatedStore.page(SessionCursor.start(session), 16).toCompletableFuture().join().entries()).isEmpty();
    }

    private static void assertToolHistory(ModelRequest request, ToolResultPayload expectedPayload) {
        assertThat(request.messages())
            .filteredOn(message -> !message.toolCalls().isEmpty())
            .singleElement()
            .satisfies(message -> assertThat(message.toolCalls()).containsExactly(CALL));
        assertThat(request.messages())
            .filteredOn(message -> message.role() == MessageRole.TOOL)
            .singleElement()
            .satisfies(message -> {
                assertThat(message.inResponseTo()).contains(CALL.id());
                assertThat(message.toolResultPayload()).contains(expectedPayload);
                assertThat(message.toolResultPayload().orElseThrow().structuredJson()).contains(STRUCTURED);
                assertThat(message.toolResult()).contains(FACT);
                assertThat(message.metadata()).containsEntry("receipt", "original-observation");
            });
    }

    private static Agent agent(AgentModel model, Tool tool) {
        return Agent
            .builder()
            .id("postgres-runner-agent")
            .instructions("Use retained order observations")
            .model(model)
            .tool(tool)
            .build();
    }

    private static ModelResponse answer(String id, String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), text, List.of()));
    }

    private static AgentModel model(Function<ModelRequest, ModelResponse> response) {
        return new AgentModel() {
            @Override
            public String id() {
                return "postgres-deterministic-fixture";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.completedFuture(response.apply(request));
            }
        };
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required system property: " + name);
        }
        return value;
    }

    private void requireDedicatedDatabase(String expected) {
        if (expected.equals("postgres") || expected.startsWith("template")) {
            throw new IllegalArgumentException("PostgreSQL integration refuses a system database");
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT current_database()");
                ResultSet result = statement.executeQuery()) {
            if (!result.next() || !expected.equals(result.getString(1)) || result.next()) {
                throw new IllegalStateException("Connected database does not match dedicated target");
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot verify dedicated PostgreSQL target", failure);
        }
    }
}
