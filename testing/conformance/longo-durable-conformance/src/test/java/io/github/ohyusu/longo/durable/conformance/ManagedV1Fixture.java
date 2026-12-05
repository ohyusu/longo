package io.github.ohyusu.longo.durable.conformance;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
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
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import javax.sql.DataSource;

/**
 * Real SQL read tools; the deterministic model only chooses tools and repeats their observed result.
 */
final class ManagedV1Fixture {
    private final DataSource database;
    private final Consumer<DurableEffectContext> beforeRead;
    final DurableAgentDeployment deployment;
    final String bindingDigest;

    ManagedV1Fixture(DataSource database) {
        this(database, "1");
    }

    ManagedV1Fixture(DataSource database, String agentVersion) {
        this(database, agentVersion, ignored -> {});
    }

    // Test-only entry gate. The original native invocation has already begun, but no business SQL has run.
    ManagedV1Fixture(DataSource database, Consumer<DurableEffectContext> beforeRead) {
        this(database, "1", beforeRead);
    }

    private ManagedV1Fixture(DataSource database, String agentVersion, Consumer<DurableEffectContext> beforeRead) {
        this.database = database;
        this.beforeRead = java.util.Objects.requireNonNull(beforeRead, "beforeRead");
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "managed-v1-test-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                if (!context.deadline().isBefore(Instant.now().plusSeconds(60))) {
                    throw new AssertionError("Physical model call lacks the pinned finite response window");
                }
                int latest = -1;
                int users = 0;
                for (int i = 0; i < request.messages().size(); i++) {
                    if (request.messages().get(i).role() == MessageRole.USER) {
                        latest = i;
                        users++;
                    }
                }
                if (latest < 0) {
                    throw new AssertionError("Actual model input has no user message");
                }
                AgentMessage user = request.messages().get(latest);
                audit("MODEL", context.runId().value(), user.requireTextOnly(), users);
                for (int i = latest + 1; i < request.messages().size(); i++) {
                    AgentMessage message = request.messages().get(i);
                    if (message.role() == MessageRole.TOOL) {
                        String observed = message.toolResultPayload().orElseThrow().requireTextOnly();
                        return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                        "final-" + context.turnId().value()), observed, List.of())));
                    }
                }
                String tool = users == 1 ? "lookup_first" : "lookup_second";
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "proposal-" + context.turnId().value()), "",
                        List.of(new ToolCall(ToolCallId.of("call-" + context.turnId().value()), tool, "{}")))));
            }
        };
        Tool first = tool("lookup_first", "first");
        Tool second = tool("lookup_second", "second");
        Agent agent = Agent
            .builder()
            .id("managed-v1-fixture")
            .version(agentVersion)
            .instructions("Read the requested order using the configured read-only tools.")
            .model(model)
            .tool(first)
            .tool(second)
            .build();
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        String implementation = classDigest();
        deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), implementation,
                List.of(DurableModelBinding
                    .agentDefault(agent, implementation)
                    .withResponseWindow(Duration.ofSeconds(30))),
                List.of(DurableToolBinding.manual(new ResolvedTool(provider, first), implementation, (invocation,
                                                                                                             attempt
                                                                                                     ) -> read("first",
                                invocation.runId().value(), attempt)),
                        DurableToolBinding.manual(new ResolvedTool(provider, second), implementation, (invocation,
                                                                                                              attempt
                                                                                                      ) -> read("se"
                                + "cond", invocation.runId().value(), attempt))),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), implementation));
        bindingDigest = DurableAgentBindingIdentity.create(deployment).digest();
    }

    private Tool tool(String name, String order) {
        return Tool
            .builder(name)
            .description("Read exactly one fixture order")
            .effect(EffectKind.READ_ONLY)
            .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}")
            .synchronous((invocation, context) -> lookup(order, invocation.runId().value()))
            .build();
    }

    private ToolResult read(String order, String run, DurableEffectContext attempt) {
        beforeRead.accept(attempt);
        return lookup(order, run);
    }

    private ToolResult lookup(String order, String run) {
        try (var connection = database.getConnection();
                var query =
                connection.prepareStatement(
                        "SELECT owner_label, amount_minor FROM managed_v1_test.orders WHERE order_id=?")) {
            query.setString(1, order);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new AssertionError("Missing independently seeded business order");
                }
                String observed = rows.getString(1) + ":" + order + ":" + rows.getLong(2);
                audit("TOOL", run, order, 0);
                return ToolResult.success(observed);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Fixture read failed", failure);
        }
    }

    private void audit(String kind, String run, String text, int users) {
        try (var connection = database.getConnection();
                var insert = connection.prepareStatement(
                        "INSERT INTO managed_v1_test.calls(kind,run_id,input_bytes,user_count) VALUES (?,?,?,?)")) {
            insert.setString(1, kind);
            insert.setString(2, run);
            insert.setBytes(3, text.getBytes(StandardCharsets.UTF_8));
            insert.setInt(4, users);
            insert.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("Independent invocation audit failed", failure);
        }
    }

    static void seed(DataSource database, String owner) throws SQLException {
        try (var connection = database.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS managed_v1_test");
            statement.execute(
                    "CREATE TABLE IF NOT EXISTS managed_v1_test.orders "
                    + "(order_id text PRIMARY KEY, owner_label text NOT NULL, amount_minor bigint NOT NULL)");
            statement.execute(
                    "CREATE TABLE IF NOT EXISTS managed_v1_test.calls "
                    + "(id bigserial PRIMARY KEY, kind text NOT NULL, run_id text NOT NULL, "
                    + "input_bytes bytea NOT NULL, user_count integer NOT NULL)");
        }
        try (var connection = database.getConnection();
                var insert =
                connection.prepareStatement("INSERT INTO managed_v1_test.orders VALUES (?,?,?) ON CONFLICT DO NOTHING")) {
            for (int i = 0; i < 2; i++) {
                insert.setString(1, i == 0 ? "first" : "second");
                insert.setString(2, owner);
                insert.setLong(3, i == 0 ? 1200 : 3400);
                insert.executeUpdate();
            }
        }
    }

    static String classDigest() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String name : List.of("ManagedV1Fixture.class", "ManagedV1Fixture$1.class")) {
                try (InputStream input = ManagedV1Fixture.class.getResourceAsStream(name)) {
                    if (input == null) {
                        throw new AssertionError("Missing fixture implementation bytes");
                    }
                    byte[] bytes = input.readAllBytes();
                    digest.update(name.getBytes(StandardCharsets.UTF_8));
                    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }
}
