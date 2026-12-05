package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import io.github.ohyusu.longo.api.management.ManagementCommandReceipt;
import io.github.ohyusu.longo.api.management.ManagementReceipt;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicy;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicyUpdate;
import io.github.ohyusu.longo.api.management.ReleaseExecutionEligibility;
import io.github.ohyusu.longo.api.management.ReleaseExecutionRevocationReceipt;
import io.github.ohyusu.longo.api.management.ReleaseExecutionRevocationRequest;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentPreparedStart;
import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.jdbc.PostgresConnectionScope;
import io.github.ohyusu.longo.durable.material.ExecutionRequirement;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.durable.runtime.ReleaseExecutionSubject;
import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import com.alibaba.compileflow.durable.api.control.ExecutionHoldPolicy;
import com.alibaba.compileflow.durable.api.control.RunHoldAuthority;
import com.alibaba.compileflow.durable.api.control.RunHoldState;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.spi.store.ExecutionRequirementRef;
import java.sql.Connection;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.crypto.spec.SecretKeySpec;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.management.ReleaseDependencies;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.admission.PostgresDurableAgentInbox;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import javax.sql.DataSource;

/**
 * Official same-PostgreSQL application assembly. One borrowed DataSource backs native execution,
 * evidence, interaction delivery, input acceptance and Session projection. Construction validates
 * installed schema but acquires no work. Deployment resolution and resource authority remain Host
 * responsibilities; all definitions must remain resolvable for retained Runs and submissions.
 * The application-owned DataSource must lend idle auto-commit connections; an active or unreadable
 * transaction state is rejected before domain binding can change the transaction or write data.
 *
 * <p>All facts are retained in this first profile. No automatic GC or execution compatibility layer
 * is implied. The existing desktop/file Session assembly is a separate supported profile.</p>
 */
public final class PostgresDurableAgentApplication implements AutoCloseable {
    private static final int APPLICATION_QUERY_TIMEOUT_SECONDS = 10;

    // Exact objects created by the fresh durable migration; Session objects are enabled separately.
    private static final String DURABLE_RELATIONS = """
            ('cfa_durable_admission', 'r'),
            ('cfa_durable_application_domain', 'r'),
            ('cfa_durable_background', 'r'),
            ('cfa_durable_content', 'r'),
            ('cfa_durable_inbox', 'r'),
            ('cfa_durable_receipt', 'r'),
            ('cfa_durable_session_fact', 'r'),
            ('cfa_durable_session_head', 'r'),
            ('cfa_durable_submission', 'r'),
            ('cfa_material_storage_namespace', 'r'),
            ('cfa_model_attempt', 'r'),
            ('cfa_model_logical_result', 'r'),
            ('cfa_model_run_budget', 'r'),
            ('cfa_model_usage_evidence', 'r'),
            ('cfa_durable_background_accepted_sequence_seq', 'S'),
            ('cfa_durable_background_delivery_seq', 'S'),
            ('cfa_durable_submission_queue_sequence_seq', 'S')
            """;
    // Exact additional objects created by the fresh Session contract migration.
    private static final String SESSION_RELATIONS = """
            ('cfa_durable_child_link', 'r'),
            ('cfa_durable_child_work', 'r'),
            ('cfa_durable_command', 'r'),
            ('cfa_durable_context_adoption', 'r'),
            ('cfa_durable_context_work', 'r'),
            ('cfa_durable_fork_source_dependency', 'r'),
            ('cfa_durable_material_root', 'r'),
            ('cfa_durable_memory_claim', 'r'),
            ('cfa_durable_memory_claim_head', 'r'),
            ('cfa_durable_memory_event', 'r'),
            ('cfa_durable_memory_scope', 'r'),
            ('cfa_durable_memory_session', 'r'),
            ('cfa_durable_memory_source', 'r'),
            ('cfa_durable_memory_source_dependency', 'r'),
            ('cfa_durable_parent_scope', 'r'),
            ('cfa_durable_scope_identity', 'r'),
            ('cfa_durable_session_effect_revision', 'r'),
            ('cfa_durable_session_fork', 'r'),
            ('cfa_durable_session_revision_fact', 'r'),
            ('cfa_durable_session_turn_effect', 'r'),
            ('cfa_release_admission_policy_fact', 'r'),
            ('cfa_release_admission_policy_head', 'r'),
            ('cfa_session_effect_item', 'r'),
            ('cfa_session_effect_material', 'r'),
            ('cfa_session_output_item', 'r'),
            ('cfa_session_output_snapshot', 'r'),
            ('cfa_session_public_material', 'r'),
            ('cfa_session_view_page', 'r'),
            ('cfa_session_view_snapshot', 'r'),
            ('cfa_durable_submission_discovery_sequence_seq', 'S')
            """;

    /**
     * Bounded local reconstruction, queue admission and recovery scheduling settings.
     *
     * @param maximumHistoryMessages maximum prior messages reconstructed for one input, from 0 through 65,536
     * @param maximumQueuedInputs maximum accepted pending inputs per Session, from 1 through 1,024
     * @param batchSize maximum items selected per recovery traversal page, from 1 through 256
     * @param pollInterval delay between recovery sweeps, from 10 milliseconds through one minute
     */
    public record Settings(int maximumHistoryMessages, int maximumQueuedInputs, int batchSize, Duration pollInterval) {
        /**
         * Validates the reconstruction, admission and scheduling bounds.
         *
         * @param maximumHistoryMessages maximum prior messages reconstructed for one input
         * @param maximumQueuedInputs maximum accepted pending inputs per Session
         * @param batchSize maximum items selected per recovery traversal page
         * @param pollInterval delay between recovery sweeps
         * @throws IllegalArgumentException if a value lies outside the declared bounds
         * @throws NullPointerException if the poll interval is null
         */
        public Settings {
            if (maximumHistoryMessages < 0 || maximumHistoryMessages > 65_536 || maximumQueuedInputs < 1
                    || maximumQueuedInputs > 1024 || batchSize < 1 || batchSize > 256
                    || Objects.requireNonNull(pollInterval, "pollInterval").compareTo(Duration.ofMillis(10)) < 0
                    || pollInterval.compareTo(Duration.ofMinutes(1)) > 0) {
                throw new IllegalArgumentException("Application settings are outside bounded limits");
            }
        }

        /**
         * @return limits of 4,096 history messages, 64 queued inputs and 64 items per page,
         *         with a 250-millisecond recovery delay
         */
        public static Settings defaults() {
            return new Settings(4096, 64, 64, Duration.ofMillis(250));
        }
    }

    private final DurableAgentHost host;
    private final PostgresDurableAdmission admission;
    private final PostgresDurableAgentProtocol protocol;
    private final PostgresDurableSubmissionQueue queue;
    private final PostgresDurableAgentHistory history;
    private final PostgresDurableAgentBackground background;
    private final DurableAgentDeploymentSource definitions;
    private final PostgresDurableAgentInbox inbox;
    private final Settings settings;
    private final PostgresSessionAuthority sessionAuthority;
    private final DataSource transactionSourceIdentity;
    private final SessionContractSettings sessionSettings;
    private final PostgresExecutionRouting executionRouting;
    private final PostgresReleaseAdmissionPolicies releasePolicies;
    private final boolean releaseAdmissionEnabled;
    private final PostgresManagedRuntime managedRuntime;
    private ScheduledExecutorService worker;
    private volatile boolean closed;
    private volatile RuntimeException lastDeliveryFailure;
    private final AtomicBoolean recovering = new AtomicBoolean();
    private ProcessRunId projectionCursor;
    private Instant projectionCycleStartedAt;
    private long submissionCursor;
    private long submissionCycleEnd;

