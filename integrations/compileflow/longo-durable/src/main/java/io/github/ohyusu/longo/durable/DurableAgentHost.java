package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcessActions;
import io.github.ohyusu.longo.durable.context.DurableContextProcessActions;
import io.github.ohyusu.longo.durable.child.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import io.github.ohyusu.longo.durable.admission.DurableAgentInbox;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.extension.DurableAgentEmissionAdapter;
import io.github.ohyusu.longo.durable.extension.DurableAgentOutboxAdapter;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import com.alibaba.compileflow.durable.api.DurableOperatorService;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.common.extension.Extension;
import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.durable.spi.emission.DurableTurnEmissionSource;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink;
import com.alibaba.compileflow.engine.CompileFlowException;
import com.alibaba.compileflow.engine.ErrorCode;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Consumer;

/**
 * Node-local Agent runtime. Stores, deployments and the durable outbox destination are borrowed.
 * Construction does not acquire work; call {@link #start()} after installing the database schema.
 * The engine's claim space must resolve to this Host's evidence and deployment authority.
 * Do not share an unrestricted Process store between independent evidence namespaces.
 * A shared store requires explicit execution-requirement routing that selects only the Host's original Runs.
 */
public final class DurableAgentHost implements AutoCloseable {
    private final DurableProcessEngine engine;
    private final DurableAgentService agents;
    private final DurableOperatorService operator;
    private final DurableAgentRecovery recovery;
    private final DurableAgentInbox inbox;
    private ScheduledExecutorService deadlines;
    private volatile String interactionDeliveryFailure;
    private boolean closeStarted;
    private boolean engineCloseStarted;

    /**
     * Assembles a stopped Host with an explicit publication contract.
     * Resources remain application-owned. The Host checks its fixed publication and destination
     * declarations; the engine owns extension construction, initialization and closure.
     *
     * @param store borrowed authoritative Process store
     * @param evidence borrowed immutable Agent evidence store
     * @param deployments resolver of exact retained capability deployments
     * @param destination borrowed durable event destination
     * @param publication explicit accepted-fact publication contract for this Host
     */
    public DurableAgentHost(DurableStore store, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments,
            DurableAgentEventDestination destination, DurableAgentPublication publication) {
        this(store, evidence, deployments, destination, Clock.systemUTC(), configuration -> {}, publication);
    }

    /**
     * Assembles a stopped Host with an explicit publication contract.
     * Resources remain application-owned. The Host checks its fixed publication and destination
     * declarations; the engine owns extension construction, initialization and closure.
     *
     * @param store borrowed authoritative Process store
     * @param evidence borrowed immutable Agent evidence store
     * @param deployments resolver of exact retained capability deployments
     * @param destination borrowed durable event destination
     * @param clock Agent preparation and deadline clock
     * @param configure native engine settings applied before binding required Agent resources
     * @param publication explicit accepted-fact publication contract for this Host
     */
    public DurableAgentHost(DurableStore store, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments,
            DurableAgentEventDestination destination, Clock clock, Consumer<DurableProcessEngineConfig.Builder> configure,
            DurableAgentPublication publication) {
        this(store, evidence, deployments, destination, destination instanceof DurableAgentInbox value ? value : null,
                clock, configure, Optional.empty(), DurableAgentManagedRuntime.PREVIEW, publication);
    }

    /**
     * Assembles a stopped Host with an explicit publication contract.
     * Resources remain application-owned. The Host checks its fixed publication and destination
     * declarations; the engine owns extension construction, initialization and closure.
     *
     * @param store borrowed authoritative Process store
     * @param evidence borrowed immutable Agent evidence store
     * @param deployments resolver of exact retained capability deployments
     * @param destination borrowed durable event destination
     * @param clock Agent preparation and deadline clock
     * @param configure native engine settings applied before binding required Agent resources
     * @param applicationArtifactDigest SHA-256 of the exact application and runtime deployment
     * @param publication explicit accepted-fact publication contract for this Host
     */
    public DurableAgentHost(DurableStore store, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments,
            DurableAgentEventDestination destination, Clock clock, Consumer<DurableProcessEngineConfig.Builder> configure,
            String applicationArtifactDigest, DurableAgentPublication publication) {
        this(store, evidence, deployments, destination, destination instanceof DurableAgentInbox value ? value : null,
                clock, configure, Optional.of(EvidenceDigests.require(applicationArtifactDigest)),
                DurableAgentManagedRuntime.PREVIEW, publication);
    }

