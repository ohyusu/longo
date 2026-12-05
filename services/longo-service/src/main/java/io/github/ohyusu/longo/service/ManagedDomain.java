package io.github.ohyusu.longo.service;

import java.util.Set;
import java.util.Optional;
import io.github.ohyusu.longo.api.session.CommandLookup;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandView;
import io.github.ohyusu.longo.api.session.ReadCut;
import io.github.ohyusu.longo.api.session.ReceiptCoverage;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRuntime;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.util.Objects;
import java.util.function.Consumer;
import javax.sql.DataSource;

/**
 * Explicit registration of one dedicated PostgreSQL execution and encryption domain.
 * The service owns its created application; DataSource, definitions, models and tools are borrowed.
 * @hidden
 */
public final class ManagedDomain {
    /** Read-only access to original CREATE/FORK receipts in this exact assembled authority. @hidden */
    @FunctionalInterface public interface OriginalCreationLookup {
        CommandLookup read(TrustedOwner owner, CommandLookupRef original);
    }

    /** Borrowed original source identity and lookup; no command, scheduler or close handle is exposed. @hidden */
    public record OriginalSessionSource(ScopeContext source, String executionScope, OriginalCreationLookup lookup) {
        public OriginalSessionSource {
            Objects.requireNonNull(source); Objects.requireNonNull(lookup);
            executionScope = WireScalars.opaqueRef(executionScope, "executionScope");
        }
        @Override public String toString() { return "OriginalSessionSource[redacted]"; }
    }

    /** Trusted deployment callback, completed during assembly before any worker may start. @hidden */
    @FunctionalInterface public interface OriginalSessionAssembly {
        void prepare(OriginalSessionSource original) throws Exception;
    }
    private final DomainKey key;
    private final String executionScope;
    private final DataSource database;
    private final byte[] inboxKey;
    private final DurableAgentDeploymentSource deployments;
    private final String applicationArtifactDigest;
    private final PostgresDurableAgentApplication.Settings applicationSettings;
    private final SessionContractSettings sessionSettings;
    private final Consumer<DurableProcessEngineConfig.Builder> configure;
    private final PostgresManagedRuntime managedRuntime;
    private final Set<String> bootstrapReleases;
    private final ManagedChildTargetState childTargetState;
    private final ScopeContext originalSessionSource;
    private final OriginalSessionAssembly originalSessionAssembly;

    private ManagedDomain(DomainKey key, String executionScope, DataSource database, byte[] inboxKey,
            DurableAgentDeploymentSource deployments, String applicationArtifactDigest,
            PostgresDurableAgentApplication.Settings applicationSettings, SessionContractSettings sessionSettings,
            Consumer<DurableProcessEngineConfig.Builder> configure, PostgresManagedRuntime managedRuntime) {
        this(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest, applicationSettings,
                sessionSettings, configure, managedRuntime, Set.of());
    }

    private ManagedDomain(DomainKey key, String executionScope, DataSource database, byte[] inboxKey,
            DurableAgentDeploymentSource deployments, String applicationArtifactDigest,
            PostgresDurableAgentApplication.Settings applicationSettings, SessionContractSettings sessionSettings,
            Consumer<DurableProcessEngineConfig.Builder> configure, PostgresManagedRuntime managedRuntime,
            Set<String> bootstrapReleases) {
        this(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest, applicationSettings,
                sessionSettings, configure, managedRuntime, bootstrapReleases, null);
    }

    private ManagedDomain(DomainKey key, String executionScope, DataSource database, byte[] inboxKey,
            DurableAgentDeploymentSource deployments, String applicationArtifactDigest,
            PostgresDurableAgentApplication.Settings applicationSettings, SessionContractSettings sessionSettings,
            Consumer<DurableProcessEngineConfig.Builder> configure, PostgresManagedRuntime managedRuntime,
            Set<String> bootstrapReleases, ManagedChildTargetState childTargetState) {
        this(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest, applicationSettings,
                sessionSettings, configure, managedRuntime, bootstrapReleases, childTargetState, null, null);
    }