    /**
     * Constructs a stopped application with default limits and no Session authority.
     * The borrowed database must already contain the required native and Longo schemas.
     *
     * @param database application-owned DataSource for the dedicated execution database
     * @param trustedScope authenticated application scope bound to this database
     * @param inboxKey persistent 32-byte AES key for retained Inbox events; copied during construction
     * @param definitions resolver retaining exact deployments needed by existing Runs and submissions
     * @param applicationArtifactDigest lower-case SHA-256 digest of the application archive, without a prefix
     */
    public PostgresDurableAgentApplication(DataSource database, String trustedScope, byte[] inboxKey,
            DurableAgentDeploymentSource definitions, String applicationArtifactDigest) {
        this(database, trustedScope, inboxKey, definitions, applicationArtifactDigest, Settings.defaults(), configuration -> {});
    }

    /**
     * Constructs a stopped application with explicit limits and no Session authority.
     * The borrowed database must already contain the required native and Longo schemas.
     *
     * @param database application-owned DataSource for the dedicated execution database
     * @param trustedScope authenticated application scope bound to this database
     * @param inboxKey persistent 32-byte AES key for retained Inbox events; copied during construction
     * @param definitions resolver retaining exact deployments needed by existing Runs and submissions
     * @param applicationArtifactDigest lower-case SHA-256 digest of the application archive, without a prefix
     * @param settings bounded reconstruction, admission and recovery scheduling settings
     * @param configure native engine customizer applied before assembly-owned routing and emission settings
     */
    public PostgresDurableAgentApplication(DataSource database, String trustedScope, byte[] inboxKey,
            DurableAgentDeploymentSource definitions, String applicationArtifactDigest, Settings settings,
            Consumer<DurableProcessEngineConfig.Builder> configure) {
        this(database, trustedScope, inboxKey, definitions, applicationArtifactDigest, settings, configure, null);
    }

    /**
     * Constructs a stopped application with an optional Session contract.
     * Construction verifies the installed schemas and application domain before workers can start.
     *
     * @param database application-owned DataSource for the dedicated execution database
     * @param trustedScope authenticated application scope bound to this database
     * @param inboxKey persistent 32-byte AES key for retained Inbox events; copied during construction
     * @param definitions resolver retaining exact deployments needed by existing Runs and submissions
     * @param applicationArtifactDigest lower-case SHA-256 digest of the application archive, without a prefix
     * @param settings bounded reconstruction, admission and recovery scheduling settings
     * @param configure native engine customizer applied before assembly-owned routing and emission settings
     * @param sessionSettings Session contract to assemble, or null to expose the scope-bound facade
     */
    public PostgresDurableAgentApplication(DataSource database, String trustedScope, byte[] inboxKey,
            DurableAgentDeploymentSource definitions, String applicationArtifactDigest, Settings settings,
            Consumer<DurableProcessEngineConfig.Builder> configure,
            SessionContractSettings sessionSettings) {
        this(database, trustedScope, inboxKey, definitions, applicationArtifactDigest, settings, configure,
                sessionSettings, null);
    }

    /**
     * First-party strong composition; binds the exact runtime before any worker can start.
     *
     * @param database application-owned DataSource for the dedicated execution database
     * @param trustedScope authenticated application scope bound to this database
     * @param inboxKey persistent 32-byte AES key for retained Inbox events; copied during construction
     * @param definitions resolver retaining exact deployments needed by existing Runs and submissions
     * @param applicationArtifactDigest SHA-256 of the application archive, without a prefix
     * @param settings bounded reconstruction, admission and recovery scheduling settings
     * @param configure native engine customizer applied before assembly-owned routing and emission settings
     * @param sessionSettings Session contract required by registered execution, or null for the scope-bound facade
     * @param managedRuntime exact registered runtime to bind before workers start, or null for unregistered execution
     * @hidden
     */
    public PostgresDurableAgentApplication(DataSource database, String trustedScope, byte[] inboxKey,
            DurableAgentDeploymentSource definitions, String applicationArtifactDigest, Settings settings,
            Consumer<DurableProcessEngineConfig.Builder> configure,
            SessionContractSettings sessionSettings,
            PostgresManagedRuntime managedRuntime) {
        this(database, trustedScope, inboxKey, definitions, applicationArtifactDigest, settings, configure,
                sessionSettings, managedRuntime, Set.of());
    }