    /**
     * Assembles a stopped Host with an explicit publication contract.
     * Resources remain application-owned. The Host checks its fixed publication and destination
     * declarations; the engine owns extension construction, initialization and closure.
     *
     * @param store borrowed authoritative Process store
     * @param evidence borrowed immutable Agent evidence store
     * @param deployments resolver of exact retained capability deployments
     * @param destination borrowed durable event destination
     * @param interactionMaintenance borrowed Inbox that retires expired interactions
     * @param clock Agent preparation and deadline clock
     * @param configure native engine settings applied before binding required Agent resources
     * @param publication explicit accepted-fact publication contract for this Host
     */
    public DurableAgentHost(DurableStore store, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments,
            DurableAgentEventDestination destination, DurableAgentInbox interactionMaintenance, Clock clock,
            Consumer<DurableProcessEngineConfig.Builder> configure, DurableAgentPublication publication) {
        this(store, evidence, deployments, destination, Objects.requireNonNull(interactionMaintenance), clock, configure,
                Optional.empty(), DurableAgentManagedRuntime.PREVIEW, publication);
    }

    /**
     * Assembles a stopped Host with an explicit publication contract.
     * Resources remain application-owned. The Host checks its fixed publication and destination
     * declarations; the engine owns extension construction, initialization and closure.
     *
     * @param store borrowed authoritative Process store
     * @param evidence borrowed immutable Agent evidence store
     * @param deployments resolver of exact retained capability deployments
     * @param destination borrowed durable event destination
     * @param interactionMaintenance borrowed Inbox that retires expired interactions
     * @param clock Agent preparation and deadline clock
     * @param configure native engine settings applied before binding required Agent resources
     * @param applicationArtifactDigest SHA-256 of the exact application and runtime deployment
     * @param publication explicit accepted-fact publication contract for this Host
     */
    public DurableAgentHost(DurableStore store, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments,
            DurableAgentEventDestination destination, DurableAgentInbox interactionMaintenance, Clock clock,
            Consumer<DurableProcessEngineConfig.Builder> configure, String applicationArtifactDigest,
            DurableAgentPublication publication) {
        this(store, evidence, deployments, destination, Objects.requireNonNull(interactionMaintenance), clock, configure,
                Optional.of(EvidenceDigests.require(applicationArtifactDigest)), DurableAgentManagedRuntime.PREVIEW,
                publication);
    }

    /**
     * Assembles a stopped Host with an explicit publication contract.
     * Resources remain application-owned. The Host checks its fixed publication and destination
     * declarations; the engine owns extension construction, initialization and closure.
     *
     * @param store borrowed authoritative Process store
     * @param evidence borrowed immutable Agent evidence store
     * @param deployments resolver of exact retained capability deployments
     * @param destination borrowed durable event destination
     * @param interactionMaintenance borrowed Inbox that retires expired interactions
     * @param clock Agent preparation and deadline clock
     * @param configure native engine settings applied before binding required Agent resources
     * @param applicationArtifactDigest SHA-256 of the exact application and runtime deployment
     * @param managedRuntime first-party retained materialization, preparation and approval hooks
     * @param publication explicit accepted-fact publication contract for this Host
     */
    public DurableAgentHost(DurableStore store, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments,
            DurableAgentEventDestination destination, DurableAgentInbox interactionMaintenance, Clock clock,
            Consumer<DurableProcessEngineConfig.Builder> configure, String applicationArtifactDigest,
            DurableAgentManagedRuntime managedRuntime, DurableAgentPublication publication) {
        this(store, evidence, deployments, destination, Objects.requireNonNull(interactionMaintenance), clock, configure,
                Optional.of(EvidenceDigests.require(applicationArtifactDigest)), managedRuntime, publication);
    }