    private ManagedDomain(DomainKey key, String executionScope, DataSource database, byte[] inboxKey,
            DurableAgentDeploymentSource deployments, String applicationArtifactDigest,
            PostgresDurableAgentApplication.Settings applicationSettings, SessionContractSettings sessionSettings,
            Consumer<DurableProcessEngineConfig.Builder> configure, PostgresManagedRuntime managedRuntime,
            Set<String> bootstrapReleases, ManagedChildTargetState childTargetState, ScopeContext originalSessionSource,
            OriginalSessionAssembly originalSessionAssembly) {
        this.key = Objects.requireNonNull(key, "key");
        this.executionScope = WireScalars.opaqueRef(executionScope, "executionScope");
        if (executionScope.length() > 160) {
            throw new IllegalArgumentException("Execution scope exceeds domain bound");
        }
        this.database = Objects.requireNonNull(database, "database");
        Objects.requireNonNull(inboxKey, "inboxKey");
        if (inboxKey.length != 32) {
            throw new IllegalArgumentException("A persistent 32-byte domain key is required");
        }
        this.inboxKey = inboxKey.clone();
        this.deployments = Objects.requireNonNull(deployments, "deployments");
        this.applicationArtifactDigest = EvidenceDigests.require(applicationArtifactDigest);
        this.applicationSettings = Objects.requireNonNull(applicationSettings, "applicationSettings");
        this.sessionSettings = Objects.requireNonNull(sessionSettings, "sessionSettings");
        this.configure = Objects.requireNonNull(configure, "configure");
        this.managedRuntime = managedRuntime;
        this.bootstrapReleases = Set.copyOf(bootstrapReleases);
        this.childTargetState = childTargetState;
        this.originalSessionSource = originalSessionSource;
        this.originalSessionAssembly = originalSessionAssembly;
    }

    /**
     * Registers explicit immutable assembly settings without acquiring work or opening connections.
     * @param key trusted tenant/application mapping
     * @param executionScope existing dedicated application storage scope
     * @param database borrowed dedicated DataSource; never switched by request metadata
     * @param inboxKey persistent domain-specific AES key, copied and never exposed
     * @param deployments exact historical deployment resolver, borrowed
     * @param applicationArtifactDigest host-computed runtime artifact digest
     * @param applicationSettings bounded existing worker/recovery settings
     * @param sessionSettings complete original D2 policy and qualification reference
     * @param configure trusted existing CF engine configuration
     * @return immutable domain assembly registration
     */
    public static ManagedDomain of(DomainKey key, String executionScope, DataSource database, byte[] inboxKey,
            DurableAgentDeploymentSource deployments, String applicationArtifactDigest,
            PostgresDurableAgentApplication.Settings applicationSettings, SessionContractSettings sessionSettings,
            Consumer<DurableProcessEngineConfig.Builder> configure) {
        return new ManagedDomain(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest,
                applicationSettings, sessionSettings, configure, null);
    }

    /**
     * Exact registered execution runtime, requiring a fresh instance for each assembled application. @hidden
     */
    public static ManagedDomain of(DomainKey key, String executionScope, DataSource database, byte[] inboxKey,
            DurableAgentDeploymentSource deployments, String applicationArtifactDigest,
            PostgresDurableAgentApplication.Settings applicationSettings, SessionContractSettings sessionSettings,
            Consumer<DurableProcessEngineConfig.Builder> configure, PostgresManagedRuntime managedRuntime) {
        return new ManagedDomain(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest,
                applicationSettings, sessionSettings, configure,
                Objects.requireNonNull(managedRuntime, "managedRuntime"));
    }

    /**
     * @return registered routing key, without credentials
     */
    public DomainKey key() {
        return key;
    }

    /**
     * @return exact configured execution scope, not an authorization token
     */
    public String executionScope() {
        return executionScope;
    }

    DataSource database() {
        return database;
    }

    String keyDigest() {
        return EvidenceDigests.sha256(inboxKey);
    }

    SessionContractSettings sessionSettings() {
        return sessionSettings;
    }

    /**
     * Enable new-Session policy with an explicit first-install set, not an enumeration inferred from a resolver.
     */
    public ManagedDomain withReleaseAdmissionPolicy(Set<String> initiallyAdmittedReleases) {
        var refs = Set.copyOf(Objects.requireNonNull(initiallyAdmittedReleases, "initiallyAdmittedReleases"));
        if (refs.isEmpty() || refs.size() > 1024 || !refs.contains(sessionSettings.defaultReleaseRef())) {
            throw new IllegalArgumentException("A bounded admitted set including the initial default is required");
        }
        refs.forEach(ref -> WireScalars.digest(ref, "releaseRef"));
        return new ManagedDomain(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest,
                applicationSettings, sessionSettings, configure, managedRuntime, refs, childTargetState,
                originalSessionSource, originalSessionAssembly);
    }

