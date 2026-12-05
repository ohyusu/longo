package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentEventDestination;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentPublication;
import io.github.ohyusu.longo.durable.admission.PostgresDurableAgentInbox;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.postgres.DurableAgentEmissionSource;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import static org.assertj.core.api.Assertions.*;

/** Real workers, native accepted commits and durable outbox delivery in two Host-owned databases. */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_HOST_ISOLATION_TEST_URL", matches = ".+")
class DurableAgentHostIsolationConformanceTest {
    @Test
    void simultaneousHostsKeepOriginalEvidenceAndDestinationAfterTheOtherHostCloses() throws Exception {
        try (var first = new Fixture("first"); var second = new Fixture("second")) {
            first.host.start();
            second.host.start();
            var a = first.start();
            var b = second.start();
            first.assertAccepted(a);
            second.assertAccepted(b);
            assertThat(first.destination.events).allMatch(event -> event.runId().equals(a));
            assertThat(second.destination.events).allMatch(event -> event.runId().equals(b));
            assertThat(first.evidence.reads.get()).isPositive();
            assertThat(second.evidence.reads.get()).isPositive();

            first.host.close();
            first.assertBorrowedResourcesOpen();
            second.assertBorrowedResourcesOpen();
            int firstDeliveries = first.destination.events.size();
            int firstReads = first.evidence.reads.get();
            var next = second.start();
            second.assertAccepted(next);
            assertThat(first.destination.events).hasSize(firstDeliveries);
            assertThat(first.evidence.reads).hasValue(firstReads);
            assertThat(second.destination.events)
                    .allMatch(event -> event.runId().equals(b) || event.runId().equals(next));
            assertThat(second.model.requests()).hasSize(2);
            second.host.close();
            second.assertBorrowedResourcesOpen();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String label;
        final PGSimpleDataSource database;
        final PostgresDurableStore store;
        final BorrowedEvidence evidence;
        final BorrowedDestination destination;
        final ScriptedModel model;
        final DurableAgentDeployment deployment;
        final DurableAgentHost host;

        Fixture(String label) throws Exception {
            this.label = label;
            // Native migrations and claims use public. Separate databases isolate the actual workers.
            database = DurablePostgresFixture.retainedDatabase("LONGO_DURABLE_HOST_ISOLATION_TEST_URL", "host");
            DurablePostgresFixture.migrate(database);
            store = new PostgresDurableStore(database);
            evidence = new BorrowedEvidence(new PostgresDurableEvidenceStore(database, label, 5));
            destination = new BorrowedDestination(new PostgresDurableAgentInbox(database, label,
                    new SecretKeySpec(new byte[32], "AES")));
            model = new ScriptedModel("model-" + label);
            for (int index = 0; index < 2; index++) {
                model.enqueue(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of(label + "-" + index), label + " accepted", List.of())));
            }
            var agent = Agent.builder().id("host-" + label).version("1").instructions("Answer").model(model).build();
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
            host = new DurableAgentHost(store, evidence, digest -> Optional.of(deployment), destination,
                    Clock.systemUTC(), configuration -> configuration
                            .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                            .worker(new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                            .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(100), 100)),
                    DurableAgentPublication.ACCEPTED_PREFIX);
        }

        ProcessRunId start() {
            return new ProcessRunId(host.agents().start(deployment, AgentRequest.text(label)).id().value());
        }

        void assertAccepted(ProcessRunId run) throws Exception {
            await(() -> !(host.agents().result(RunId.of(run.value())) instanceof DurableAgentResult.NotCompleted),
                    "Host " + label + " completion");
            var result = host.agents().result(RunId.of(run.value()));
            assertThat(result).isInstanceOfSatisfying(DurableAgentResult.Completed.class,
                    value -> assertThat(value.result().text()).isEqualTo(label + " accepted"));
            var facts = store.listEmissions(run, 0, 256);
            assertThat(facts.finalSequence()).isNotNull();
            assertThat(facts.items()).isNotEmpty();
            assertThat(facts.items()).allSatisfy(fact -> {
                assertThat(fact.schema()).isEqualTo(DurableAgentEmissionSource.SCHEMA);
                assertThat(new String(fact.payload().bytes(), StandardCharsets.UTF_8)).contains(run.value());
            });
            assertThat(facts.items()).anySatisfy(fact -> assertThat(
                    new String(fact.payload().bytes(), StandardCharsets.UTF_8)).contains(label + " accepted"));
            await(() -> destination.events.stream().anyMatch(event -> event.runId().equals(run)
                    && event.eventType().equals("RUN_SUCCEEDED")), "Host " + label + " durable outbox delivery");
            try (var connection = database.getConnection(); var query = connection.prepareStatement(
                    "SELECT count(*) FROM cfa_durable_inbox WHERE run_id=? AND tenant=?")) {
                query.setString(1, run.value());
                query.setString(2, label);
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isPositive();
                }
            }
        }

        void assertBorrowedResourcesOpen() {
            assertThat(evidence.closes).hasValue(0);
            assertThat(destination.closes).hasValue(0);
        }

        @Override public void close() {
            host.close();
            assertBorrowedResourcesOpen();
            // Deliberately retain test-owned databases and original facts for diagnosis.
        }
    }

    private static void await(BooleanSupplier condition, String description) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(25);
        assertThat(condition.getAsBoolean()).as(description).isTrue();
    }

    private static final class BorrowedDestination implements DurableAgentEventDestination, AutoCloseable {
        final PostgresDurableAgentInbox inbox;
        final List<OutboundEvent> events = new CopyOnWriteArrayList<>();
        final AtomicInteger closes = new AtomicInteger();
        BorrowedDestination(PostgresDurableAgentInbox inbox) { this.inbox = inbox; }
        @Override public void deliver(OutboundEvent event) {
            assertThat(closes).hasValue(0);
            inbox.deliver(event);
            events.add(event);
        }
        @Override public void close() { closes.incrementAndGet(); }
    }

    private static final class BorrowedEvidence implements DurableEvidenceStore, AutoCloseable {
        final DurableEvidenceStore delegate;
        final AtomicInteger closes = new AtomicInteger(), reads = new AtomicInteger();
        BorrowedEvidence(DurableEvidenceStore delegate) { this.delegate = delegate; }
        @Override public void put(String digest, byte[] bytes) { requireOpen(); delegate.put(digest, bytes); }
        @Override public byte[] get(String digest) { requireOpen(); reads.incrementAndGet(); return delegate.get(digest); }
        @Override public Optional<String> receipt(String run, String effect, String operation, String request) {
            requireOpen(); return delegate.receipt(run, effect, operation, request);
        }
        @Override public void confirm(String run, String effect, String operation, String request, String result) {
            requireOpen(); delegate.confirm(run, effect, operation, request, result);
        }
        private void requireOpen() { assertThat(closes).hasValue(0); }
        @Override public void close() { closes.incrementAndGet(); }
    }
}