    private DurableAgentHost(DurableStore store, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments,
            DurableAgentEventDestination destination, DurableAgentInbox interactionMaintenance, Clock clock,
            Consumer<DurableProcessEngineConfig.Builder> configure, Optional<String> applicationArtifactDigest,
            DurableAgentManagedRuntime managedRuntime, DurableAgentPublication publication) {
        Objects.requireNonNull(destination, "destination");
        inbox = interactionMaintenance;
        DurableAgentProcessActions actions = new DurableAgentProcessActions(deployments, evidence, clock,
                Objects.requireNonNull(managedRuntime, "managedRuntime"));
        var contextActions = managedRuntime.contextController().map(authority ->
                new DurableContextProcessActions(authority, evidence, clock));
        var childActions=managedRuntime.childController().map(authority->new DurableChildProcessActions(authority,evidence,clock));
        var managedActions=new DurableManagedProcessActions(contextActions,childActions);
        DurableProcessEngineConfig.Builder configuration = DurableProcessEngineConfig.builder(store);
        Objects.requireNonNull(configure, "configure").accept(configuration);
        ProcessComponentResolver components = new ProcessComponentResolver() {
                @Override
                public <T> T resolve(String name, Class<T> type) {
                    if (DurableAgentProcessActions.BEAN_NAME.equals(name)) {
                        return type.cast(actions);
                    }
                    if (DurableContextProcessActions.BEAN_NAME.equals(name)
                            && contextActions.isPresent()) {
                        return type.cast(contextActions.orElseThrow());
                    }
                    if(DurableChildProcessActions.BEAN_NAME.equals(name)&&childActions.isPresent())return type.cast(childActions.orElseThrow());
                    if(DurableManagedProcessActions.BEAN_NAME.equals(name))return type.cast(managedActions);
                    return ProcessComponentResolver.disabled().resolve(name, type);
                }
            };
        configuration.extensionResources(ExtensionResources.builder()
                .bind(DurableEvidenceStore.class, evidence)
                .bind(DurableAgentEventDestination.class, destination)
                .bind(DurableAgentPublication.class, Objects.requireNonNull(publication, "publication"))
                .build());
        var configured = configuration.build();
        requireFixedAgentAdapters(configured.getClassLoader());
        engine = DurableProcessEngineFactory.create(configured, components);
        agents = applicationArtifactDigest
            .map(digest -> new DurableAgentService(engine, deployments, evidence, clock, digest))
            .orElseGet(() -> new DurableAgentService(engine, deployments, evidence, clock));
        operator = engine.operator();
        recovery = new DurableAgentRecovery(operator, actions);
    }

    private static void requireFixedAgentAdapters(ClassLoader loader) {
        try {
            Class<?> extensionType = Extension.class;
            boolean emissionFound = false;
            boolean destinationFound = false;
            for (var provider : ServiceLoader.load(extensionType, loader).stream().toList()) {
                Class<?> implementation = provider.type();
                if (DurableTurnEmissionSource.class.isAssignableFrom(implementation)) {
                    if (implementation != DurableAgentEmissionAdapter.class) {
                        throw new CompileFlowException.ConfigurationException(ErrorCode.CF_CONFIG_001,
                                "DurableAgentHost requires its fixed publication source");
                    }
                    emissionFound = true;
                }
                if (DurableOutboxSink.class.isAssignableFrom(implementation)) {
                    if (implementation != DurableAgentOutboxAdapter.class) {
                        throw new CompileFlowException.ConfigurationException(ErrorCode.CF_CONFIG_001,
                                "DurableAgentHost requires its fixed event destination");
                    }
                    destinationFound = true;
                }
            }
            if (!emissionFound) {
                throw new CompileFlowException.ConfigurationException(ErrorCode.CF_CONFIG_001,
                        "DurableAgentHost requires its fixed publication source");
            }
            if (!destinationFound) {
                throw new CompileFlowException.ConfigurationException(ErrorCode.CF_CONFIG_001,
                        "DurableAgentHost requires its fixed event destination");
            }
        } catch (ServiceConfigurationError | LinkageError failure) {
            throw new CompileFlowException.ConfigurationException(ErrorCode.CF_CONFIG_001,
                    "Cannot discover DurableAgentHost fixed adapters", failure);
        }
    }