    /**
     * Binds deployment-owned original Child descriptors to the same pre-start application.
     * The launch owns the state's lock; it closes it after workers and application resources.
     * @hidden
     */
    public ManagedDomain withChildTargetState(ManagedChildTargetState state) {
        Objects.requireNonNull(state, "state");
        if (managedRuntime == null || childTargetState != null) {
            throw new IllegalArgumentException("One exact registered Child state is required");
        }
        return new ManagedDomain(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest,
                applicationSettings, sessionSettings, configure, managedRuntime, bootstrapReleases, state,
                originalSessionSource, originalSessionAssembly);
    }

    /**
     * Binds a first-party resource participant to this application's original creation lookup. The
     * callback must finish all required restoration before assembly returns. It receives no write
     * or close authority; the current TrustedOwner READ policy is checked on every later lookup.
     * A callback failure closes the newly assembled application and prevents all service workers
     * from starting. This is trusted deployment code, never selected by request metadata. @hidden
     */
    public ManagedDomain withOriginalSessionAssembly(ScopeContext source, OriginalSessionAssembly assembly) {
        Objects.requireNonNull(source); Objects.requireNonNull(assembly);
        if (originalSessionAssembly != null || managedRuntime == null
                || !key.equals(DomainKey.of(source.tenantId(), source.applicationId()))
                || !sessionSettings.materialProtection().orElseThrow().identity().scopeContext().equals(source))
            throw new IllegalArgumentException("Original Session assembly requires its exact registered source");
        return new ManagedDomain(key, executionScope, database, inboxKey, deployments, applicationArtifactDigest,
                applicationSettings, sessionSettings, configure, managedRuntime, bootstrapReleases, childTargetState,
                source, assembly);
    }

    PostgresDurableAgentApplication assemble(
            io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery progress) {
        Objects.requireNonNull(progress, "progress");
        DurableAgentDeploymentSource observed = binding -> deployments.resolve(binding)
                .map(deployment -> deployment.withDefaultModelProgress(progress));
        var application = new PostgresDurableAgentApplication(database, executionScope, inboxKey.clone(), observed,
                applicationArtifactDigest, applicationSettings, configure, sessionSettings, managedRuntime,
                bootstrapReleases);
        try {
            if (childTargetState != null) childTargetState.publish(managedRuntime.boundChildTargets());
            if (originalSessionAssembly != null) originalSessionAssembly.prepare(new OriginalSessionSource(
                    originalSessionSource, executionScope, (owner, original) -> {
                        Objects.requireNonNull(owner).require(TrustedOwner.Action.READ);
                        Objects.requireNonNull(original);
                        var view = application.sessionAuthority().lookup(owner, original.scope(), original.key().value());
                        if (!view.scope().equals(original.scope()) || !"FULL".equals(view.coverage()) || view.control().isPresent())
                            throw new IllegalStateException("Original creation lookup is not available");
                        view.receipt().ifPresent(receipt -> {
                            if (receipt.kind() != CommandReceipt.Kind.CREATE_SESSION && receipt.kind() != CommandReceipt.Kind.FORK_SESSION)
                                throw new IllegalStateException("Original lookup is not a creation command");
                        });
                        var cut = view.readCut();
                        return CommandLookup.of(view.receipt().isPresent() ? CommandLookup.Status.FOUND : CommandLookup.Status.ABSENT_AT_READ,
                                view.scope(), ReadCut.of(cut.scope(), cut.revision(), cut.viewRef(), cut.observedAt()),
                                ReceiptCoverage.of(view.revision()), view.receipt().map(receipt -> CommandView.of(receipt, Optional.empty())));
                    }));
            return application;
        } catch (Exception | Error failure) {
            try { application.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Original Child target state was not confirmed before start", failure);
        }
    }

    @Override
    public String toString() {
        return "ManagedDomain[redacted]";
    }
}
