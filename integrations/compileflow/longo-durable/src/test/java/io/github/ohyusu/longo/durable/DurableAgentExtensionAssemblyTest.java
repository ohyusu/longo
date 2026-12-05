package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.extension.DurableAgentEmissionAdapter;
import io.github.ohyusu.longo.durable.extension.DurableAgentOutboxAdapter;
import com.alibaba.compileflow.common.extension.ExtensionManager;
import com.alibaba.compileflow.common.extension.ExtensionRealization;
import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.engine.CompileFlowException;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.emission.DurableTurnEmissionSource;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.lang.reflect.Proxy;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class DurableAgentExtensionAssemblyTest {
    @Test
    void absentHostResourcesFailAssemblyBeforeAnyStoreOperationOrWorkerStarts() {
        for (Class<?> missing : List.of(DurableAgentEventDestination.class,
                DurableAgentPublication.class, DurableEvidenceStore.class)) {
            var resources = ExtensionResources.builder();
            if (missing != DurableAgentEventDestination.class) {
                resources.bind(DurableAgentEventDestination.class, event -> {});
            }
            if (missing != DurableAgentPublication.class) {
                resources.bind(DurableAgentPublication.class, DurableAgentPublication.ACCEPTED_PREFIX);
            }
            if (missing != DurableEvidenceStore.class) {
                resources.bind(DurableEvidenceStore.class, new TestEvidenceStore());
            }
            assertThatThrownBy(() -> DurableProcessEngineFactory.create(configuration(resources.build()).build()))
                    .isInstanceOf(CompileFlowException.ConfigurationException.class)
                    .hasStackTraceContaining("Missing extension resource: " + missing.getName());
        }
    }

    @Test
    void anotherDeclaredExtractorCannotReplaceTheFixedHostPublicationAlgorithm(@TempDir Path providers)
            throws Exception {
        Path declaration = providers.resolve("META-INF/services/com.alibaba.compileflow.common.extension.Extension");
        Files.createDirectories(declaration.getParent());
        Files.writeString(declaration, ConflictingSource.class.getName() + "\n");
        try (var loader = new URLClassLoader(new java.net.URL[] {providers.toUri().toURL()}, getClass().getClassLoader())) {
            ConflictingSource.constructions.set(0);
            for (var publication : DurableAgentPublication.values()) {
                assertThatThrownBy(() -> {
                    try (var ignored = new DurableAgentHost(store(), new TestEvidenceStore(),
                            digest -> Optional.empty(), event -> {}, java.time.Clock.systemUTC(),
                            builder -> builder.classLoader(loader).worker(disabledWorker()), publication)) {
                    }
                }).isInstanceOf(CompileFlowException.ConfigurationException.class)
                        .hasMessageContaining("DurableAgentHost requires its fixed publication source");
            }
            assertThat(ConflictingSource.constructions).hasValue(0);
        }
    }

    @Test
    void anotherDeclaredSinkCannotReplaceTheBorrowedHostDestination(@TempDir Path providers)
            throws Exception {
        Path declaration = providers.resolve("META-INF/services/com.alibaba.compileflow.common.extension.Extension");
        Files.createDirectories(declaration.getParent());
        Files.writeString(declaration, ConflictingSink.class.getName() + "\n");
        try (var loader = new URLClassLoader(new java.net.URL[] {providers.toUri().toURL()}, getClass().getClassLoader())) {
            ConflictingSink.constructions.set(0);
            for (var publication : DurableAgentPublication.values()) {
                assertThatThrownBy(() -> {
                    try (var ignored = new DurableAgentHost(store(), new TestEvidenceStore(),
                            digest -> Optional.empty(), event -> {}, java.time.Clock.systemUTC(),
                            builder -> builder.classLoader(loader).worker(disabledWorker()), publication)) {
                    }
                }).isInstanceOf(CompileFlowException.ConfigurationException.class)
                        .hasMessageContaining("DurableAgentHost requires its fixed event destination");
            }
            assertThat(ConflictingSink.constructions).hasValue(0);
        }
    }

    @Test
    void missingFixedAdapterCannotSilentlyDisablePublicationOrDelivery(@TempDir Path providers)
            throws Exception {
        String service = "META-INF/services/com.alibaba.compileflow.common.extension.Extension";
        for (Class<?> missing : List.of(DurableAgentEmissionAdapter.class, DurableAgentOutboxAdapter.class)) {
            Path directory = providers.resolve(missing.getSimpleName());
            Path declaration = directory.resolve(service);
            Files.createDirectories(declaration.getParent());
            Class<?> remaining = missing == DurableAgentEmissionAdapter.class
                    ? DurableAgentOutboxAdapter.class : DurableAgentEmissionAdapter.class;
            Files.writeString(declaration, remaining.getName() + "\n");
            try (var loader = new URLClassLoader(new java.net.URL[] {directory.toUri().toURL()},
                    getClass().getClassLoader()) {
                @Override
                public java.util.Enumeration<java.net.URL> getResources(String name) throws java.io.IOException {
                    return service.equals(name) ? findResources(name) : super.getResources(name);
                }
            }) {
                for (var publication : DurableAgentPublication.values()) {
                    assertThatThrownBy(() -> {
                        try (var ignored = new DurableAgentHost(store(), new TestEvidenceStore(),
                                digest -> Optional.empty(), event -> {}, java.time.Clock.systemUTC(),
                                builder -> builder.classLoader(loader).worker(disabledWorker()), publication)) {
                        }
                    }).isInstanceOf(CompileFlowException.ConfigurationException.class)
                            .hasMessageContaining(missing == DurableAgentEmissionAdapter.class
                                    ? "DurableAgentHost requires its fixed publication source"
                                    : "DurableAgentHost requires its fixed event destination");
                }
            }
        }
    }

    @Test
    void explicitNoneNeverReadsEvidenceAndClosingEnginePreservesBorrowedResources() {
        var evidence = new BorrowedEvidence();
        var destination = new BorrowedDestination();
        var resources = ExtensionResources.builder()
                .bind(DurableEvidenceStore.class, evidence)
                .bind(DurableAgentEventDestination.class, destination)
                .bind(DurableAgentPublication.class, DurableAgentPublication.NONE).build();
        try (var manager = new ExtensionManager(getClass().getClassLoader(), resources)) {
            var source = manager.getExtensions(DurableTurnEmissionSource.EXT_CODE, DurableTurnEmissionSource.class);
            assertThat(source).hasSize(1);
            var run = ProcessRunId.random();
            var process = UUID.randomUUID();
            assertThat(source.get(0).deriveEmissions(run, process, List.of(), List.of(), Map.of())).isEmpty();
            assertThat(source.get(0).shouldSealEmissions(run, process, List.of(), List.of(), Map.of())).isFalse();
            assertThat(manager.getExtensions(DurableOutboxSink.EXT_CODE, DurableOutboxSink.class)).hasSize(1);
        }
        try (var host = new DurableAgentHost(store(), evidence, digest -> Optional.empty(), destination,
                java.time.Clock.systemUTC(), builder -> builder.worker(disabledWorker()), DurableAgentPublication.NONE)) {
            assertThat(host.isRunning()).isFalse();
        }
        assertThat(evidence.closes).hasValue(0);
        assertThat(destination.closes).hasValue(0);
    }

    private static DurableProcessEngineConfig.Builder configuration(ExtensionResources resources) {
        return DurableProcessEngineConfig.builder(store()).extensionResources(resources).worker(disabledWorker());
    }

    private static DurableProcessEngineConfig.Worker disabledWorker() {
        return new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(30), Duration.ofMillis(100),
                Duration.ofSeconds(1), 100, 16, 1, 1, 1);
    }

    private static DurableStore store() {
        return (DurableStore) Proxy.newProxyInstance(DurableStore.class.getClassLoader(),
                new Class<?>[] {DurableStore.class}, (proxy, method, args) -> {
                    if (method.getName().startsWith("supports")) return false;
                    throw new AssertionError("Assembly must not touch the Process store: " + method.getName());
                });
    }

    private static final class BorrowedDestination implements DurableAgentEventDestination, AutoCloseable {
        final AtomicInteger closes = new AtomicInteger();
        @Override public void deliver(DurableOutboxSink.OutboundEvent event) { throw new AssertionError("No worker"); }
        @Override public void close() { closes.incrementAndGet(); }
    }

    private static final class BorrowedEvidence implements DurableEvidenceStore, AutoCloseable {
        final AtomicInteger closes = new AtomicInteger();
        @Override public void put(String digest, byte[] bytes) { throw new AssertionError("No evidence writes"); }
        @Override public byte[] get(String digest) { throw new AssertionError("NONE cannot read evidence"); }
        @Override public Optional<String> receipt(String run, String effect, String operation, String request) {
            throw new AssertionError("No receipt lookup");
        }
        @Override public void confirm(String run, String effect, String operation, String request, String result) {
            throw new AssertionError("No receipt write");
        }
        @Override public void close() { closes.incrementAndGet(); }
    }

    @ExtensionRealization(priority = 9999)
    public static final class ConflictingSink implements DurableOutboxSink {
        static final AtomicInteger constructions = new AtomicInteger();
        public ConflictingSink() { constructions.incrementAndGet(); }
        @Override public void deliver(OutboundEvent event) {
            throw new AssertionError("A conflicting destination must never receive an event");
        }
    }

    @ExtensionRealization(priority = 9999)
    public static final class ConflictingSource implements DurableTurnEmissionSource {
        static final AtomicInteger constructions = new AtomicInteger();
        public ConflictingSource() { constructions.incrementAndGet(); }
        @Override public List<DurableStore.Emission> deriveEmissions(ProcessRunId run, UUID process,
                List<Map<String, Object>> previous, List<Map<String, Object>> next, Map<String, Object> output) {
            throw new AssertionError("A conflicting extractor must never run");
        }
    }
}
