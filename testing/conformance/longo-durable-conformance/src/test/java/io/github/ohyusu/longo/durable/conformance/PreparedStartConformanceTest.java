package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentPreparedStart;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.error.DurableErrorCode;
import com.alibaba.compileflow.durable.api.error.DurableProcessException;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Prepared admission survives fresh Hosts and PostgreSQL-backed Process creation.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class PreparedStartConformanceTest {
    private static final String ARTIFACT = "e".repeat(64);
    private static DataSource database;

    @BeforeAll
    static void schema() {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
    }

    @ParameterizedTest(name = "{0}: frozen admission and original Run survive Host reconstruction")
    @EnumSource(ProcessRuntimeMode.class)
    void preparedAdmissionSurvivesRestartWithoutExtendingDeadlineOrRepeatingRun(ProcessRuntimeMode mode)
            throws Exception {
        Fixture fixture = new Fixture(mode);
        RunId run = RunId.of(UUID.randomUUID().toString());
        Instant acceptedAt = Instant.now().minusSeconds(2).truncatedTo(ChronoUnit.MILLIS);
        AgentRequest request = request();
        byte[] retainedAdmission;
        try (var preparing = fixture.host(ARTIFACT)) {
            var prepared = preparing.agents().prepare(run, fixture.deployment, request, acceptedAt);
            retainedAdmission = JsonMapper.builder().build().writeValueAsBytes(prepared);
            assertThat(preparing.agents().getRun(run)).isEmpty();
            assertThat(fixture.model.requests()).isEmpty();
        }
        var restored = JsonMapper.builder().build().readValue(retainedAdmission, DurableAgentPreparedStart.class);
        assertThat(restored.acceptedAt()).isEqualTo(acceptedAt);
        assertThat(restored.deadline()).isEqualTo(acceptedAt.plus(request.limits().maxDuration()));
        try (var creating = fixture.host(ARTIFACT)) {
            assertThat(creating.agents().start(restored).id()).isEqualTo(run);
            // Close before starting workers: the committed Run, not a local
            // executor or a second preparation, is the recovery authority.
        }
        try (var executing = fixture.host(ARTIFACT)) {
            assertThat(executing.agents().getRun(run)).isPresent();
            assertThat(executing.agents().start(restored)).isEqualTo(executing.agents().getRun(run).orElseThrow());
            var changedRequest = new AgentRequest(List.of(AgentMessage.user(MessageId.of("changed-input"),
                            "different request")), request.metadata(), request.limits());
            var changed = executing.agents().prepare(run, fixture.deployment, changedRequest, acceptedAt);
            assertThatThrownBy(() -> executing.agents().start(changed))
                .isInstanceOfSatisfying(DurableProcessException.class, failure -> assertThat(failure.getErrorCode())
                    .isEqualTo(DurableErrorCode.RUN_ALREADY_EXISTS));
            var actions = new DurableAgentProcessActions(fixture::resolve, fixture.evidence(), Clock.systemUTC());
            assertThat(actions.frame(restored.continuation()).deadline()).isEqualTo(restored.deadline().toString());
            executing.start();
            DurableAgentFaultFixture.await(() -> !(executing.agents().result(run) instanceof DurableAgentResult.NotCompleted),
                    "prepared Run completion");
            assertThat(executing.agents().result(run)).isInstanceOf(DurableAgentResult.Completed.class);
            var result = ((DurableAgentResult.Completed) executing.agents().result(run)).result();
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("prepared result");
            assertThat(result.startedAt()).isEqualTo(acceptedAt);
        }
        try (var observing = fixture.host(ARTIFACT)) {
            assertThat(observing.agents().getRun(run)).isPresent();
            assertThat(observing.agents().start(restored)).isEqualTo(observing.agents().getRun(run).orElseThrow());
            assertThat(observing.agents().result(run)).isInstanceOf(DurableAgentResult.Completed.class);
        }
        assertThat(fixture.model.requests()).hasSize(1);
    }

    @ParameterizedTest(name = "{0}: application artifact mismatch cannot create a Process")
    @EnumSource(ProcessRuntimeMode.class)
    void changedApplicationArtifactCannotStartRetainedAdmission(ProcessRuntimeMode mode) {
        Fixture fixture = new Fixture(mode);
        RunId run = RunId.of(UUID.randomUUID().toString());
        DurableAgentPreparedStart prepared;
        try (var preparing = fixture.host(ARTIFACT)) {
            prepared = preparing
                .agents()
                .prepare(run, fixture.deployment, request(),
                        Instant.now().minusSeconds(2).truncatedTo(ChronoUnit.MILLIS));
        }
        try (var wrongArtifact = fixture.host("f".repeat(64))) {
            assertThatThrownBy(() -> wrongArtifact.agents().start(prepared))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("original");
            assertThat(wrongArtifact.agents().getRun(run)).isEmpty();
        }
        try (var creating = fixture.host(ARTIFACT)) {
            creating.agents().start(prepared);
        }
        try (var wrongArtifact = fixture.host("f".repeat(64))) {
            assertThat(wrongArtifact.agents().getRun(run)).isPresent();
            assertThatThrownBy(() -> wrongArtifact.agents().start(prepared))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("original");
        }
        assertThat(fixture.model.requests()).isEmpty();
    }

    private static AgentRequest request() {
        return new AgentRequest(List.of(AgentMessage.user(MessageId.of("prepared-user"), "answer")),
                Map.of("inputId", "prepared-input"),
                RunLimits.builder().maxProviderTurns(1).maxDuration(Duration.ofMinutes(2)).build());
    }

    private static final class Fixture {
        private final String tenant = UUID.randomUUID().toString();
        private final ProcessRuntimeMode mode;
        private final ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("prepared-final"), "prepared result",
                    List.of())));
        private final DurableAgentDeployment deployment;

        private Fixture(ProcessRuntimeMode mode) {
            this.mode = mode;
            Agent agent =
                    Agent
                .builder()
                .id("prepared-conformance")
                .version("1")
                .instructions("Answer")
                .model(model)
                .build();
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        }

        private Optional<DurableAgentDeployment> resolve(
                DurableAgentBindingDigest digest) {
            return digest.value().equals(DurableAgentBindingIdentity.create(deployment).digest())
                    ? Optional.of(deployment)
                    : Optional.empty();
        }

        private PostgresDurableEvidenceStore evidence() {
            return new PostgresDurableEvidenceStore(DurablePostgresFixture.fromEnvironment(), tenant, 5);
        }

        private DurableAgentHost host(String artifact) {
            return new DurableAgentHost(new PostgresDurableStore(DurablePostgresFixture.fromEnvironment()), evidence(),
                    this::resolve, event -> {}, Clock.systemUTC(),
                    config -> config
                        .runtimeMode(mode)
                        .worker(
                                new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                                        Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                        .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(100), 100)), artifact, DurableAgentPublication.NONE);
        }
    }
}