    /**
     * Borrows the native Process authority for trusted integration assembly.
     * The Host retains ownership; callers must not close this engine separately.
     *
     * @return the Host-owned native Process engine for trusted assembly
     */
    public DurableProcessEngine engine() {
        return engine;
    }

    /**
     * @return the Agent facade bound to this Host's engine, evidence store and deployment resolver
     */
    public DurableAgentService agents() {
        return agents;
    }

    /**
     * Administrative authority; never expose directly to an unauthenticated client.
     *
     * @return the native operator service belonging to this Host's engine
     */
    public DurableOperatorService operator() {
        return operator;
    }

    /**
     * Borrows the trusted Tool-result recovery facade. Authenticate and authorize its callers.
     * @return recovery bound to this Host's original evidence and native operator authority
     */
    public DurableAgentRecovery recovery() {
        return recovery;
    }

    /**
     * Starts local Process execution and configured interaction deadline maintenance.
     * The authoritative store schema must already be installed.
     *
     * @throws IllegalStateException if a previous interaction deadline worker is still stopping
     */
    public synchronized void start() {
        if (closeStarted) {
            throw new IllegalStateException("Host is closing or closed");
        }
        if (deadlines != null && deadlines.isShutdown()) {
            if (!deadlines.isTerminated()) {
                throw new IllegalStateException("Interaction deadline worker is still stopping");
            }
            deadlines = null;
        }
        engine.startWorkers();
        if (inbox != null && deadlines == null) {
            deadlines = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "durable-agent-interaction-deadlines");
                thread.setDaemon(true);
                return thread;
            });
            deadlines.scheduleWithFixedDelay(() -> {
                try {
                    inbox.expireDue(agents);
                    interactionDeliveryFailure = null;
                } catch (RuntimeException failure) {
                    String type = failure.getClass().getName();
                    interactionDeliveryFailure = failure instanceof DurableAgentInbox.ExpiryFailure
                            ? failure.getMessage()
                            : "Interaction deadline delivery failed (" + type.substring(0, Math.min(type.length(), 160))
                            + ')';
                }
            }, 0, 1, TimeUnit.SECONDS);
        }
    }

    /**
     * Stops interaction maintenance and the local Process engine without declaring retained Runs complete.
     *
     * @throws IllegalStateException if the deadline worker does not stop within 15 seconds or shutdown is interrupted
     */
    public synchronized void stop() {
        try {
            stopDeadlines();
        } finally {
            engine.stopWorkers();
        }
    }

    /**
     * @return whether the native Process engine is running, independently of interaction-delivery health
     */
    public boolean isRunning() {
        return engine.workerState() == DurableProcessEngine.WorkerState.RUNNING;
    }

    /**
     * False means persisted deadline delivery needs attention; subsequent polls retry safely.
     *
     * @return whether no deadline-delivery failure is currently recorded; this does not imply the Host is running
     */
    public boolean interactionDeliveryHealthy() {
        return interactionDeliveryFailure == null;
    }

    /**
     * Bounded safe diagnostic; arbitrary Inbox exception messages and causes are never exposed.
     *
     * @return the currently recorded safe diagnostic, or empty when no failure is recorded
     */
    public Optional<String> interactionDeliveryFailure() {
        return Optional.ofNullable(interactionDeliveryFailure);
    }

    /**
     * Permanently stops this Host after its admitted workers finish within the native shutdown bound.
     * The owning service must reject new requests before closing this borrowed runtime. In-flight
     * callbacks retain their original admission transaction access while the workers drain.
     * An unconfirmed stop leaves the same engine and dependencies available for a later close;
     * it neither reopens the Host nor starts a second shutdown wait in this call.
     */
    @Override
    public synchronized void close() {
        closeStarted = true;
        if (!engineCloseStarted) {
            stopDeadlines();
            engine.stopWorkers();
            engineCloseStarted = true;
        }
        engine.close();
    }

    private void stopDeadlines() {
        if (deadlines == null) {
            return;
        }
        deadlines.shutdownNow();
        try {
            if (!deadlines.awaitTermination(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Interaction deadline delivery did not stop within 15 seconds");
            }
            deadlines = null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interaction deadline shutdown interrupted", interrupted);
        }
    }
}
