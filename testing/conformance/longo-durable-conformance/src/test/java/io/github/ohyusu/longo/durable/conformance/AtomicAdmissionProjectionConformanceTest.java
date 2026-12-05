package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.postgres.DurableAgentEmissionSource;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.engine.ProcessModelType;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.ds.PGSimpleDataSource;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.*;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.runtime.DefaultDurableProcessEngine;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.ProcessDefinition;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Real PostgreSQL transaction cuts, with existing CF as the only execution authority.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_PROTOCOL_TEST_URL", matches = ".+")
class AtomicAdmissionProjectionConformanceTest {
    private static DataSource database;
    private static final ProcessDefinition DEFINITION = ProcessDefinition.inline(ProcessModelType.TBBPM,
            "atomic-publication",
            """
            <bpm code="atomic-publication" name="Atomic publication">
              <start id="start"><transition to="end"/></start><end id="end"/>
            </bpm>
            """);

    @BeforeAll
    static void schema() {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(System.getenv("LONGO_PROTOCOL_TEST_URL"));
        source.setUser(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_PASSWORD", ""));
        source.setConnectTimeout(3);
        source.setSocketTimeout(10);
        database = source;
        DurablePostgresFixture.migrate(database);
    }

    @Test
    void callerOwnedParticipantNeverCommitsOrClosesAndRollbackLeavesNoRun() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = database.getConnection()) {
            var prepared = fixture.prepare();
            connection.setAutoCommit(false);
            fixture.admission.stage(connection, prepared.run(), true);
            assertThat(fixture.store.findRun(prepared.run().runId())).isEmpty();
            assertThat(connection.isClosed()).isFalse();
            assertThat(connection.getAutoCommit()).isFalse();
            connection.rollback();
            assertThat(fixture.store.findRun(prepared.run().runId())).isEmpty();
        }
    }

    @Test
    void rollbackAfterInputAndAdmissionInsertLeavesNeitherAcceptedRunNorSessionInput() {
        var writes = new AtomicInteger();
        var staged = new java.util.concurrent.atomic.AtomicReference<ProcessRunId>();
        try (Fixture f = new Fixture(admissionWrites(database, writes, staged::get))) {
            var original = f.prepare();
            staged.set(original.run().runId());
            assertFailure(() -> f.protocol.submit("rollback", bytes("same"), session(0), () -> original),
                    Failure.STORE_UNAVAILABLE);
            assertThat(writes).hasValue(1);
            assertThat(f.protocol.lookup("rollback", bytes("same"))).isEmpty();
            assertThat(f.protocol.sessionHead("session")).isZero();
            assertThat(f.protocol.sessionFacts("session", 0, 10)).isEmpty();
            assertThat(f.store.findRun(original.run().runId())).isEmpty();
        }
    }

    @Test
    void foreignEnginePreparedIsRejectedBeforeAnyReceiptOrInputWrite() {
        var writes = new AtomicInteger();
        try (Fixture owner = new Fixture(admissionWrites(database, writes, () -> null));
                Fixture foreign = new Fixture()) {
            var candidate = foreign.prepare();
            var protocol = owner.protocol;
            assertThatThrownBy(() -> protocol.submit("foreign", bytes("intent"), session(0), () -> candidate))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(writes).hasValue(0);
            assertThat(protocol.lookup("foreign", bytes("intent"))).isEmpty();
            assertThat(protocol.sessionHead("session")).isZero();
            assertThat(protocol.sessionFacts("session", 0, 10)).isEmpty();
            assertThat(owner.store.findRun(candidate.run().runId())).isEmpty();
        }
    }

    @Test
    void lostAdmissionAcknowledgementReadsOriginalReceiptOnFreshConnection() {
        var armed = new AtomicBoolean();
        var preparations = new AtomicInteger();
        try (Fixture f = new Fixture(faultDatabase(armed, true))) {
            var receipt = f.protocol.submit("lost-ack", bytes("intent"), session(0), () -> {
                preparations.incrementAndGet();
                var prepared = f.prepare();
                armed.set(true);
                return prepared;
            });
            assertThat(armed).isFalse();
            assertThat(preparations).hasValue(1);
            assertThat(f.protocol.lookup("lost-ack", bytes("intent"))).contains(receipt);
            assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(1);
            assertThat(f.store.findRun(receipt.runId())).isPresent();
            f.complete(receipt.runId(), "answer");
            f.protocol.project(receipt.runId(), 10);
        }
    }

    @Test
    void lostAdmissionAcknowledgementPreservesUnknownWhenResolutionIsUnavailable() {
        var armed = new AtomicBoolean();
        var unavailable = new AtomicBoolean(true);
        var resolutions = new AtomicInteger();
        var preparations = new AtomicInteger();
        try (Fixture f = new Fixture(unknownCommitDatabase(armed, true, unavailable, resolutions))) {
            assertThatThrownBy(() -> f.protocol.submit("unknown-lookup", bytes("intent"), session(0), () -> {
                preparations.incrementAndGet();
                var prepared = f.prepare();
                armed.set(true);
                return prepared;
            })).isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> {
                assertThat(failure.failure()).isEqualTo(Failure.OUTCOME_UNKNOWN);
                assertThat(failure.getSuppressed()).hasSize(1);
            });
            assertThat(armed).isFalse();
            assertThat(preparations).hasValue(1);
            assertThat(resolutions).hasValue(1);
            unavailable.set(false);
            var receipt = f.protocol.lookup("unknown-lookup", bytes("intent")).orElseThrow();
            assertThat(f.protocol.submit("unknown-lookup", bytes("intent"), session(0), () -> {
                throw new AssertionError("An original receipt must not repeat preparation");
            })).isEqualTo(receipt);
            assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(1);
            f.complete(receipt.runId(), "answer");
            f.protocol.project(receipt.runId(), 10);
        }
    }

    @Test
    void unknownCommitWithEmptyReceiptDoesNotReplayAdmission() {
        var armed = new AtomicBoolean();
        var resolutions = new AtomicInteger();
        var preparations = new AtomicInteger();
        var run = new java.util.concurrent.atomic.AtomicReference<ProcessRunId>();
        try (Fixture f = new Fixture(
                unknownCommitDatabase(armed, false, new AtomicBoolean(), resolutions))) {
            assertFailure(() -> f.protocol.submit("unknown-empty", bytes("intent"), session(0), () -> {
                preparations.incrementAndGet();
                var prepared = f.prepare();
                run.set(prepared.run().runId());
                armed.set(true);
                return prepared;
            }), Failure.OUTCOME_UNKNOWN);
            assertThat(armed).isFalse();
            assertThat(preparations).hasValue(1);
            assertThat(resolutions).hasValue(1);
            assertThat(f.protocol.lookup("unknown-empty", bytes("intent"))).isEmpty();
            assertThat(f.protocol.sessionHead("session")).isZero();
            assertThat(f.store.findRun(run.get())).isEmpty();
        }
    }

    @Test
    void lostMutationAcknowledgementReadsOriginalFactWithoutAppendingAgain() {
        var armed = new AtomicBoolean();
        try (Fixture f = new Fixture(faultDatabase(armed, true))) {
            armed.set(true);
            var original = f.protocol.mutate("edit-ack", new SessionTarget("session", 0),
                    bytes("edit"), fact("edit"));
            assertThat(armed).isFalse();
            assertThat(f.protocol.mutate("edit-ack", new SessionTarget("session", 0),
                    bytes("edit"), fact("edit"))).isEqualTo(original);
            assertThat(f.protocol.sessionFacts("session", 0, 10)).containsExactly(original);
        }
    }

    @Test
    void concurrentSameKeyReturnsOneRunAndOneInputWhileChangedIntentConflicts() throws Exception {
        try (Fixture f = new Fixture()) {
            var ready = new CountDownLatch(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                Callable<DurableAgentReceipt> call =
                        () -> f.protocol.submit("race", bytes("intent"), session(0), () -> {
                    var prepared = f.prepare();
                    ready.countDown();
                    try {
                        if (!ready.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("prepare barrier");
                        }
                    } catch (InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                    return prepared;
                });
                var one = pool.submit(call);
                var two = pool.submit(call);
                DurableAgentReceipt first = one.get(20, TimeUnit.SECONDS);
                DurableAgentReceipt second = two.get(20, TimeUnit.SECONDS);
                assertThat(first).isEqualTo(second);
                assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(1);
                assertFailure(() -> f.protocol.submit("race", bytes("different"), session(0), f::prepare),
                        Failure.INTENT_CONFLICT);
                assertFailure(() -> f.protocol.submit("race", bytes("intent"), Optional.empty(), f::prepare),
                        Failure.INTENT_CONFLICT);
                f.complete(first.runId(), "answer");
                f.protocol.project(first.runId(), 10);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void originalReceiptPrecedesAliasResolutionAndBusyGate() {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt original = f.protocol.submit("request", bytes("intent"), session(0), f::prepare);
            assertThat(f.protocol.submit("request", bytes("intent"), session(0), () -> {
                throw new AssertionError("alias deleted");
            })).isEqualTo(original);
            assertFailure(() -> f.protocol.submit("second", bytes("new"), session(1), f::prepare), Failure.SESSION_BUSY);
            assertFailure(() -> f.protocol.mutate("edit", new SessionTarget("session", 1), bytes("edit"), fact("edit")),
                    Failure.SESSION_BUSY);
            f.complete(original.runId(), "answer");
            f.protocol.project(original.runId(), 10);
            assertThat(f.protocol.lookup("request", bytes("intent"))).contains(original);
            assertThat(f.protocol.submit("request", bytes("intent"), session(0), () -> {
                throw new AssertionError("alias deleted after settlement");
            })).isEqualTo(original);
        }
    }

    @Test
    void projectionRetriesAndFinalAppendSettlementReleaseCommitTogether() {
        var armed = new AtomicBoolean();
        try (Fixture f = new Fixture(faultDatabase(armed, false))) {
            DurableAgentReceipt admitted = f.protocol.submit("project", bytes("intent"), session(0), f::prepare);
            assertThat(f.protocol.pendingProjection(10)).isEmpty();
            f.complete(admitted.runId(), "one", "two");
            var recovering = new PostgresDurableAgentProtocol(f.scope, f.admission);
            assertThat(recovering.pendingProjection(10)).containsExactly(admitted.runId());
            armed.set(true);
            assertFailure(() -> f.protocol.project(admitted.runId(), 10), Failure.STORE_UNAVAILABLE);
            assertThat(armed).isFalse();
            assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(1);
            assertThat(f.protocol.inspect(admitted.runId()).orElseThrow().projectedSequence()).isZero();
            DurableAgentReceipt first = f.protocol.project(admitted.runId(), 1);
            assertThat(first.settled()).isFalse();
            assertThat(first.projectedSequence()).isEqualTo(1);
            DurableAgentReceipt settled = f.protocol.project(admitted.runId(), 1);
            assertThat(settled.settled()).isTrue();
            assertThat(settled.settledFinalSequence()).isEqualTo(2);
            assertThat(recovering.pendingProjection(10)).isEmpty();
            assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(3);
            DurableAgentReceipt next = f.protocol.submit("next", bytes("next"), session(3), f::prepare);
            assertThat(f.protocol.project(admitted.runId(), 1)).isEqualTo(settled);
            assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(4);
            f.complete(next.runId(), "next answer");
            f.protocol.project(next.runId(), 10);
        }
    }

    @Test
    void missingEmissionNeverAdvancesCursorOrReleasesGate() throws Exception {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt admitted = f.protocol.submit("gap", bytes("intent"), session(0), f::prepare);
            f.complete(admitted.runId(), "one", "two");
            var original = f.store.listEmissions(admitted.runId(), 0, 10).items().get(0);
            try (Connection c = database.getConnection();
                    var delete =
                    c.prepareStatement("DELETE FROM public.cf_durable_emission WHERE run_id=? AND emission_seq=1")) {
                delete.setObject(1, UUID.fromString(admitted.runId().value()));
                delete.executeUpdate();
            }
            assertFailure(() -> f.protocol.project(admitted.runId(), 10), Failure.PROTOCOL_CONFLICT);
            assertThat(f.protocol.inspect(admitted.runId()).orElseThrow().projectedSequence()).isZero();
            assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(1);
            try (Connection c = database.getConnection();
                    var insert = c.prepareStatement("INSERT INTO public.cf_durable_emission VALUES (?,1,?,?,?)")) {
                insert.setObject(1, UUID.fromString(admitted.runId().value()));
                insert.setString(2, original.schema());
                insert.setBytes(3, original.payload().bytes());
                insert.setString(4, original.digest());
                assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class)
                    .hasMessageContaining("CF_PUBLICATION_SEALED");
            }
            assertFailure(() -> f.protocol.project(admitted.runId(), 10), Failure.PROTOCOL_CONFLICT);
        }
    }

    @Test
    void corruptedAcceptedFactFailsClosedWithoutAdvancingProjection() throws Exception {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt admitted = f.protocol.submit("corrupt", bytes("intent"), session(0), f::prepare);
            f.append(admitted.runId(), "one");
            var original = f.store.listEmissions(admitted.runId(), 0, 10).items().get(0);
            try (Connection c = database.getConnection()) {
                try (var delete = c.prepareStatement("DELETE FROM public.cf_durable_emission WHERE run_id=?")) {
                    delete.setObject(1, UUID.fromString(admitted.runId().value()));
                    delete.executeUpdate();
                }
                try (var insert = c.prepareStatement("INSERT INTO public.cf_durable_emission VALUES (?,1,?,?,?)")) {
                    insert.setObject(1, UUID.fromString(admitted.runId().value()));
                    insert.setString(2, original.schema());
                    insert.setBytes(3, original.payload().bytes());
                    insert.setString(4, "0".repeat(64));
                    insert.executeUpdate();
                }
            }
            f.complete(admitted.runId());
            assertFailure(() -> f.protocol.project(admitted.runId(), 10), Failure.PROTOCOL_CONFLICT);
            assertThat(f.protocol.inspect(admitted.runId()).orElseThrow().projectedSequence()).isZero();
            assertThat(f.protocol.inspect(admitted.runId()).orElseThrow().settled()).isFalse();
            assertThat(f.protocol.sessionFacts("session", 0, 10)).hasSize(1);
        }
    }

    @Test
    void sessionlessCompletionRetainsFactsWithoutSyntheticSessionOrGate() throws Exception {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt admitted =
                    f.protocol.submit("no-session", bytes("intent"), Optional.empty(), f::prepare);
            f.complete(admitted.runId(), "answer");
            DurableAgentReceipt settled = f.protocol.project(admitted.runId(), 10);
            assertThat(settled.settlementKind()).isEqualTo("NO_SESSION");
            assertThat(settled.settled()).isTrue();
            assertThat(f.store.listEmissions(admitted.runId(), 0, 10).items()).hasSize(1);
            try (Connection c = database.getConnection();
                    var q = c.prepareStatement("SELECT count(*) FROM cfa_durable_session_head WHERE scope_id=?")) {
                q.setString(1, f.scope);
                try (var rows = q.executeQuery()) {
                    rows.next();
                    assertThat(rows.getLong(1)).isZero();
                }
            }
        }
    }

    @Test
    void cancelledRunSettlesEmptyAcceptedPrefixAndReleasesWithoutInventingAgentFact() {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt admitted = f.protocol.submit("cancel", bytes("intent"), session(0), f::prepare);
            f.store.requestCancel(new DurableStore.CancelCommand(admitted.runId()));
            var settled = f.protocol.project(admitted.runId(), 256);
            assertThat(settled.terminalKind()).isEqualTo("CANCELLED");
            assertThat(settled.settledFinalSequence()).isZero();
            assertThat(f.protocol.sessionFacts("session", 0, 256)).hasSize(1);
            var next = f.protocol.submit("after-cancel", bytes("next"), session(1), f::prepare);
            f.complete(next.runId(), "answer");
            f.protocol.project(next.runId(), 256);
        }
    }

    @Test
    void failedRunSettlesOnlyPreviouslyAcceptedFactsAndPreservesOriginalReceipt() {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt admitted = f.protocol.submit("fail", bytes("intent"), session(0), f::prepare);
            var first =
                    f.store
                .claimRun(new DurableStore.RunClaimRequest("failure-test", Duration.ofMinutes(1)))
                .orElseThrow();
            f.store.commitTurn(first.lease(),
                    new DurableStore.TurnCommit(List.of(), List.of(),
                            new DurableStore.RunnableTurn(first.continuation()), List.of(fact("accepted progress"))));
            var last =
                    f.store
                .claimRun(new DurableStore.RunClaimRequest("failure-test", Duration.ofMinutes(1)))
                .orElseThrow();
            f.store.commitTurn(last.lease(),
                    new DurableStore.TurnCommit(List.of(), List.of(),
                            new DurableStore.FailedTurn("AGENT_FAILED", "Cannot continue")));
            var settled = f.protocol.project(admitted.runId(), 256);
            assertThat(settled.terminalKind()).isEqualTo("FAILED");
            assertThat(settled.settledFinalSequence()).isEqualTo(1);
            assertThat(f.protocol.sessionFacts("session", 0, 256)).hasSize(2);
            assertThat(f.protocol.lookup("fail", bytes("intent"))).contains(admitted);
        }
    }

    @Test
    void explicitMutationsHaveTheirOwnIdentityAndReplayEvenDuringLaterRun() {
        try (Fixture f = new Fixture()) {
            var first = f.protocol.mutate("same-key", new SessionTarget("session", 0), bytes("edit"), fact("edit"));
            DurableAgentReceipt admitted = f.protocol.submit("same-key", bytes("admit"), session(1), f::prepare);
            assertThat(f.protocol.mutate("same-key", new SessionTarget("session", 0), bytes("edit"), fact("edit")))
                .isEqualTo(first);
            assertFailure(() -> f.protocol.mutate("same-key", new SessionTarget("session", 0), bytes("edit"),
                            fact("changed")), Failure.INTENT_CONFLICT);
            f.complete(admitted.runId(), "answer");
            f.protocol.project(admitted.runId(), 10);
        }
    }

    @Test
    void trustedScopesIsolateIdentityQueriesAndProjection() {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt admitted = f.protocol.submit("scope-key", bytes("intent"), Optional.empty(), f::prepare);
            var other = new PostgresDurableAgentProtocol(UUID.randomUUID().toString(), f.admission);
            assertThat(other.inspect(admitted.runId())).isEmpty();
            assertThat(other.lookup("scope-key", bytes("intent"))).isEmpty();
            assertFailure(() -> other.project(admitted.runId(), 10), Failure.NOT_FOUND);
            assertFailure(() -> other.requireRun(admitted.runId()), Failure.NOT_FOUND);
            assertThat(other.pendingProjection(10)).isEmpty();
            assertThat(other.sessionHead("session")).isZero();
            assertThat(other.sessionFacts("session", 0, 10)).isEmpty();
            f.complete(admitted.runId(), "answer");
            f.protocol.project(admitted.runId(), 10);
        }
    }

    @Test
    void acceptedFactsAndFinalCursorAreImmutableAndUnsettledPublicationBlocksRetention() throws Exception {
        try (Fixture f = new Fixture()) {
            DurableAgentReceipt admitted = f.protocol.submit("retention", bytes("intent"), session(0), f::prepare);
            f.complete(admitted.runId(), "answer");
            try (Connection c = database.getConnection();
                    var q =
                    c.prepareStatement("UPDATE public.cf_durable_emission SET schema_id='different' WHERE run_id=?")) {
                q.setObject(1, UUID.fromString(admitted.runId().value()));
                assertThatThrownBy(q::executeUpdate).isInstanceOf(SQLException.class);
            }
            assertThat(f.store.purgeTerminalRunRows(Duration.ofMillis(1), 100)).isZero();
            assertThat(f.protocol.project(admitted.runId(), 10).settled()).isTrue();
            assertThat(f.store.findRun(admitted.runId())).isPresent();
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void realAgentTurnPublishesOnlyAcceptedFactsAndFreshHostProjectsOnce(
            ProcessRuntimeMode mode) throws Exception {
        String scope = UUID.randomUUID().toString();
        var model = new ScriptedModel("atomic-model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "answer"), "atomic answer", List.of())));
        var agent = Agent
            .builder()
            .id("atomic-agent")
            .version("1")
            .instructions("Answer")
            .model(model)
            .build();
        var deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent,
                        "a".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(),
                        "c".repeat(64)));
        var evidence =
                new PostgresDurableEvidenceStore(database, scope, 5);
        var store = new PostgresDurableStore(database);
        PostgresDurableAgentProtocol protocol;
        Supplier<DurableAgentHost> host =
                () -> new DurableAgentHost(store, evidence,
                        digest -> digest
                            .value()
                            .equals(DurableAgentBindingIdentity
                                .create(deployment)
                                .digest())
                        ? Optional.of(deployment)
                        : Optional.empty(), event -> {}, Clock.systemUTC(),
                        config -> config
                            .runtimeMode(mode)
                            .worker(
                                    new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                                            Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1)),
                        "e".repeat(64), DurableAgentPublication.ACCEPTED_PREFIX);
        var request = new AgentRequest(List.of(AgentMessage.user(MessageId.of(
                                "input"), "answer")), Map.of(),
                RunLimits.builder().maxProviderTurns(1).maxDuration(Duration.ofMinutes(
                        1)).build());
        DurableAgentReceipt receipt;
        try (var preparing = host.get()) {
            var admission = PostgresDurableAdmission.bind(preparing.engine());
            protocol = new PostgresDurableAgentProtocol(scope, admission);
            receipt = protocol.submit("real", bytes("intent"), session(0), () -> {
                var prepared = preparing
                    .agents()
                    .prepare(RunId.of(UUID.randomUUID().toString()),
                            deployment, request);
                var nativeStart = preparing.agents().prepareNative(prepared);
                return new PreparedAdmission(admission.prepare(nativeStart.runId(), nativeStart.definition(),
                                nativeStart.input()), fact("answer"));
            });
            assertThat(model.requests()).isEmpty();
        }
        try (var executing = host.get()) {
            executing.start();
            DurableAgentFaultFixture.await(() -> store.findRun(receipt.runId()).orElseThrow().status().isTerminal(),
                    "atomic Agent completion");
        }
        var emissions = store.listEmissions(receipt.runId(), 0, 256);
        assertThat(emissions.items()).isNotEmpty();
        assertThat(emissions.finalSequence()).isEqualTo(emissions.lastSequence());
        try (var projecting = host.get()) {
            protocol = new PostgresDurableAgentProtocol(scope, PostgresDurableAdmission.bind(projecting.engine()));
            DurableAgentReceipt settled = protocol.project(receipt.runId(), 256);
            assertThat(settled.settled()).isTrue();
            assertThat(protocol.project(receipt.runId(), 256)).isEqualTo(settled);
            assertThat(protocol.sessionFacts("session", 0, 256)).hasSize((int) emissions.lastSequence() + 1);
        }
        assertThat(emissions
            .items()
            .stream()
            .map(item -> new String(item.payload().payload(), StandardCharsets.UTF_8))
            .toList())
            .anyMatch(value -> value.contains("atomic answer"));
        assertThat(model.requests()).hasSize(1);
    }

    private static Optional<SessionTarget> session(long head) {
        return Optional.of(new SessionTarget("session", head));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static DurableStore.Emission fact(String value) {
        return new DurableStore.Emission("conformance.fact/v1", new DurableStore.Envelope(bytes(value)));
    }

    private static void assertFailure(Runnable action, Failure expected) {
        assertThatThrownBy(action::run)
            .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> assertThat(failure.failure())
                .isEqualTo(expected));
    }

    static final class Fixture implements AutoCloseable {
        final String scope;
        final PostgresDurableStore store;
        final DefaultDurableProcessEngine engine;
        final PostgresDurableAdmission admission;
        final PostgresDurableAgentProtocol protocol;

        Fixture() {
            this(database);
        }

        Fixture(DataSource transactionSource) {
            this(transactionSource, UUID.randomUUID().toString(), database);
        }

        Fixture(DataSource transactionSource, String scope, DataSource resourceSource) {
            this.scope = scope;
            store = new PostgresDurableStore(transactionSource);
            engine = (DefaultDurableProcessEngine) DurableProcessEngineFactory.create(DurableProcessEngineConfig
                    .builder(store)
            .extensionResources(DurablePostgresFixture.controlOnlyResources(resourceSource, java.util.UUID.randomUUID().toString()))
                    .worker(new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(30),
                            Duration.ofMillis(100), Duration.ofSeconds(1), 100, 16, 1, 1, 1))
                    .build());
            admission = PostgresDurableAdmission.bind(engine);
            protocol = new PostgresDurableAgentProtocol(scope, admission);
        }

        PreparedAdmission prepare() {
            return new PreparedAdmission(admission.prepare(new ProcessRunId(UUID.randomUUID().toString()), DEFINITION,
                            Map.of()), fact("input"));
        }

        void complete(ProcessRunId run, String... facts) {
            commit(run, true, facts);
        }

        void append(ProcessRunId run, String... facts) {
            commit(run, false, facts);
        }

        private void commit(ProcessRunId run, boolean terminal, String... facts) {
            var claim =
                    store
                .claimRun(new DurableStore.RunClaimRequest("protocol-test", Duration.ofMinutes(1)))
                .orElseThrow();
            assertThat(claim.lease().runId()).isEqualTo(run);
            assertThat(store.commitTurn(claim.lease(),
                    new DurableStore.TurnCommit(List.of(), List.of(),
                            terminal ? new DurableStore.SucceededTurn(new DurableStore.Envelope(bytes("{}")))
                                     : new DurableStore.RunnableTurn(claim.continuation()),
                            Arrays.stream(facts).map(AtomicAdmissionProjectionConformanceTest::fact).toList())))
                .isTrue();
        }

        @Override
        public void close() {
            engine.close();
        }
    }

    /**
     * Counts attempted admission/input writes, optionally failing after the native Run has been staged.
     */
    static DataSource admissionWrites(DataSource database, AtomicInteger writes,
            Supplier<ProcessRunId> failAfterStaged) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                 proxy,
                                                                                                                                 method,
                                                                                                                                 args
                                                                                                                         ) -> {
            try {
                Object result = method.invoke(database, args);
                if (!(result instanceof Connection connection)) {
                    return result;
                }
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                            ignored,
                                                                                                                            operation,
                                                                                                                            values
                                                                                                                    ) -> {
                    try {
                        if (operation.getName().equals("prepareStatement")
                                && (values[0].toString().startsWith("INSERT INTO cfa_durable_admission")
                                || values[0].toString().startsWith("INSERT INTO cfa_durable_session_fact"))) {
                            writes.incrementAndGet();
                            ProcessRunId staged = failAfterStaged.get();
                            if (staged != null) {
                                try (var query =
                                        connection.prepareStatement(
                                                "SELECT count(*) FROM public.cf_durable_run WHERE run_id=?")) {
                                    query.setObject(1, UUID.fromString(staged.value()));
                                    try (var rows = query.executeQuery()) {
                                        rows.next();
                                        assertThat(rows.getInt(1)).isOne();
                                    }
                                }
                                throw new SQLException("injected receipt insertion failure after native stage");
                            }
                        }
                        return operation.invoke(connection, values);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
    }

    /**
     * Injects an unconfirmed commit attempt, then optionally denies the fresh resolution connection.
     * Rolling back inside this proxy models an empty lookup without telling the transaction owner
     * that rollback occurred: the caller must still preserve UNKNOWN and never replay its callback.
     */
    private static DataSource unknownCommitDatabase(AtomicBoolean armed, boolean commitBeforeFailure,
            AtomicBoolean lookupUnavailable, AtomicInteger resolutions) {
        var injected = new AtomicBoolean();
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    try {
                        if (method.getName().equals("getConnection") && injected.get()) {
                            resolutions.incrementAndGet();
                            if (lookupUnavailable.get()) {
                                throw new SQLException("injected unavailable receipt resolution");
                            }
                        }
                        Object result = method.invoke(database, args);
                        if (!(result instanceof Connection connection)) {
                            return result;
                        }
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class}, (ignored, operation, values) -> {
                                    try {
                                        if (operation.getName().equals("commit")
                                                && armed.compareAndSet(true, false)) {
                                            if (commitBeforeFailure) {
                                                connection.commit();
                                            } else {
                                                connection.rollback();
                                            }
                                            injected.set(true);
                                            throw new SQLException("injected unconfirmed commit");
                                        }
                                        return operation.invoke(connection, values);
                                    } catch (InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static DataSource faultDatabase(AtomicBoolean armed, boolean lostCommit) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                 proxy,
                                                                                                                                 method,
                                                                                                                                 args
                                                                                                                         ) -> {
            try {
                Object result = method.invoke(database, args);
                if (!(result instanceof Connection connection)) {
                    return result;
                }
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                            ignored,
                                                                                                                            operation,
                                                                                                                            values
                                                                                                                    ) -> {
                    try {
                        if (lostCommit && operation.getName().equals("commit") && armed.compareAndSet(true, false)) {
                            connection.commit();
                            throw new SQLException("injected committed ACK loss");
                        }
                        Object response = operation.invoke(connection, values);
                        if (!lostCommit && operation.getName().equals("prepareStatement")
                                && values[0].toString().startsWith("UPDATE cfa_durable_admission SET projected_seq")) {
                            PreparedStatement statement = (PreparedStatement) response;
                            return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                                                        a,
                                                                                                                                                                        command,
                                                                                                                                                                        parameters
                                                                                                                                                                ) -> {
                                if (command.getName().equals("executeUpdate") && armed.compareAndSet(true, false)) {
                                    throw new SQLException("injected final settlement failure");
                                }
                                try {
                                    return command.invoke(statement, parameters);
                                } catch (InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
                        }
                        return response;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
    }
}