    /**
     * Explicit opt-in for online new-Session admission policy; bootstrap values never overwrite stored policy.
     *
     * @param database application-owned DataSource for the dedicated execution database
     * @param trustedScope authenticated application scope bound to this database
     * @param inboxKey persistent 32-byte AES key for retained Inbox events; copied during construction
     * @param definitions resolver retaining exact deployments needed by existing Runs and submissions
     * @param applicationArtifactDigest SHA-256 of the application archive, without a prefix
     * @param settings bounded reconstruction, admission and recovery scheduling settings
     * @param configure native engine customizer applied before assembly-owned routing and emission settings
     * @param sessionSettings Session contract required by registered execution, or null for the scope-bound facade
     * @param managedRuntime exact registered runtime to bind before workers start, or null for unregistered execution
     * @param bootstrapReleases initial admitted Release references; nonempty enables policy management
     *        and must include the configured default, while an existing retained policy remains authoritative
     * @hidden
     */
    public PostgresDurableAgentApplication(DataSource database, String trustedScope, byte[] inboxKey,
            DurableAgentDeploymentSource definitions, String applicationArtifactDigest, Settings settings,
            Consumer<DurableProcessEngineConfig.Builder> configure,
            SessionContractSettings sessionSettings,
            PostgresManagedRuntime managedRuntime, Set<String> bootstrapReleases) {
        this.transactionSourceIdentity = Objects.requireNonNull(database, "database");
        var initialReleases = Set.copyOf(Objects.requireNonNull(bootstrapReleases, "bootstrapReleases"));
        if (initialReleases.size() > 1024
                || !initialReleases.isEmpty()
                && (sessionSettings == null || !initialReleases.contains(sessionSettings.defaultReleaseRef()))) {
            throw new IllegalArgumentException("Explicit bootstrap must include its default Release");
        }
        initialReleases.forEach(ref -> WireScalars.digest(ref, "bootstrapRelease"));
        releaseAdmissionEnabled = !initialReleases.isEmpty();
        this.managedRuntime = managedRuntime;
        if (sessionSettings != null && ManagedProfileCapabilities.reviewedExecution(sessionSettings.profile())
                && (managedRuntime==null || !releaseAdmissionEnabled))
            throw new IllegalArgumentException("Reviewed execution requires its qualified Managed runtime and explicit management domain");
        releasePolicies = sessionSettings == null
                ? null
                : new PostgresReleaseAdmissionPolicies(trustedScope, sessionSettings);
        requireManagedRuntime(sessionSettings, managedRuntime);
        if (contextEnabled(sessionSettings) && (managedRuntime == null || managedRuntime.contextController().isEmpty()))
            throw new IllegalArgumentException("Managed Context requires its explicitly bound controller runtime");
        if (sessionSettings != null && ManagedProfileCapabilities.child(sessionSettings.profile())
                && (managedRuntime == null || managedRuntime.childController().isEmpty()))
            throw new IllegalArgumentException("Managed Child requires its explicitly bound controller runtime");
        this.sessionSettings = sessionSettings;
        DurableAgentDeploymentSource source = Objects.requireNonNull(definitions, "definitions");
        this.definitions = managedRuntime == null ? source : binding -> source.resolve(binding).map(deployment -> {
            validateManagedTools(deployment, managedRuntime);
            return deployment;
        });
        if (managedRuntime != null) {
            Map<String, ExecutionRequirement> required =
                    new LinkedHashMap<>();
            var releases = managedRuntime.releaseRefs();
            if (releases.isEmpty() || releases.size() > 1024) {
                throw new IllegalArgumentException("Bounded registered releases required");
            }
            if (!releases.contains(sessionSettings.defaultReleaseRef())) {
                throw new IllegalArgumentException(
                        "Default Release must belong to this worker's registered execution set");
            }
            for (String release : releases) {
                String binding = requireSessionRelease(release);
                DurableAgentDeployment deployment =
                        this.definitions.resolve(new DurableAgentBindingDigest(binding)).orElseThrow();
                var registration = deployment.executionRegistration().orElseThrow();
                var requirement = managedRuntime.executionRequirement(deployment);
                if (!registration.releaseRef().equals(release)
                        || !requirement.applicationArtifactRef().equals("sha256:" + applicationArtifactDigest)
                        || !Set.of("sha256:" + DurableAgentService.bundledProcessDefinitionDigest(),
                                "sha256:" + DurableAgentService.bundledManagedProcessDefinitionDigest())
                            .contains(requirement.processDefinitionRef())) {
                    throw new IllegalArgumentException(
                            "Registered release must match the actual application archive and native source");
                }
                required.put(binding, requirement);
            }
            executionRouting = PostgresExecutionRouting.registered(required);
        } else {
            executionRouting = PostgresExecutionRouting.untagged();
        }
        this.settings = Objects.requireNonNull(settings, "settings");
        if (Objects.requireNonNull(inboxKey, "inboxKey").length != 32) {
            throw new IllegalArgumentException("A persistent 32-byte AES key is required");
        }
        EvidenceDigests.require(applicationArtifactDigest);
        Objects.requireNonNull(configure, "configure");
        validateSchema(database, sessionSettings != null);
        var store = new PostgresDurableStore(database);
        String contentNamespace = sessionSettings == null ? trustedScope : sessionSettings.storageNamespaceRef();
        var evidence = new PostgresDurableEvidenceStore(database, contentNamespace, APPLICATION_QUERY_TIMEOUT_SECONDS,
                sessionSettings == null ? Optional.empty() : sessionSettings.materialProtection());
        inbox = new PostgresDurableAgentInbox(database, contentNamespace,
                new SecretKeySpec(inboxKey.clone(), "AES"));
        host = new DurableAgentHost(store, evidence, this.definitions, inbox, inbox, Clock.systemUTC(),
                configuration -> {
                    Objects.requireNonNull(configure, "configure").accept(configuration);
                    executionRouting.configureWorker(configuration);
                }, applicationArtifactDigest,
                managedRuntime == null
                ? DurableAgentManagedRuntime.PREVIEW
                : managedRuntime, DurableAgentPublication.ACCEPTED_PREFIX);
        try {
            bindDomain(database, trustedScope,
                    EvidenceDigests.sha256(inboxKey), sessionSettings);
        } catch (RuntimeException | Error failure) {
            try {
                host.close();
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
        admission = PostgresDurableAdmission.bind(host.engine());
        protocol = new PostgresDurableAgentProtocol(trustedScope, admission);
        queue = new PostgresDurableSubmissionQueue(protocol, executionRouting);
        history = new PostgresDurableAgentHistory(protocol);
        background = new PostgresDurableAgentBackground(this, protocol);
        try {
            sessionAuthority = sessionSettings == null
                    ? null
                    : new PostgresSessionAuthority(this, protocol, sessionSettings);
            if (sessionAuthority != null) {
                protocol.attachSessionAuthority(sessionAuthority);
            }
            if (managedRuntime != null) {
                managedRuntime.bind(new PostgresManagedRuntime.Assembly(protocol, sessionAuthority, sessionSettings,
                                evidence, this.definitions), database);
            }
            if (releasePolicies != null) {
                boolean initialized = protocol.transaction(releasePolicies::initialized);
                if (!releaseAdmissionEnabled && initialized) {
                    throw new IllegalArgumentException(
                            "Stored admission policy requires explicit management capability");
                }
                if (releaseAdmissionEnabled) {
                    Map<String,ReleaseExecutionSubject> bootstrapSubjects=new HashMap<>();
                    if (!initialized) {
                        try {
                            initialReleases.forEach(ref -> {
                                requireQualifiedRelease(ref);
                                executionSubjectForAdmission(ref).ifPresent(subject -> bootstrapSubjects.put(ref,subject));
                            });
                        } catch (RuntimeException preparationFailure) {
                            // A concurrent first installation owns its original policy. Local bootstrap
                            // values are no longer candidates once that immutable fact has committed.
                            if (!protocol.transaction(releasePolicies::initialized)) {
                                throw preparationFailure;
                            }
                            protocol.transaction(releasePolicies::current);
                        }
                    }
                    protocol.transaction(c -> releasePolicies.bootstrap(c, sessionSettings.defaultReleaseRef(),
                            initialReleases.stream().sorted().toList(),Map.copyOf(bootstrapSubjects)));
                }
            }
        } catch (RuntimeException | Error failure) {
            try {
                host.close();
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    /**
     * Borrows the original native operator for trusted enterprise operations assembly.
     * This does not create an owner or grant request authorization. The caller must retain
     * the application's original domain and enforce current Run and payload permissions.
     * @return the already assembled Host's operator; no lifecycle or close capability
     */
    public com.alibaba.compileflow.durable.api.DurableOperatorService operator() {
        return host.operator();
    }

    /**
     * Borrows original-result recovery from the same Host used by this application's Sessions.
     * Managed recovery retains the original observation and passes through the original
     * result-selection, publication and adoption checks. It never dispatches a replacement Tool.
     * @return the already assembled Host's recovery capability; the application remains its owner
     */
    public io.github.ohyusu.longo.durable.DurableAgentRecovery recovery() {
        return host.recovery();
    }

    static void validateManagedTools(DurableAgentDeployment deployment, PostgresManagedRuntime runtime) {
        runtime.validateDeployment(deployment);
    }

    DurableAgentDeploymentSource observationDeployments() {
        return definitions;
    }

    PostgresExecutionRouting executionRouting() {
        return executionRouting;
    }

    DataSource transactionSourceIdentity() { return transactionSourceIdentity; }

    /**
     * @return this application's configured Session authority
     * @throws IllegalStateException if the application is closed or no Session contract was configured
     */
    public PostgresSessionAuthority sessionAuthority() {
        requireOpen();
        if (sessionAuthority == null) {
            throw new IllegalStateException("Session contract is not configured");
        }
        return sessionAuthority;
    }

    /**
     * Creates a non-running child target contract view on this application's original transaction and runtime.
     * Host policies, storage, catalogs and capacity owners are retained by identity. @hidden
     */
    public PostgresSessionAuthority childTargetAuthority(EffectiveProfile targetProfile) {
        requireOpen(); Objects.requireNonNull(targetProfile, "targetProfile");
        if (sessionSettings == null || !ManagedProfileCapabilities.child(sessionSettings.profile())
                || !ManagedProfileCapabilities.publication(targetProfile)
                || !ManagedProfileCapabilities.configuration(targetProfile)
                || targetProfile.value().limits().session().maxSessionUpdates() < 1
                || targetProfile.value().limits().session().maxChildGoals() != 0
                || targetProfile.value().limits().memory().isPresent()
                || targetProfile.value().limits().context().isPresent())
            throw new IllegalArgumentException("Child target requires a source-free publication and configuration profile");
        var original = (EffectiveProfile.PgExecution) sessionSettings.profile().value().execution();
        var target = (EffectiveProfile.PgExecution) targetProfile.value().execution();
        if (!original.transactionDomainRef().equals(target.transactionDomainRef())
                || !original.qualificationRef().equals(target.qualificationRef()))
            throw new IllegalArgumentException("Child target must retain the original transaction domain and qualification");
        var selected = new SessionContractSettings(targetProfile, sessionSettings.defaultReleaseRef(),
                sessionSettings.storageNamespaceRef(), sessionSettings.maxParentsPerOwner(), sessionSettings.maxSessionsPerOwner(),
                sessionSettings.maxCreatesPerParent(), sessionSettings.releases(), sessionSettings.controls(), sessionSettings.interactions(),
                sessionSettings.interactionMaterials(), sessionSettings.materialProtection(), sessionSettings.effectDisclosure(), sessionSettings.sessionBindings());
        return new PostgresSessionAuthority(this, protocol, selected, true);
    }

    boolean releaseAdmissionEnabled() {
        return releaseAdmissionEnabled;
    }

    PostgresReleaseAdmissionPolicies releasePolicies() {
        return Objects.requireNonNull(releasePolicies);
    }

    /**
     * Read-only source dependencies and a separately observed local registration, never retirement permission.
     * Static domains may expose this through an explicitly authenticated management adapter.
     *
     * @param releaseRef exact Release digest whose retained source dependencies are inspected
     * @param serviceState supplier of the local service observation, sampled separately after the database query
     * @param currentAuthority live management permission, checked in the source transaction and before disclosure
     * @return source-database dependency facts plus a separately timed local registration observation
     * @hidden
     */
    public ReleaseDependencies releaseDependencies(String releaseRef,
            Supplier<ReleaseDependencies.ServiceState> serviceState,
            BooleanSupplier currentAuthority) {
        requireOpen();
        if (sessionSettings == null) {
            throw new SessionAuthorityException(
                    SessionAuthorityException.Reason.UNSUPPORTED);
        }
        String exact = WireScalars.digest(releaseRef, "releaseRef");
        Objects.requireNonNull(serviceState, "serviceState");
        var source = protocol.transaction(connection -> {
            requireManagementAuthority(currentAuthority);
            return new PostgresReleaseDependencies(protocol.scope(), sessionSettings).read(connection, exact);
        });
        // Read disclosure can recheck after the query without downgrading a committed command result.
        requireManagementAuthority(currentAuthority);
        var state = Objects.requireNonNull(serviceState.get(), "serviceState");
        var observedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var local = new ReleaseDependencies.Local(observedAt, state,
                executionRouting.registered()
                ? ReleaseDependencies.RoutingMode.REGISTERED
                : ReleaseDependencies.RoutingMode.UNTAGGED, executionRouting.registeredRequirementCount(exact),
                ReleaseDependencies.Qualification.NOT_EVALUATED);
        return new ReleaseDependencies(protocol.scope(), exact, source, local,
                ReleaseDependencies.Coverage.SOURCE_DATABASE_ONLY);
    }

    /**
     * Trusted management adapter entry. Authentication and current permission belong to the calling service.
     *
     * @param currentAuthority callback checking current management permission within the policy-read transaction
     * @return the retained policy governing admission of new Sessions
     * @hidden
     */
    public ReleaseAdmissionPolicy releaseAdmissionPolicy(
            BooleanSupplier currentAuthority) {
        requireManagement();
        return protocol.transaction(c -> {
            requireManagementAuthority(currentAuthority);
            return releasePolicies.current(c).policy();
        });
    }

    /**
     * Looks up a retained management command after checking live management authority.
     * Authentication of the actor belongs to the calling management adapter.
     *
     * @param actor authenticated actor whose command identity is inspected
     * @param key exact idempotency key of the original management command
     * @param currentAuthority callback checking the caller's current management permission
     * @return the original command receipt when present, or empty when no matching command is retained
     */
    public Optional<ManagementCommandReceipt> managementCommand(
            CommandIntentInput.IntentActor actor, String key,
            BooleanSupplier currentAuthority) {
        requireManagement();
        return protocol.transaction(c -> {
            requireManagementAuthority(currentAuthority);
            return releasePolicies.lookup(c, actor, key);
        });
    }

    /**
     * Replaces new-Session admission policy through its retained command identity.
     * Exact retries return the original receipt; candidate releases are qualified before a new update is committed.
     *
     * @param actor authenticated actor submitting the management command
     * @param key idempotency key reused only with the same actor and update
     * @param update desired policy and its expected prior revision
     * @param currentAuthority callback checking current permission at each authoritative transaction
     * @return the retained receipt for this command, including an exact concurrent or earlier replay
     */
    public ManagementCommandReceipt replaceReleaseAdmissionPolicy(
            CommandIntentInput.IntentActor actor, String key,
            ReleaseAdmissionPolicyUpdate update,
            BooleanSupplier currentAuthority) {
        requireManagement();
        var original = protocol.transaction(c -> {
            requireManagementAuthority(currentAuthority);
            return releasePolicies.replay(c, actor, key, update);
        });
        if (original.isPresent()) {
            return original.orElseThrow();
        }
        final Map<String,ReleaseExecutionSubject> subjects = new HashMap<>();
        try {
            update.admittedReleaseRefs().forEach(ref -> {
                requireQualifiedRelease(ref);
                executionSubjectForAdmission(ref).ifPresent(subject -> subjects.put(ref,subject));
            });
        } catch (RuntimeException preparationFailure) {
            var winner = protocol.transaction(c -> {
                requireManagementAuthority(currentAuthority);
                return releasePolicies.replay(c, actor, key, update);
            });
            if (winner.isPresent()) {
                return winner.orElseThrow();
            }
            throw preparationFailure;
        }
        return protocol.transaction(c -> {
            requireManagementAuthority(currentAuthority);
            return releasePolicies.replace(c, actor, key, update,Map.copyOf(subjects));
        });
    }

    Optional<ReleaseExecutionSubject> executionSubjectForAdmission(String releaseRef) {
        return managedRuntime!=null && managedRuntime.executionEligibilityEnabled()
                ? Optional.of(managedRuntime.executionSubject(releaseRef)) : Optional.empty();
    }

    /** Original management command union; no current qualification replaces historical evidence. */
    public Optional<ManagementReceipt> managementReceipt(
            CommandIntentInput.IntentActor actor, String key,
            BooleanSupplier currentAuthority) {
        requireManagement();
        return protocol.transaction(c->{requireManagementAuthority(currentAuthority);return releasePolicies.lookupReceipt(c,actor,key);});
    }

    /** Current revocation observation; NOT_REVOKED is not an execution grant. */
    public ReleaseExecutionEligibility releaseExecutionEligibility(
            String releaseRef,BooleanSupplier currentAuthority) {
        requireManagement();
        if (managedRuntime==null || !managedRuntime.executionEligibilityEnabled())
            throw new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);
        return protocol.transaction(c->{requireManagementAuthority(currentAuthority);return releasePolicies.eligibility(c,releaseRef);});
    }

    /** Permanently revokes new adoption under the same original management key authority. */
    public ReleaseExecutionRevocationReceipt revokeReleaseExecution(
            CommandIntentInput.IntentActor actor,String key,
            ReleaseExecutionRevocationRequest request,
            BooleanSupplier currentAuthority) {
        requireManagement();
        var prior=protocol.transaction(c->{requireManagementAuthority(currentAuthority);return releasePolicies.replayRevocation(c,actor,key,request);});
        if(prior.isPresent())return prior.orElseThrow();
        ReleaseExecutionSubject subject;
        try {
            if(managedRuntime==null || !managedRuntime.executionEligibilityEnabled())
                throw new SessionAuthorityException(
                    SessionAuthorityException.Reason.UNSUPPORTED);
            subject=managedRuntime.executionSubject(request.releaseRef());
        }catch(RuntimeException failure) {
            var winner=protocol.transaction(c->{requireManagementAuthority(currentAuthority);return releasePolicies.replayRevocation(c,actor,key,request);});
            if(winner.isPresent())return winner.orElseThrow();throw failure;
        }
        return protocol.transaction(c->{requireManagementAuthority(currentAuthority);return releasePolicies.revoke(c,actor,key,request,subject);});
    }

    private void requireManagement() {
        requireOpen();
        if (!releaseAdmissionEnabled) {
            throw new SessionAuthorityException(
                    SessionAuthorityException.Reason.UNSUPPORTED);
        }
    }

    private static void requireManagementAuthority(BooleanSupplier currentAuthority) {
        if (!Objects.requireNonNull(currentAuthority, "currentAuthority").getAsBoolean()) {
            throw new SessionAuthorityException(
                    SessionAuthorityException.Reason.UNAUTHORIZED);
        }
    }

    private void requireQualifiedRelease(String releaseRef) {
        try {
            requireSessionRelease(releaseRef);
            if (managedRuntime != null) {
                managedRuntime.requireCurrentPublication(releaseRef);
            }
        } catch (RuntimeException unavailable) {
            throw new SessionAuthorityException(
                    SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
        }
    }

    String requireSessionRelease(String releaseRef) {
        WireScalars.digest(releaseRef, "releaseRef");
        var binding = sessionSettings
            .releases()
            .resolve(releaseRef)
            .orElseThrow(() -> new SessionAuthorityException(
                    SessionAuthorityException.Reason.RELEASE_UNAVAILABLE));
        String digest = binding.value();
        var definition = definitions
            .resolve(binding)
            .orElseThrow(() -> new SessionAuthorityException(
                    SessionAuthorityException.Reason.RELEASE_UNAVAILABLE));
        if (!DurableAgentBindingIdentity.create(definition).digest().equals(digest) || definition
                    .session()
                    .isPresent()) {
            throw new SessionAuthorityException(
                    SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
        }
        for (var model : definition.models()) {
            if (model.effectiveResponseWindow().isEmpty()) {
                throw new SessionAuthorityException(
                        SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
            }
        }
        return digest;
    }

    /** Reads the original native result and every evidence block in the caller's transaction. */
    DurableAgentResult sessionResult(Connection connection, ProcessRunId runId) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("Session result requires the caller's active transaction");
        }
        SessionContractSettings contract = Objects.requireNonNull(sessionSettings, "sessionSettings");
        EvidenceDocuments documents = new EvidenceDocuments(new DurableEvidenceStore() {
            @Override
            public byte[] get(String digest) {
                try {
                    return PostgresMaterialStorage.read(connection, contract.storageNamespaceRef(),
                            contract.materialProtection(), digest, PostgresMaterialStorage.RUNTIME_SCHEMA);
                } catch (SQLException failure) {
                    throw new IllegalStateException("Original result evidence is unavailable", failure);
                }
            }

            @Override
            public void put(String digest, byte[] content) {
                throw new UnsupportedOperationException("Result evidence is read-only");
            }

            @Override
            public Optional<String> receipt(String run, String effect, String operation, String request) {
                throw new UnsupportedOperationException("Result evidence is read-only");
            }

            @Override
            public void confirm(String run, String effect, String operation, String request, String result) {
                throw new UnsupportedOperationException("Result evidence is read-only");
            }
        });
        return DurableAgentService.readResult(RunId.of(runId.value()), admission.result(connection, runId), documents);
    }

    /** Single-statement original native observation; never opens a nested source connection. */
    ProcessRun sessionRun(Connection connection, ProcessRunId runId) throws SQLException {
        return admission.store().findRun(connection, runId)
                .orElseThrow(() -> new SessionAuthorityException(SessionAuthorityException.Reason.NOT_FOUND));
    }

    void requireHoldSupport() {
        if (!admission.store().supportsExecutionHolds()) throw new IllegalStateException("Native Run hold authority is unavailable");
    }
    RunHoldAuthority sessionHolds() {
        return host.engine().executionHolds(protocol.scope());
    }
    RunHoldState sessionHoldState(Connection c,
            ProcessRunId run) throws SQLException {
        return admission.store().executionHoldState(c,protocol.scope(),run);
    }

    ProcessRun cancelSessionRun(
            ProcessRunId runId) {
        return host.agents().cancel(RunId.of(runId.value())).process();
    }

    /**
     * Host authenticates the scope at construction and supplies live authorization at every call.
     *
     * @param access current action authorization supplied by the authenticated Host
     * @return facade bound to this application's scope and the supplied authorization
     * @throws IllegalStateException if the configured Session authority owns the public interaction contract
     */
    public ScopedDurableAgentService scoped(Predicate<ScopedDurableAgentService.Action> access) {
        if (sessionAuthority != null) {
            throw new IllegalStateException("Use the configured Session authority");
        }
        return new ScopedDurableAgentService(protocol, host.agents(), access, this);
    }

    /**
     * Trusted Host interaction destination; expose only through authenticated product adapters.
     *
     * @return this application's encrypted Inbox
     */
    public PostgresDurableAgentInbox inbox() {
        return inbox;
    }

    /**
     * @return the transaction protocol bound to this application's authenticated execution scope
     */
    public PostgresDurableAgentProtocol protocol() {
        return protocol;
    }

    /**
     * @return the retained input queue; queue acceptance is separate from Run admission and completion
     */
    public PostgresDurableSubmissionQueue submissions() {
        return queue;
    }

    /**
     * @return the reader of committed Session history at fixed snapshot horizons
     */
    public PostgresDurableAgentHistory history() {
        return history;
    }

    /**
     * @return the background task acceptance and delivery component for this application
     */
    public PostgresDurableAgentBackground background() {
        return background;
    }

    /**
     * Returns the last locally observed recovery or delivery failure.
     * A recovery sweep without a reported failure clears this diagnostic; it is not a Run outcome.
     *
     * @return the retained local failure, or empty when none is currently recorded
     */
    public Optional<RuntimeException> lastDeliveryFailure() {
        return Optional.ofNullable(lastDeliveryFailure);
    }

    /**
     * Busy reject with one atomic Run/input admission; retries resolve before definition lookup.
     *
     * @param command exact request identity and intent authorized by the calling Host
     * @return the original or newly committed admission receipt, independently of execution completion
     */
    public DurableAgentReceipt submit(DurableAgentCommand command) {
        requireOpen();
        Objects.requireNonNull(command, "command");
        byte[] intent = command.encode();
        var prior = protocol.lookup(command.requestId(), intent);
        if (prior.isPresent()) {
            return prior.orElseThrow();
        }
        try {
            long head = command.sessionId() == null ? 0 : protocol.readySessionHead(command.sessionId());
            long horizon = command.historyHead() == null ? head : command.historyHead();
            var target = command.sessionId() == null
                    ? Optional.<PostgresDurableAgentProtocol.SessionTarget>empty()
                    : Optional.of(new PostgresDurableAgentProtocol.SessionTarget(command.sessionId(), head));
            return protocol.submit(command.requestId(), intent, target, () -> prepare(command, horizon));
        } catch (SecurityException denied) {
            throw denied;
        } catch (RuntimeException candidateFailure) {
            // A concurrent original command may have committed after our empty lookup.
            // Its retained intent wins over this attempt's later head or preparation failure.
            try {
                var winner = protocol.lookup(command.requestId(), intent);
                if (winner.isPresent()) {
                    return winner.orElseThrow();
                }
            } catch (RuntimeException resolutionFailure) {
                // Failed readback cannot erase an already unknown commit; retained conflicting intent still wins.
                if (candidateFailure instanceof DurableAgentProtocolException unknown
                        && unknown.failure() == DurableAgentProtocolException.Failure.OUTCOME_UNKNOWN
                        && !(resolutionFailure instanceof DurableAgentProtocolException conflict
                        && conflict.failure() == DurableAgentProtocolException.Failure.INTENT_CONFLICT)) {
                    if (resolutionFailure != candidateFailure) {
                        candidateFailure.addSuppressed(resolutionFailure);
                    }
                    throw candidateFailure;
                }
                // An unreadable winner is uncertain, not a definitive Busy/head rejection.
                if (resolutionFailure != candidateFailure) {
                    resolutionFailure.addSuppressed(candidateFailure);
                }
                throw resolutionFailure;
            }
            throw candidateFailure;
        }
    }

    /**
     * Accepts input without creating a Run or changing the current canonical Session prefix.
     *
     * @param command exact request identity and intent for a Session, authorized by the calling Host
     * @param expiresAt absolute queue-expiry deadline, or null when no queue deadline is supplied
     * @return the retained submission and its current queue disposition
     */
    public DurableAgentSubmission enqueue(DurableAgentCommand command, Instant expiresAt) {
        requireOpen();
        if (Objects.requireNonNull(command, "command").sessionId() == null) {
            throw new IllegalArgumentException("Queued input requires a Session");
        }
        var retained = new DurableAgentSubmission.Request(command.requestId(), command.encode(), command.sessionId(),
                command.historyHead(), command.definitionDigest(), command.encode(), expiresAt, command.deadline());
        if (queue.lookup(command.requestId()).isEmpty()) {
            validateDeadline(command);
        }
        return queue.accept(retained, settings.maximumQueuedInputs());
    }

    PostgresDurableAgentProtocol.PreparedAdmission prepare(DurableAgentCommand command, long horizon) {
        // Direct admission has no queued submission; freeze its database-clock budget origin here.
        return prepare(command, horizon, validateDeadline(command));
    }

    private PostgresDurableAgentProtocol.PreparedAdmission prepare(DurableAgentCommand command, long horizon,
            Instant acceptedAt) {
        DurableAgentDeployment definition = definitions
            .resolve(new DurableAgentBindingDigest(command.definitionDigest()))
            .orElseThrow(() -> new IllegalStateException("Pinned Agent definition is temporarily unavailable"));
        if (!DurableAgentBindingIdentity.create(definition).digest().equals(command.definitionDigest())
                || definition.session().isPresent()) {
            throw new IllegalArgumentException(
                    "PG application requires an exact definition without another Session writer");
        }
        var runId = RunId.of(UUID.randomUUID().toString());
        Instant origin = sessionAuthority == null && command.deadline() != null
                ? command.deadline().minus(command.request().limits().maxDuration())
                : acceptedAt;
        int priorCount = 0;
        DurableAgentPreparedStart prepared;
        io.github.ohyusu.longo.durable.DurableAgentManagedPreparedStart managed = null;
        if (command.sessionId() == null) {
            prepared = host.agents().prepare(runId, definition, command.request(), origin);
        } else {
            var originalProfile = sessionAuthority == null ? null
                    : sessionAuthority.profileForSubmission(command.requestId());
            boolean childEnabled = originalProfile != null && ManagedProfileCapabilities.child(originalProfile);
            boolean originalContextEnabled = originalProfile != null && ManagedProfileCapabilities.context(originalProfile);
            var summaryInput = originalContextEnabled
                    ? sessionAuthority.summaryInputForSubmission(command.requestId())
                    : Optional.<List<io.github.ohyusu.longo.api.message.AgentMessage>>empty();
            int messageBudget =
                    Math.max(0, command.request().limits().maxInputMessages() - command.request().messages().size() - 1);
            int maximumSourceMessages = Math.min(settings.maximumHistoryMessages(),
                    Math.max(0, io.github.ohyusu.longo.harness.step.HarnessStepContext
                            .ABSOLUTE_MAX_CONVERSATION_MESSAGES - command.request().messages().size() - 1));
            var snapshot = history.forInput(command.sessionId(), horizon, maximumSourceMessages,
                    messageBudget, summaryInput);
            priorCount = snapshot.messages().size();
            if (childEnabled || originalContextEnabled) {
                Instant controllerDeadline = origin.plus(command.request().limits().maxDuration());
                if (command.deadline() != null && command.deadline().isBefore(controllerDeadline))
                    controllerDeadline = command.deadline();
                managed = host.agents().prepareSessionManaged(runId, definition, command.request(), origin,
                        command.deadline(), snapshot, controllerDeadline, originalContextEnabled, childEnabled);
                prepared = managed.foreground();
            } else {
                prepared = sessionAuthority == null
                        ? host.agents().prepare(runId, definition, command.request(), origin, snapshot)
                        : host.agents().prepareSession(runId, definition, command.request(), origin,
                                command.deadline(), snapshot);
            }
        }
        var nativeStart = managed != null ? host.agents().prepareNative(managed) : host.agents().prepareNative(prepared);
        PostgresDurableAdmission.Prepared nativePrepared;
        var holdPolicy = sessionAuthority == null ? Optional.<ExecutionHoldPolicy>empty()
                : sessionAuthority.executionHoldPolicy(command.requestId());
        if (executionRouting.registered()) {
            var requirement = executionRouting.require(command.definitionDigest());
            if (!requirement.processDefinitionRef().equals("sha256:" + prepared.processDefinitionDigest())
                    || !requirement.applicationArtifactRef().equals("sha256:" + prepared.applicationArtifactDigest())) {
                throw new IllegalStateException("Prepared native source does not match original execution requirement");
            }
            var required = new ExecutionRequirementRef(requirement.digest().substring(7));
            nativePrepared = holdPolicy.isPresent()
                ? admission.prepare(nativeStart.runId(),nativeStart.definition(),nativeStart.input(),Optional.of(required),holdPolicy.orElseThrow())
                : admission.prepare(nativeStart.runId(),nativeStart.definition(),nativeStart.input(),required);
        } else {
            nativePrepared = holdPolicy.isPresent()
                ? admission.prepare(nativeStart.runId(),nativeStart.definition(),nativeStart.input(),Optional.empty(),holdPolicy.orElseThrow())
                : admission.prepare(nativeStart.runId(), nativeStart.definition(), nativeStart.input());
        }
        return new PostgresDurableAgentProtocol.PreparedAdmission(nativePrepared,
                PostgresDurableAgentHistory.inputFact(command.request().messages(), priorCount), Optional.ofNullable(managed));
    }

    /** Assembly must bind the exact authority selected by the explicit capability profile. */
    static void requireManagedRuntime(SessionContractSettings settings, PostgresManagedRuntime runtime) {
        boolean approval = settings != null
                && settings.profile().value().execution().actions().contains(EffectiveProfile.Action.RESPOND);
        boolean workspace = settings != null && ManagedProfileCapabilities.workspaceOperations(settings.profile());
        boolean business = settings != null && ManagedProfileCapabilities.businessOperations(settings.profile());
        boolean matchingApprovalRuntime = business ? runtime instanceof PostgresManagedBusinessRuntime
                : workspace ? runtime instanceof PostgresManagedWorkspaceRuntime
                : runtime instanceof PostgresManagedRefundRuntime;
        if (runtime != null && (settings == null || settings.sessionBindings() != runtime
                || settings.materialProtection().isEmpty())
                || approval && (!matchingApprovalRuntime || settings.interactionMaterials() != runtime
                || settings.effectDisclosure() != runtime)
                || !approval && (runtime instanceof PostgresManagedRefundRuntime
                || runtime instanceof PostgresManagedWorkspaceRuntime || runtime instanceof PostgresManagedBusinessRuntime)) {
            throw new IllegalArgumentException(
                    "Registered execution requires its binding and protected store; approval requires the exact profile runtime");
        }
    }

    private static boolean contextEnabled(SessionContractSettings settings) {
        return settings != null
                && ManagedProfileCapabilities.context(settings.profile());
    }

    void completeContextWake(ProcessRunId run,
            WaitToken token,
            DurableContextControllerAuthority.Wake wake) {
        host.engine().completeWait(run, token, wake.processVariables());
    }

    void completeChildWake(ProcessRunId run, WaitToken token,
            io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.Wake wake) {
        host.engine().completeWait(run, token, wake.processVariables());
    }

    void completeChildCollect(ProcessRunId run, WaitToken token,
            io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.CollectWake wake) {
        host.engine().completeWait(run, token, wake.processVariables());
    }

    private Instant validateDeadline(DurableAgentCommand command) {
        Instant now = protocol.transaction(connection -> {
            try (var query = connection.createStatement();
                    var rows = query.executeQuery("SELECT clock_timestamp()")) {
                rows.next();
                return rows.getTimestamp(1).toInstant();
            }
        });
        if (command.deadline() != null
                && (!command.deadline().isAfter(now)
                || sessionAuthority == null
                && command.deadline().isAfter(now.plus(command.request().limits().maxDuration())))) {
            throw new IllegalArgumentException("Deadline must be future and within the invocation duration budget");
        }
        return now;
    }

    void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Application is closed");
        }
    }

    /**
     * One bounded recovery sweep. In-memory traversal cursors rotate past temporarily unavailable
     * definitions and corrupt projections; they are disposable hints, never durable work ownership.
     */
    public void recoverOnce() {
        requireOpen();
        if (!recovering.compareAndSet(false, true)) {
            return;
        }
        try {
            RuntimeException failure = null;
            try {
                if (projectionCycleStartedAt == null) {
                    projectionCycleStartedAt = protocol.beginProjectionCycle();
                }
                var projections = protocol.pendingProjectionInCycle(projectionCursor, projectionCycleStartedAt,
                        settings.batchSize(), executionRouting);
                if (projections.isEmpty()) {
                    projectionCursor = null;
                    projectionCycleStartedAt = protocol.beginProjectionCycle();
                    projections = protocol.pendingProjectionInCycle(null, projectionCycleStartedAt, settings.batchSize(),
                            executionRouting);
                }
                for (var runId : projections) {
                    projectionCursor = runId;
                    try {
                        protocol.project(runId, settings.batchSize());
                    } catch (RuntimeException problem) {
                        failure = problem;
                    }
                }
            } catch (RuntimeException problem) {
                failure = problem;
            }
            try {
                if (submissionCycleEnd == 0) {
                    submissionCycleEnd = queue.beginPendingCycle();
                }
                var sessions = queue.pendingSessionsInCycle(submissionCursor, submissionCycleEnd, settings.batchSize());
                if (sessions.isEmpty()) {
                    submissionCursor = 0;
                    submissionCycleEnd = queue.beginPendingCycle();
                    sessions = queue.pendingSessionsInCycle(0, submissionCycleEnd, settings.batchSize());
                }
                for (var session : sessions) {
                    submissionCursor = session.firstSequence();
                    try {
                        var next = queue.candidate(session.sessionId());
                        if (next.isEmpty()) {
                            continue;
                        }
                        var candidate = next.orElseThrow();
                        DurableAgentCommand command;
                        try {
                            command = retainedCommand(candidate.submission().request());
                        } catch (RuntimeException invalid) {
                            // This block performs only pure decoding. External definition providers,
                            // storage, history reconstruction and preparation are deliberately outside it.
                            queue.reject(candidate.submission().request().requestId(),
                                    candidate.submission().request().canonicalIntent(), "INVALID_RETAINED_COMMAND");
                            failure = invalid;
                            continue;
                        }
                        // PostgreSQL adjudicates expiration. Preparation crossing the deadline may fail,
                        // but it must not permanently misclassify a valid input as malformed.
                        try {
                            validateDeadline(command);
                            queue.promote(candidate,
                                    prepare(command, candidate.historyHead(), candidate.submission().acceptedAt()));
                        } catch (PostgresDurableAgentHistory.InvalidHistoryHeadException invalid) {
                            if (command.historyHead() == null) {
                                // A corrupt latest head is a storage fault, not a bad caller-selected horizon.
                                throw invalid;
                            }
                            rejectPrepared(candidate, "INVALID_HISTORY_HEAD");
                            failure = invalid;
                        } catch (PostgresDurableAgentHistory.SummarySourceUnavailableException unavailable) {
                            rejectPrepared(candidate, "SUMMARY_SOURCE_UNAVAILABLE");
                            failure = unavailable;
                        }
                    } catch (DurableAgentProtocolException race) {
                        if (race.failure() != DurableAgentProtocolException.Failure.HEAD_CONFLICT
                                && race.failure() != DurableAgentProtocolException.Failure.SESSION_BUSY
                                && race.failure() != DurableAgentProtocolException.Failure.QUEUE_PENDING) {
                            failure = race;
                        }
                    } catch (RuntimeException problem) {
                        failure = problem;
                    }
                }
            } catch (RuntimeException problem) {
                failure = problem;
            }
            try {
                if (sessionAuthority != null) {
                    sessionAuthority.deliverControls(settings.batchSize());
                }
            } catch (RuntimeException problem) {
                failure = problem;
            }
            try {
                background.deliver(settings.batchSize());
            } catch (RuntimeException problem) {
                failure = problem;
            }
            lastDeliveryFailure = failure;
        } finally {
            recovering.set(false);
        }
    }

    private void rejectPrepared(PostgresDurableSubmissionQueue.Candidate candidate, String reason) {
        if (sessionAuthority == null) {
            queue.reject(candidate.submission().request().requestId(),
                    candidate.submission().request().canonicalIntent(), reason);
        } else {
            sessionAuthority.rejectPrepared(candidate, reason);
        }
    }

    private static DurableAgentCommand retainedCommand(DurableAgentSubmission.Request accepted) {
        var command = DurableAgentCommand.decode(accepted.payload());
        if (!Arrays.equals(command.encode(), accepted.canonicalIntent())
                || !command.requestId().equals(accepted.requestId())
                || !Objects.equals(command.sessionId(), accepted.sessionId())
                || !Objects.equals(command.historyHead(), accepted.fixedHistoryHead())
                || !command.definitionDigest().equals(accepted.definitionId())
                || !Objects.equals(command.deadline(), accepted.executionDeadline())) {
            throw new IllegalArgumentException("Retained queued command identity mismatch");
        }
        return command;
    }

    /**
     * Starts Host workers and periodic recovery sweeps, or returns if already started.
     *
     * @throws IllegalStateException if the application has been closed
     */
    public synchronized void start() {
        if (closed) {
            throw new IllegalStateException("Application is closed");
        }
        if (worker != null) {
            return;
        }
        host.start();
        try {
            worker = Executors.newSingleThreadScheduledExecutor(task -> {
                var thread = new Thread(task, "durable-agent-application-" + protocol.scope());
                thread.setDaemon(true);
                return thread;
            });
            worker.scheduleWithFixedDelay(() -> {
                try {
                    recoverOnce();
                } catch (RuntimeException failure) {
                    lastDeliveryFailure = failure;
                }
            }, 0, settings.pollInterval().toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException failure) {
            try {
                shutdown(false);
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /**
     * Stops this instance's delivery scheduler and Host workers without closing the assembly.
     * Retained work remains available to a subsequent start; the borrowed DataSource stays application-owned.
     */
    public synchronized void stop() {
        shutdown(false);
    }

    /**
     * @return whether the delivery scheduler exists and the Host reports its workers running
     */
    public synchronized boolean isRunning() {
        return worker != null && host.isRunning();
    }

    /**
     * Permanently closes admission and shuts down the original delivery scheduler and Host.
     * The borrowed DataSource remains application-owned. If cleanup fails, a repeated call
     * rechecks those same resources; closed admission alone does not prove their termination.
     */
    @Override
    public synchronized void close() {
        closed = true;
        shutdown(true);
    }

    private void shutdown(boolean closing) {
        if (closing) {
            // A delivery callback may still need the original Host transaction boundary.
            // Do not close that dependency until this same scheduler is confirmed stopped.
            stopDelivery();
            host.close();
            return;
        }
        RuntimeException failure = null;
        try {
            stopDelivery();
        } catch (RuntimeException problem) {
            failure = problem;
        }
        try {
            host.stop();
        } catch (RuntimeException problem) {
            if (failure == null) {
                failure = problem;
            } else {
                failure.addSuppressed(problem);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void stopDelivery() {
        if (worker == null) {
            return;
        }
        worker.shutdownNow();
        try {
            if (!worker.awaitTermination(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Application delivery did not stop within 15 seconds");
            }
            worker = null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Application shutdown interrupted", interrupted);
        }
    }

    DurableAgentService agents() {
        return host.agents();
    }

    private static void bindDomain(DataSource database, String scope, String keyDigest,
            SessionContractSettings sessionSettings) {
        if (Objects.requireNonNull(scope, "trustedScope").isBlank() || scope.length() > 160) {
            throw new IllegalArgumentException("trustedScope must be nonblank and bounded");
        }
        try (var owned = new PostgresConnectionScope(independentConnection(database, "Application domain binding"))) {
            owned.inTransaction(APPLICATION_QUERY_TIMEOUT_SECONDS, connection -> {
                try (var insert = connection.prepareStatement(
                        sessionSettings == null
                        ? "INSERT INTO cfa_durable_application_domain(singleton,scope_id,inbox_key_digest) VALUES "
                        + "(true,?,?) ON CONFLICT DO NOTHING"
                        : "INSERT INTO cfa_durable_application_domain(singleton,scope_id,inbox_key_digest,"
                        + "transaction_domain_ref,schema_contract,deployment_qualification_ref,content_tenant) "
                        + "VALUES(true,?,?,?,'cfa.pg-session/1',?,?) ON CONFLICT DO NOTHING")) {
                    insert.setString(1, scope);
                    insert.setString(2, keyDigest);
                    if (sessionSettings != null) {
                        var pg = (EffectiveProfile.PgExecution) sessionSettings
                            .profile()
                            .value()
                            .execution();
                        insert.setString(3, pg.transactionDomainRef());
                        insert.setString(4, pg.qualificationRef().substring(7));
                        insert.setString(5, sessionSettings.storageNamespaceRef());
                    }
                    insert.executeUpdate();
                }
                try (var query = connection.createStatement();
                        var rows =
                        query.executeQuery(
                                "SELECT scope_id,inbox_key_digest FROM cfa_durable_application_domain WHERE singleton")) {
                    if (!rows.next() || !scope.equals(rows.getString(1)) || !keyDigest.equals(rows.getString(2))) {
                        throw new IllegalArgumentException(
                                "This execution database belongs to another application scope or encryption key");
                    }
                }
                try (var query =
                        connection.prepareStatement("SELECT 1 FROM cfa_durable_admission WHERE scope_id<>? LIMIT 1")) {
                    query.setString(1, scope);
                    try (var rows = query.executeQuery()) {
                        if (rows.next()) {
                            throw new IllegalArgumentException(
                                    "Dedicated execution database contains another evidence scope");
                        }
                    }
                }
                try (var query = connection.createStatement();
                        var rows = query.executeQuery(
                                "SELECT 1 FROM public.cf_durable_run r LEFT JOIN cfa_durable_admission a ON a.run_id=r.run_"
                                + "id WHERE a.run_id IS NULL LIMIT 1")) {
                    if (rows.next()) {
                        throw new IllegalArgumentException("Dedicated application database contains unmanaged native Runs");
                    }
                }
                return null;
            });
        } catch (SQLException failure) {
            throw new IllegalStateException("Application execution domain cannot be verified", failure);
        }
    }

    private static void validateSchema(DataSource database, boolean sessions) {
        try (var connection = independentConnection(database, "Application schema verification");
                var query = connection.createStatement()) {
            query.setQueryTimeout(APPLICATION_QUERY_TIMEOUT_SECONDS);
            try (var schema = query.executeQuery("SELECT current_schema()")) {
                if (!schema.next() || !"public".equals(schema.getString(1))) {
                    throw new IllegalArgumentException("Official PostgreSQL assembly requires the public schema");
                }
            }
            validatePersistence(connection, sessions);
            query
                .executeQuery(
                        "SELECT 1 FROM cfa_durable_admission, cfa_durable_submission, cfa_durable_background, cfa_"
                        + "durable_application_domain LIMIT 0")
                .close();
        } catch (SQLException missing) {
            throw new IllegalStateException("Install the CF PostgreSQL and Longo durable migrations before assembly",
                    missing);
        }
    }

    /** Read-only part of the existing startup gate; no transaction or schema ownership is taken here. */
    static void validatePersistence(Connection connection, boolean sessions) throws SQLException {
        String relations = DURABLE_RELATIONS + (sessions ? ",\n" + SESSION_RELATIONS : "");
        String sql = "WITH required(relation_name, relation_kind) AS (VALUES\n" + relations + """
                )
                SELECT NOT EXISTS (
                  SELECT 1 FROM required expected
                  LEFT JOIN pg_catalog.pg_class actual
                    ON actual.oid=pg_catalog.to_regclass('public.' || expected.relation_name)
                  WHERE actual.oid IS NULL
                     OR actual.relkind::pg_catalog.text<>expected.relation_kind
                     OR actual.relpersistence<>'p'
                     OR pg_catalog.to_regclass(expected.relation_name) IS DISTINCT FROM actual.oid
                     OR EXISTS (
                       SELECT 1 FROM pg_catalog.pg_index link
                       JOIN pg_catalog.pg_class index_relation ON index_relation.oid=link.indexrelid
                       WHERE link.indrelid=actual.oid
                         AND (index_relation.relkind<>'i' OR index_relation.relpersistence<>'p')
                     )
                )
                """;
        try (var query = connection.createStatement()) {
            query.setQueryTimeout(APPLICATION_QUERY_TIMEOUT_SECONDS);
            try (var rows = query.executeQuery(sql)) {
                if (!rows.next() || !rows.getBoolean(1) || rows.next()) {
                    throw new SQLException("Longo durable relations must be permanent and resolve to their original public objects");
                }
            }
        }
    }

    private static Connection independentConnection(DataSource database, String owner) throws SQLException {
        Connection connection = database.getConnection();
        try {
            if (!connection.getAutoCommit()) {
                throw new SQLException(owner + " requires auto-commit connections");
            }
            return connection;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                // Unknown or active borrowed transactions must not be committed by pool reset.
                connection.abort(Runnable::run);
                connection.close();
            } catch (SQLException | RuntimeException | Error cleanup) {
                // An unconfirmed abort leaves this handle quarantined, never returned to the pool.
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }
}
