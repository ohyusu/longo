package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.management.ReleaseExecutionEligibility;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.runtime.ReleaseExecutionSubject;
import io.github.ohyusu.longo.durable.session.MemoryAuthorization;
import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.PreparedSourceContext;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.SelectedCommandReader;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;

/**
 * Exact source-side Managed registration over the existing Session and native CF receipts.
 * The source-only form supports READ_ONLY and does not claim qualified business-write runtime evidence.
 * No additional scheduler, ledger, approval or target authority is created.
 * @hidden
 */
public class PostgresManagedRuntime implements DurableAgentManagedRuntime, SessionBindingResolver {
    private static final JsonMapper JSON = JsonMapper
        .builder()
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();
    private final ManagedExecutionHost host;
    private final PostgresContextRetrievalBindings contextBindings;
    private final PostgresModelAttemptStore managedModels;
    private final MemoryAuthorization memoryAuthorization;
    private final Optional<PostgresContextSummaryBindings> summaryBindings;
    private final ChildSettings childSettings;
    private volatile PostgresChildController childRuntime;
    private volatile List<ChildTargetSnapshot> childTargetSnapshots = List.of();

    /** Immutable bytes from this exact application's completed Child binding. @hidden */
    public record ChildTargetSnapshot(ChildTargetRef ref, byte[] descriptorBytes) {
        public ChildTargetSnapshot {
            Objects.requireNonNull(ref, "ref");
            descriptorBytes = Objects.requireNonNull(descriptorBytes, "descriptorBytes").clone();
            if (descriptorBytes.length == 0 || descriptorBytes.length > 1_048_576
                    || !ref.bindingRef().equals("sha256:" + EvidenceDigests.sha256(descriptorBytes))) {
                throw new IllegalArgumentException("Child target snapshot differs from its exact binding");
            }
        }
        @Override public byte[] descriptorBytes() { return descriptorBytes.clone(); }
        @Override public String toString() { return "ChildTargetSnapshot[redacted]"; }
    }

    /** Returns only the original bound descriptors, without resolving scopes or exposing authority. @hidden */
    public List<ChildTargetSnapshot> boundChildTargets() {
        assembly();
        return childTargetSnapshots;
    }
    private final io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority childDelegate =
            new DeferredChildController(() -> {var value=childRuntime;if(value==null)throw unavailable("Child runtime is not assembled");return value;});
    public record ChildSettings(List<PostgresChildTargetRegistration> targets,
            PostgresSessionChildren.ChildAuthorization authorization,
            Map<DurableAgentBindingDigest,DurableToolBinding> trustedCollect) {
        public ChildSettings {
            targets=List.copyOf(Objects.requireNonNull(targets));Objects.requireNonNull(authorization);
            trustedCollect=Map.copyOf(Objects.requireNonNull(trustedCollect));
            if(targets.isEmpty()||targets.size()>64||trustedCollect.isEmpty()
                    ||targets.stream().map(PostgresChildTargetRegistration::targetId).distinct().count()!=targets.size()
                    ||trustedCollect.values().stream().anyMatch(v->!io.github.ohyusu.longo.durable.child.DurableChildCollectBinding.isCollect(v)))
                throw new IllegalArgumentException("Exact trusted Child targets and first-party collect bindings required");
        }
    }
    private volatile PostgresContextControllerRuntime contextRuntime;
    private final DurableContextControllerAuthority contextDelegate =
            new DeferredContextController(() -> {
                var current = contextRuntime;
                if (current == null) throw unavailable("Context runtime is not assembled");
                return current;
            });
    private volatile Assembly bound;
    private DataSource boundSourceDatabase;

    /**
     * Assembly is frozen by identity before workers start.
     *
     * @param protocol original source transaction and admission protocol
     * @param authority Session command authority sharing that source domain
     * @param settings effective Session contract and material-protection settings
     * @param evidence store of original native input and observation evidence
     * @param deployments source of exact retained execution registrations
     */
    public record Assembly(PostgresDurableAgentProtocol protocol, PostgresSessionAuthority authority,
            SessionContractSettings settings, DurableEvidenceStore evidence, DurableAgentDeploymentSource deployments) {
        /**
         * Requires every original authority, store, and publication component.
         * @param protocol original source transaction and admission protocol
         * @param authority Session command authority sharing that source domain
         * @param settings effective Session contract and material-protection settings
         * @param evidence store of original native input and observation evidence
         * @param deployments source of exact retained execution registrations
         */
        public Assembly {
            Objects.requireNonNull(protocol);
            Objects.requireNonNull(authority);
            Objects.requireNonNull(settings);
            Objects.requireNonNull(evidence);
            Objects.requireNonNull(deployments);
        }
    }

    /**
     * Creates source-side execution verification over trusted original registrations.
     * @param host trusted host that resolves exact publications and Session bindings
     */
    public PostgresManagedRuntime(ManagedExecutionHost host) {
        this(host, null);
    }

    /** Explicit source bindings for the new native Context graph; no execution starts here. @hidden */
    public PostgresManagedRuntime(ManagedExecutionHost host, PostgresContextRetrievalBindings bindings) {
        this(host, bindings, null, null);
    }

    /** Trusted policy data; runtime-owned authority and model resolution are not application callbacks. @hidden */
    public record SummarySettings(
            List<ContextOptions.SummaryPolicy> policies,
            Predicate<PostgresContextSummaryRequest> currentUse,
            Duration candidateLifetime) {
        public SummarySettings {
            policies = List.copyOf(Objects.requireNonNull(policies));
            Objects.requireNonNull(currentUse);
            Objects.requireNonNull(candidateLifetime);
        }
    }

    /** Installs one original accounting domain for both foreground and Summary models. @hidden */
    public PostgresManagedRuntime(ManagedExecutionHost host, PostgresContextRetrievalBindings bindings,
            PostgresModelAttemptStore models,
            SummarySettings summaries) {
        this(host, bindings, models, summaries, null);
    }

    /** Installs explicit current Memory authority on the original runtime; no extra graph is created. @hidden */
    public PostgresManagedRuntime(ManagedExecutionHost host, PostgresContextRetrievalBindings bindings,
            PostgresModelAttemptStore models, SummarySettings summaries, MemoryAuthorization memoryAuthorization) {
        this(host,bindings,models,summaries,memoryAuthorization,null);
    }
    public PostgresManagedRuntime(ManagedExecutionHost host, PostgresContextRetrievalBindings bindings,
            PostgresModelAttemptStore models, SummarySettings summaries, MemoryAuthorization memoryAuthorization,
            ChildSettings children) {
        this.childSettings=children;
        this.host = Objects.requireNonNull(host, "host");
        this.contextBindings = bindings;
        this.memoryAuthorization = memoryAuthorization;
        if ((models == null) != (summaries == null) || summaries != null && bindings == null) {
            throw new IllegalArgumentException("Summary requires its original Context and accounting bindings");
        }
        this.managedModels = models;
        this.summaryBindings = summaries == null ? Optional.empty() : Optional.of(new PostgresContextSummaryBindings(
                summaries.policies(), summaries.currentUse(), summaries.candidateLifetime(),
                new PostgresContextSummaryBindings.ModelAccess() {
                    @Override public void bind(Connection c, DurableAgentFrame frame) throws SQLException {
                        bindOriginalModelRun(c, frame);
                    }
                    @Override public DurableModelBinding resolve(
                            String bindingDigest, DurableStepEvidence step) {
                        return summaryModel(bindingDigest, step);
                    }
                }));
    }

    private void bindOriginalModelRun(Connection c, DurableAgentFrame frame) throws SQLException {
        Assembly a = assembly();
        Origin original = origin(c, a, frame);
        if (!ManagedProfileCapabilities.summaries(
                original.invocation.profile())) {
            throw unavailable("Original Run did not admit managed summaries");
        }
        // origin verified this frame's limits against the original SUBMIT, including Sessions without updates.
        managedModels.bindRun(c, frame.agentRunId(), original.invocation.submitCommandRef().commandId(),
                AgentRunLimitsCodec.decode(frame.runLimits()), frame.deadlineBound());
    }

    private DurableModelBinding summaryModel(
            String bindingDigest, DurableStepEvidence step) {
        var deployment = assembly().deployments().resolve(new DurableAgentBindingDigest(bindingDigest))
                .orElseThrow(() -> unavailable("Original Summary deployment is absent"));
        validateDeployment(deployment);
        step.request(deployment);
        var binding = step.selectedModel(deployment);
        ManagedAccountedModels.requireBinding(binding, managedModels);
        return binding;
    }

    @Override public Optional<io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority> childController() {
        return childSettings==null?Optional.empty():Optional.of(childDelegate);
    }

    @Override public Optional<DurableContextControllerAuthority> contextController() {
        return contextBindings == null ? Optional.empty() : Optional.of(contextDelegate);
    }

    /**
     * Verify a new control-plane admission decision against this trusted Host's current publication contract.
     * @param releaseRef exact registered release whose current availability must be checked
     * @hidden
     */
    public void requireCurrentPublication(String releaseRef) {
        if (!releaseRefs().contains(releaseRef)) {
            throw new IllegalArgumentException("Release is not registered");
        }
        host.requireCurrentPublication(releaseRef);
    }

    /**
     * Trusted immutable supported Releases; never derived from a request.
     * @return a bounded immutable set of exact registered release digests
     * @hidden
     */
    public Set<String> releaseRefs() {
        Set<String> exact = Set.copyOf(host.releaseRefs());
        if (exact.isEmpty() || exact.size() > 1024) {
            throw unavailable("Exact Host Release set is unavailable");
        }
        exact.forEach(ref -> WireScalars.digest(ref, "releaseRef"));
        return exact;
    }

    /**
     * Exact trusted release requirements; performs no database mutation or execution.
     * @param deployment registered deployment whose original release supplies the requirements
     * @return exact executable requirements joined to that deployment
     * @hidden
     */
    public ExecutionRequirement executionRequirement(
            DurableAgentDeployment deployment) {
        ExecutionRegistration registration = deployment.executionRegistration().orElseThrow();
        ReleaseManifest release = Objects.requireNonNull(host.publication(registration.releaseRef()));
        return ExecutionRequirement.create(release, deployment);
    }

    /**
     * Freezes the runtime's original assembly and source database before workers start.
     * Repeated binding must preserve the identity of every component and the DataSource.
     * @param current assembly containing this resolver and protected original material storage
     * @param actualSourceDatabase actual source database whose deployment is verified during initial binding
     */
    public synchronized void bind(Assembly current, DataSource actualSourceDatabase) {
        Objects.requireNonNull(current, "Managed runtime is not assembled");
        Objects.requireNonNull(actualSourceDatabase, "actualSourceDatabase");
        if (current.settings().sessionBindings() != this || current.settings().materialProtection().isEmpty()) {
            throw new IllegalArgumentException(
                    "Registered execution requires its original binding resolver and protected material store");
        }
        if (bound == null) {
            verifyAssembly(current, actualSourceDatabase);
            if (ManagedProfileCapabilities.summaries(
                    current.settings().profile()) != summaryBindings.isPresent()) {
                throw unavailable("Summary capability differs from its trusted runtime assembly");
            }
            if (managedModels != null) {
                managedModels.requireSource(actualSourceDatabase);
                current.protocol().transaction(c -> {
                    try (var query = c.createStatement()) {
                        query.setQueryTimeout(10);
                        query.executeQuery("SELECT run_id FROM cfa_model_run_budget LIMIT 0").close();
                        query.executeQuery("SELECT run_id FROM cfa_model_logical_result LIMIT 0").close();
                    }
                    return null;
                });
            }
            if (ManagedProfileCapabilities.reviewedExecution(current.settings().profile())) {
                if (!host.supportsExecutionEligibility()) throw unavailable("Execution eligibility deployment is not qualified");
                requireExecutionDeployment(current);
                current.protocol().transaction(c -> {
                    try(var query=c.createStatement()) {query.setQueryTimeout(10);query.executeQuery("SELECT fact_revision,execution_revision,management_schema FROM cfa_release_admission_policy_head LIMIT 0").close();query.executeQuery("SELECT adoption_ref FROM cfa_durable_receipt LIMIT 0").close();}
                    return null;
                });
            }
            if (ManagedProfileCapabilities.memory(current.settings().profile()) != (memoryAuthorization != null))
                throw unavailable("Memory capability differs from its trusted runtime assembly");
            if (contextBindings != null)
                contextRuntime = current.authority().installContextOperations(contextBindings, summaryBindings);
            if (memoryAuthorization != null) current.authority().installMemory(memoryAuthorization);
            current.authority().sourceAdoptions().deployments(current.deployments());
            if (ManagedProfileCapabilities.child(current.settings().profile()) != (childSettings != null))
                throw unavailable("Child capability differs from its trusted runtime assembly");
            if(childSettings!=null) {
                var application=current.authority().application();
                var targets=childSettings.targets().stream().map(value->value.resolve(application)).toList();
                var participant=current.authority().installChildren(targets,childSettings.authorization());
                var wakes=current.authority().installChildWakes(participant);
                childRuntime=new PostgresChildController(current.protocol(),participant,current.settings(),this,childSettings.trustedCollect(),wakes);
                childTargetSnapshots=targets.stream().map(value->new ChildTargetSnapshot(value.ref(),value.descriptorBytes())).toList();
            }
            boundSourceDatabase = actualSourceDatabase;
            bound = current;
        } else {
            requireSameAssembly(bound, current);
            if (boundSourceDatabase != actualSourceDatabase) {
                throw unavailable("Managed source DataSource differs from verified assembly");
            }
        }
    }

    /**
     * Checks the source-only assembly before its first binding.
     * The source-only implementation rejects profiles that grant approval-response authority.
     * @param current proposed original assembly
     * @param actualSourceDatabase actual source database supplied for deployment-specific checks
     */
    protected void verifyAssembly(Assembly current, DataSource actualSourceDatabase) {
        if (current.settings().profile().value().execution().actions().contains(EffectiveProfile.Action.RESPOND)) {
            throw new IllegalArgumentException("Source-only execution cannot enable approval or write authority");
        }
    }

    @Override
    public boolean requiresApproval(DurableToolBinding binding) {
        if (Objects.requireNonNull(binding).tool().tool().effectKind() != EffectKind.READ_ONLY) {
            throw new IllegalArgumentException("Source-only execution cannot admit a WRITE tool");
        }
        return false;
    }

    /**
     * Requires a source-only deployment with READ_ONLY tools and no USER_QUESTION binding.
     * @param deployment deployment whose executable tool and question shape is checked
     */
    public void validateDeployment(DurableAgentDeployment deployment) {
        Objects.requireNonNull(deployment);
        if (managedModels != null) {
            for (var model : deployment.models()) {
                ManagedAccountedModels.requireBinding(model, managedModels);
            }
        }
        if (deployment.question().isPresent()
                || deployment
                    .tools()
                    .stream()
                    .anyMatch(tool -> tool.tool().tool().effectKind() != EffectKind.READ_ONLY)) {
            throw new IllegalArgumentException(
                    "Source-only registered execution supports READ_ONLY tools and no USER_QUESTION");
        }
    }

    /**
     * Returns the original assembly after it has been bound.
     * @return the same authority, store, and publication components fixed before worker execution
     * @throws IllegalStateException if the runtime has not been bound
     */
    protected final Assembly assembly() {
        Assembly result = bound;
        if (result == null) {
            throw unavailable("Managed runtime must be bound before workers start");
        }
        return result;
    }

    // The caller owns the original Session transaction; these reads neither borrow nor complete it.
    PreparedOperation preparedOperation(Connection connection, String ref) throws SQLException {
        throw unavailable("Source-only execution cannot resolve prepared operations");
    }

    final CommandTrust commandTrust(Connection connection, String ref) throws SQLException {
        return CommandTrust.read(PostgresSessionMaterials.read(connection, assembly().settings(), ref,
                CommandTrust.SCHEMA), ref);
    }

    private static void requireSameAssembly(Assembly left, Assembly right) {
        if (left.protocol() != right.protocol() || left.authority() != right.authority()
                || left.settings() != right.settings() || left.evidence() != right.evidence()
                || left.deployments() != right.deployments()) {
            throw unavailable("A bound Managed runtime cannot switch authority, store or publication source");
        }
    }

    @Override
    public SessionBindingResolver.Prepared prepare(TrustedOwner owner, String releaseRef, String definitionDigest,
            EffectiveProfile profile) {
        Assembly a = assembly();
        if (ManagedProfileCapabilities.memory(profile) != (memoryAuthorization != null))
            throw unavailable("Requested Memory capability differs from its runtime assembly");
        if (ManagedProfileCapabilities.summaries(profile)
                != summaryBindings.isPresent()) {
            throw unavailable("Requested Summary capability differs from its runtime assembly");
        }
        if (summaryBindings.isPresent()) {
            validateDeployment(a.deployments().resolve(new DurableAgentBindingDigest(definitionDigest))
                    .orElseThrow(() -> unavailable("Requested Summary deployment is absent")));
        }
        if (ManagedProfileCapabilities.reviewedExecution(profile))requireExecutionDeployment(a);
        ReleaseManifest release = Objects.requireNonNull(host.publication(releaseRef));
        same(release.digest(), releaseRef, "CREATE Release");
        SessionBindingResolver.Prepared prepared =
                Objects.requireNonNull(host.prepareSession(owner, release, definitionDigest, profile));
        same(prepared.release().digest(), releaseRef, "resolved CREATE Release");
        same(prepared.definitionDigest(), definitionDigest, "resolved CREATE deployment");
        same(prepared.profile(), profile, "resolved CREATE profile");
        prepared.executionRegistration().validateRelease(release);
        verifyRegistration(a, definitionDigest, prepared.executionRegistration());
        return prepared;
    }

    private void requireExecutionDeployment(Assembly current) {
        var execution=(EffectiveProfile.PgExecution)current.settings().profile().value().execution();
        host.requireExecutionEligibilityDomain(current.protocol().scope(), current.settings().materialProtection()
                .orElseThrow(() -> unavailable("Reviewed execution requires material protection")).identity().scopeContext(),execution.qualificationRef());
    }

    /** True only for the explicit new PG profile and a trusted qualified deployment. */
    public boolean executionEligibilityEnabled() {
        Assembly a=assembly();
        return ManagedProfileCapabilities.reviewedExecution(a.settings().profile()) && host.supportsExecutionEligibility();
    }

    /** Retained immutable subject; caller decides time validity at its authoritative database cut. */
    public ReleaseExecutionSubject executionSubject(String releaseRef) {
        if(!executionEligibilityEnabled())throw new SessionAuthorityException(
                SessionAuthorityException.Reason.UNSUPPORTED);
        requireExecutionDeployment(assembly());
        var subject=Objects.requireNonNull(host.executionSubject(releaseRef));
        same(subject.releaseRef(),releaseRef,"execution subject Release");
        return subject;
    }

    @Override
    public void beforeExternalInvocation(DurableAgentFrame frame, DurableEffectContext context) {
        verifyExternalInvocation(assembly(), frame, context);
    }

    private Origin verifyExternalInvocation(Assembly a, DurableAgentFrame frame, DurableEffectContext context) {
        EffectInvocation actual =
                context
            .invocationAuthority()
            .orElseThrow(() -> unavailable("Native external invocation authority missing"));
        if (EffectInvocation.current().orElse(null) != actual || !actual.runId().equals(frame.agentRunId())
                || !actual.effectId().equals(context.effectId())
                || !(actual.operation().equals("DISPATCH") || actual.operation().equals("RECONCILE"))) {
            throw unavailable("External invocation does not identify the original native occurrence");
        }
        Origin original = a.protocol().transaction(c -> origin(c, a, frame));
        verifyOriginalRegistration(a, original);
        host.verifySessionBinding(original.sessionBinding, original.registration);
        return original;
    }

    @Override public PreparedSourceContext materializationSources(
            DurableAgentFrame frame, String effectId, HarnessStepContext context) {
        if (!sourceSelectionEnabled()) return DurableAgentManagedRuntime.super.materializationSources(frame, effectId, context);
        Assembly a = assembly();
        return a.protocol().transaction(c -> {
            Origin original = origin(c, a, frame);
            requireUnpublished(c, a, original);
            return a.authority().sourceAdoptions().prepare(c, original, frame, effectId, context);
        });
    }

    private static void requireUnpublished(Connection c, Assembly a, Origin original) throws SQLException {
        Row admitted = row(c, "SELECT publication_released_at,first_cancel_command_id FROM cfa_durable_submission "
                + "WHERE scope_id=? AND session_id=? AND turn_id=?", a.protocol().scope(), original.invocation.sessionRef().sessionId(),
                original.invocation.turnRef().turnId());
        if (admitted.values.get("publication_released_at") != null || admitted.values.get("first_cancel_command_id") != null)
            throw new DurableAgentManagedRuntime.ExecutionRefused("context.step-closed");
    }

    private boolean sourceSelectionEnabled() { return contextBindings != null || memoryAuthorization != null; }

    private static final String ADOPTION_SCHEMA="cfa.release-result-adoption/1";

    @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) {
        Assembly a=assembly();
        return a.protocol().transaction(c -> requiresResultSelection(origin(c,a,originalInput,false)));
    }

    static boolean requiresResultSelection(EffectiveProfile profile) {
        return ManagedProfileCapabilities.context(profile) || ManagedProfileCapabilities.memory(profile)
                || ManagedProfileCapabilities.child(profile) || ManagedProfileCapabilities.reviewedExecution(profile);
    }

    private boolean requiresResultSelection(Origin original) {
        return requiresResultSelection(original.invocation.profile())
                || host.requiresOnlineReadAccess(original.invocation.releaseRef());
    }

    private ManagedExecutionHost.ReadInvocation readInvocation(Origin original) {
        return new ManagedExecutionHost.ReadInvocation(original.invocation, original.submit.actor(),
                original.ownerBindingRef, original.sessionBinding);
    }

    private ManagedExecutionHost.ReadAccess requiredReadAccess() {
        return host.readAccess().orElseThrow(() -> unavailable("Original online READ access adapter is unavailable"));
    }

    private void requireCurrentReads(Origin original) {
        if (host.requiresOnlineReadAccess(original.invocation.releaseRef()))
            requiredReadAccess().requireCurrent(readInvocation(original));
    }

    @Override public ToolResult dispatchTool(DurableAgentFrame frame, DurableToolBinding binding,
            ToolInvocation invocation, DurableEffectContext attempt) {
        Origin original = verifyExternalInvocation(assembly(), frame, attempt);
        if (host.requiresOnlineReadAccess(original.invocation.releaseRef())) {
            if (binding.tool().tool().effectKind() != EffectKind.READ_ONLY)
                throw unavailable("Online READ cannot dispatch a WRITE adapter");
            return requiredReadAccess().dispatch(readInvocation(original), binding, invocation, attempt);
        }
        return DurableAgentManagedRuntime.super.dispatchTool(frame, binding, invocation, attempt);
    }

    private void requireNewInvocationCapabilities(EffectiveProfile original, EffectiveProfile configured) {
        if (ManagedProfileCapabilities.context(original) && contextBindings == null)
            throw unavailable("Original Run requires Context authority");
        if (ManagedProfileCapabilities.summaries(original) && summaryBindings.isEmpty())
            throw unavailable("Original Run requires Summary authority");
        if (ManagedProfileCapabilities.memory(original) && memoryAuthorization == null)
            throw unavailable("Original Run requires Memory authority");
        if (ManagedProfileCapabilities.child(original) && childSettings == null)
            throw unavailable("Original Run requires Child authority");
        if (ManagedProfileCapabilities.reviewedExecution(original)
                && (!ManagedProfileCapabilities.reviewedExecution(configured) || !host.supportsExecutionEligibility()))
            throw unavailable("Original Run requires qualified execution eligibility authority");
    }

    @Override public void beforeNewExternalInvocation(DurableAgentFrame frame,DurableEffectContext context) {
        // Historical identity checks do not grant authority for a new external invocation.
        Assembly a=assembly();
        Origin invocationOrigin=verifyExternalInvocation(a,frame,context);
        EffectiveProfile originalProfile=invocationOrigin.invocation.profile();
        requireNewInvocationCapabilities(originalProfile,a.settings().profile());
        requireCurrentReads(invocationOrigin);
        if (ManagedProfileCapabilities.context(originalProfile) || ManagedProfileCapabilities.memory(originalProfile))
            a.protocol().transaction(c -> {
            Origin original = origin(c, a, frame);
            requireUnpublished(c, a, original);
            a.authority().sourceAdoptions().beforeNewInvocation(c, original, frame);
            return null;
        });
        if(ManagedProfileCapabilities.child(originalProfile))a.protocol().transaction(c->{
            Origin original=origin(c,a,frame);
            requireUnpublished(c,a,original);
            a.authority().children().selections().beforeNewInvocation(c,original,frame);
            return null;
        });
        if(!ManagedProfileCapabilities.reviewedExecution(originalProfile))return;
        var actual=context.invocationAuthority().orElseThrow(()->unavailable("Actual native invocation missing"));
        if(!"DISPATCH".equals(actual.operation())||EffectInvocation.current().orElse(null)!=actual)
            throw unavailable("New external admission requires the original DISPATCH attempt");
        String releaseRef=invocationOrigin.invocation.releaseRef();
        var subject=executionSubject(releaseRef);
        a.protocol().transaction(c->{
            Origin original=origin(c,a,frame);
            requireNewEligibilityOrigin(original,subject);
            var cut=new PostgresReleaseAdmissionPolicies(a.protocol().scope(),a.settings()).eligibility(c,releaseRef);
            String reason=refusal(cut,subject,frame.deadlineBound());
            if(reason!=null)throw new DurableAgentManagedRuntime.ExecutionRefused(reason);
            return null;
        });
        // This cut admits only the same actual native invocation on this stack; no reusable permit is returned.
        if(EffectInvocation.current().orElse(null)!=actual)throw unavailable("Native invocation changed during admission");
    }

    @Override public Optional<String> selectResult(DurableAgentManagedRuntime.ResultSelection selection) {
        Assembly a=assembly();
        var store=selectedStore(a);
        var prior=a.protocol().transaction(c->store.selectedReceipt(c,selection.input().runId(),selection.effectId(),
                selection.operation()+":result",selection.input().frameRef()));
        if(prior.isPresent())return Optional.of(prior.orElseThrow().resultRef());
        try {
        Origin selectedOrigin=a.protocol().transaction(c->origin(c,a,selection.observed(),false));
        if(!requiresResultSelection(selectedOrigin))return Optional.empty();
        String releaseRef=selectedOrigin.invocation.releaseRef();
        host.requireCurrentPublication(releaseRef); // external current qualification; never under a source SQL lock
        var subject=ManagedProfileCapabilities.reviewedExecution(selectedOrigin.invocation.profile()) ? executionSubject(releaseRef) : null; // immutable trusted closure, no SQL-held external lookup
        String winner=a.protocol().transaction(c->{
            var originalResult=store.selectedReceipt(c,selection.input().runId(),selection.effectId(),selection.operation()+":result",selection.input().frameRef());
            if(originalResult.isPresent())return originalResult.orElseThrow().resultRef();
            Origin original=origin(c,a,selection.observed());
            if (subject != null) requireNewEligibilityOrigin(original,subject);
            var cut=subject == null ? null : new PostgresReleaseAdmissionPolicies(a.protocol().scope(),a.settings()).eligibility(c,releaseRef);
            boolean child=ManagedProfileCapabilities.child(original.invocation.profile());
            var context = !sourceProofEnabled(original) ? null : a.authority().sourceAdoptions().lock(c, original, selection);
            var childSelection=child?a.authority().children().selections().lock(c,original,selection):null;
            // Every blocking authority lock precedes this repeat of the original key.
            originalResult=store.selectedReceipt(c,selection.input().runId(),selection.effectId(),selection.operation()+":result",selection.input().frameRef());
            if(originalResult.isPresent())return originalResult.orElseThrow().resultRef();
            var observation=store.selectedReceipt(c,selection.input().runId(),selection.effectId(),selection.operation(),selection.input().frameRef())
                    .orElseThrow(()->unavailable("Original observation receipt missing"));
            same(observation.resultRef(),selection.observationRef(),"selected original observation");
            // The release lock is already held; refresh its time cut after the Context work locks.
            if (cut != null) cut = new PostgresReleaseAdmissionPolicies(a.protocol().scope(),a.settings()).eligibility(c,releaseRef);
            Instant contextCheckedAt = null;
            String reason=subject == null ? null : refusal(cut,subject,selection.observed().deadlineBound());
            if (reason == null && context != null) {
                try {
                    requireUnpublished(c, a, original);
                    contextCheckedAt = a.authority().sourceAdoptions().requireContribution(c, original, selection, context);
                } catch (DurableAgentManagedRuntime.ExecutionRefused refused) { reason = refused.reasonCode(); }
            }
            if(reason==null&&childSelection!=null) {
                try {
                    a.authority().children().selections().requireCurrent(c,original,selection,childSelection);
                    if(selection.successFrameRef()!=null)a.authority().children().beforeSuccessfulSelection(c,original.invocation.turnRef(),selection.allowRef());
                }catch(DurableAgentManagedRuntime.ExecutionRefused refused){reason=refused.reasonCode();}
            }
            if (reason == null) {
                try { requireCurrentReads(original); }
                catch (DurableAgentManagedRuntime.ExecutionRefused refused) { reason = refused.reasonCode(); }
            }
            String selected=reason==null?selection.allowRef():selection.stopRefs().get(reason);
            if (selected == null) throw unavailable("Known refusal has no frozen STOP candidate");
            String executionProofRef = null;
            if (subject != null) {
            String executionReason = refusal(cut, subject, selection.observed().deadlineBound());
            String executionSelected = executionReason == null ? selection.allowRef() : selection.stopRefs().get(executionReason);
            var fields=new LinkedHashMap<String,Object>();
            fields.put("schema",ADOPTION_SCHEMA);fields.put("sourceDomainRef",a.protocol().scope());
            fields.put("sessionId",original.invocation.sessionRef().sessionId());fields.put("turnId",original.invocation.turnRef().turnId());
            fields.put("runId",selection.input().runId());fields.put("effectId",selection.effectId());fields.put("operation",selection.operation());
            fields.put("releaseRef",releaseRef);fields.put("inputFrameRef","sha256:"+selection.input().frameRef());
            fields.put("observationRef","sha256:"+selection.observationRef());fields.put("resultRef","sha256:"+executionSelected);
            fields.put("executionRevision",Long.toString(cut.executionRevision()));fields.put("checkedAt",WireScalars.microInstant(cut.observedAt()));
            fields.put("subjectRef",subject.digest());fields.put("decision",executionReason==null?"ALLOW":"STOP");fields.put("reasonCode",executionReason==null?"":executionReason);
            cut.revocationReceiptRef().ifPresent(ref->fields.put("revocationReceiptRef",ref));
            var proof=InternalMaterialCodec.encode(fields,8192);
            PostgresMaterialStorage.put(c,a.settings().storageNamespaceRef(),a.settings().materialProtection(),
                    subject.digest().substring(7),ReleaseExecutionSubject.SCHEMA,subject.material().bytes());
            PostgresMaterialStorage.put(c,a.settings().storageNamespaceRef(),a.settings().materialProtection(),
                    proof.digest().substring(7),ADOPTION_SCHEMA,proof.bytes());
            executionProofRef = proof.digest().substring(7);
            }
            String selectedProofRef = context == null ? executionProofRef : a.authority().sourceAdoptions().select(c,
                    original, selection, context, selected, executionProofRef, reason, contextCheckedAt);
            if(reason==null&&childSelection!=null)a.authority().children().selections().adopt(c,original,selection,childSelection,selected,selectedProofRef);
            if(childSelection!=null)a.authority().children().lifecycle().sealSelected(c,original.invocation.turnRef(),selected);
            var committed = store.confirmSelected(c,selection.input().runId(),selection.effectId(),selection.operation()+":result",
                    selection.input().frameRef(),selected,selectedProofRef);
            // A foreign receipt winner must roll back every Context CAS and adoption in this transaction.
            if (!committed.resultRef().equals(selected) || !committed.adoptionRef().equals(Optional.ofNullable(selectedProofRef)))
                throw unavailable("Original selected result won concurrently");
            return committed.resultRef();
        });
        return Optional.of(winner);
        } catch (RuntimeException admissionFailure) {
            // A competing original result can win while any source lock or current qualification
            // was awaited. Its exact retained identity still precedes a new decision.
            try {
                var winner=a.protocol().transaction(c->store.selectedReceipt(c,selection.input().runId(),selection.effectId(),
                        selection.operation()+":result",selection.input().frameRef()));
                if(winner.isPresent())return Optional.of(winner.orElseThrow().resultRef());
            } catch(RuntimeException resolutionFailure) {admissionFailure.addSuppressed(resolutionFailure);}
            throw admissionFailure;
        }
    }

    @Override public void verifyResult(DurableAgentContinuation input,
            String effectId,String operation,String resultRef) {
        Assembly a=assembly();
        a.protocol().transaction(c->{
            var stored=selectedStore(a).selectedReceipt(c,input.runId(),effectId,operation+":result",input.frameRef())
                    .orElseThrow(()->unavailable("Original result receipt missing"));
            same(stored.resultRef(),resultRef,"original result selection");
            var documents = retainedDocuments(c, a);
            var inputFrame = documents.read(input.frameRef(), DurableAgentFrame.class);
            Origin original=origin(c,a,inputFrame,false);
            if(!requiresResultSelection(original)) {
                if(stored.adoptionRef().isPresent())throw unavailable("Original profile does not admit result selection proof");
                return null;
            }
            Optional<String> executionProof = stored.adoptionRef();
            PostgresContextAdoptions.ResultProof contextProof = null;
            if (sourceProofEnabled(original)) {
                contextProof = a.authority().sourceAdoptions().verify(c, original, input, effectId, operation,
                        resultRef, stored.adoptionRef().orElseThrow(() -> unavailable("Original Context selection proof missing")));
                executionProof = Optional.ofNullable(contextProof.executionProofRef());
            }
            if(ManagedProfileCapabilities.child(original.invocation.profile()))a.authority().children().selections().verify(c,original,input,effectId,operation,resultRef);
            if(executionProof.isEmpty()) {
                if(ManagedProfileCapabilities.reviewedExecution(original.invocation.profile()))throw unavailable("Original reviewed execution lacks adoption proof");
                return null; // Context-only and child-only profiles do not require a reviewed-execution proof.
            }
            byte[] bytes=PostgresMaterialStorage.read(c,a.settings().storageNamespaceRef(),
                    a.settings().materialProtection(),executionProof.orElseThrow(),ADOPTION_SCHEMA,10);
            var fields=StrictJsonReader.read(bytes,8192).root().members();
            var expected=new HashSet<>(Set.of("schema","sourceDomainRef","sessionId","turnId","runId","effectId","operation", "releaseRef",
                    "inputFrameRef","observationRef","resultRef","executionRevision","checkedAt","subjectRef","decision","reasonCode"));
            if(fields.containsKey("revocationReceiptRef"))expected.add("revocationReceiptRef");
            if(!fields.keySet().equals(expected))throw unavailable("Original adoption fields differ");
            same(adoptionText(fields,"schema"),ADOPTION_SCHEMA,"adoption schema");
            same(adoptionText(fields,"sourceDomainRef"),a.protocol().scope(),"adoption domain");
            same(adoptionText(fields,"sessionId"),original.invocation.sessionRef().sessionId(),"adoption Session");
            same(adoptionText(fields,"turnId"),original.invocation.turnRef().turnId(),"adoption Turn");
            same(adoptionText(fields,"runId"),input.runId(),"adoption Run");same(adoptionText(fields,"effectId"),effectId,"adoption Effect");
            same(adoptionText(fields,"operation"),operation,"adoption operation");
            same(adoptionText(fields,"releaseRef"),original.invocation.releaseRef(),"adoption Release");
            same(adoptionText(fields,"inputFrameRef"),"sha256:"+input.frameRef(),"adoption input");
            verifyEligibilityResult(contextProof, adoptionText(fields,"decision"), adoptionText(fields,"resultRef"),
                    resultRef, input.runId(), original.invocation.deploymentDigest(), documents);
            var observation=selectedStore(a).selectedReceipt(c,input.runId(),effectId,operation,input.frameRef()).orElseThrow(()->unavailable("Original observation missing"));
            same(adoptionText(fields,"observationRef"),"sha256:"+observation.resultRef(),"adoption observation");
            String subjectRef=WireScalars.digest(adoptionText(fields,"subjectRef"),"subjectRef");
            var subject=ReleaseExecutionSubject.read(
                    PostgresMaterialStorage.read(c,a.settings().storageNamespaceRef(),a.settings().materialProtection(),
                    subjectRef.substring(7),ReleaseExecutionSubject.SCHEMA,10));
            same(subject.digest(),subjectRef,"original subject bytes");same(subject.releaseRef(),original.invocation.releaseRef(),"original subject Release");
            long executionRevision=WireScalars.parseWideUInt(adoptionText(fields,"executionRevision"),"executionRevision");
            var checked=WireScalars.parseMicroInstant(adoptionText(fields,"checkedAt"));
            String decision=adoptionText(fields,"decision"),reason=adoptionText(fields,"reasonCode");
            var historicalRevocation=new PostgresReleaseAdmissionPolicies(a.protocol().scope(),a.settings()).revocation(c,original.invocation.releaseRef());
            if (!"release.execution-revoked".equals(reason) && historicalRevocation.isPresent()
                    && historicalRevocation.orElseThrow().result().executionRevision()<=executionRevision)
                throw unavailable("Original result cut omitted its already ordered revocation");
            if("ALLOW".equals(decision)) {
                if(!reason.isEmpty()||fields.containsKey("revocationReceiptRef")||!subject.validAt(checked)||!checked.isBefore(inputFrame.deadlineBound()))
                    throw unavailable("Invalid original ALLOW proof");
            } else if ("STOP".equals(decision)) {
                switch(reason) {
                    case "release.execution-revoked" -> {
                        var revoked=new PostgresReleaseAdmissionPolicies(a.protocol().scope(),a.settings())
                                .revocation(c,original.invocation.releaseRef()).orElseThrow(()->unavailable("Original revocation fact missing"));
                        if (!fields.containsKey("revocationReceiptRef") || revoked.result().executionRevision()>executionRevision
                                || revoked.acceptedAt().isAfter(checked))throw unavailable("Invalid original revocation cut");
                        same(adoptionText(fields,"revocationReceiptRef"),ManagementCodec.receipt(revoked).digest(),"original revocation receipt");
                    }
                    case "release.review-not-yet-valid" -> {if(fields.containsKey("revocationReceiptRef")||!checked.isBefore(subject.validFrom()))throw unavailable("Invalid original review-before cut");}
                    case "release.review-expired" -> {if(fields.containsKey("revocationReceiptRef")||checked.isBefore(subject.validUntil()))throw unavailable("Invalid original review-expiry cut");}
                    case "budget.duration" -> {if(fields.containsKey("revocationReceiptRef")||!subject.validAt(checked)||checked.isBefore(inputFrame.deadlineBound()))throw unavailable("Invalid original deadline cut");}
                    default -> throw unavailable("Invalid original STOP reason");
                }
            } else throw unavailable("Invalid original result decision");
            // No current qualification/time/head lookup: this validates the original choice, not a new adoption.
            return null;
        });
    }

    /** Historical decision composition; a later outer STOP may retain an earlier inner ALLOW. */
    static void verifyEligibilityResult(PostgresContextAdoptions.ResultProof contextProof, String eligibilityDecision,
            String eligibilityResultRef, String selectedResultRef, String runId, String deploymentDigest,
            EvidenceDocuments documents) {
        String originalRef = WireScalars.digest(eligibilityResultRef, "eligibilityResultRef").substring(7);
        if (!Set.of("ALLOW", "STOP").contains(eligibilityDecision)) throw unavailable("Invalid original result decision");
        if (contextProof != null) same(contextProof.resultRef(), selectedResultRef, "outer selected result");
        if (contextProof != null && !contextProof.allowed() && "ALLOW".equals(eligibilityDecision)) {
            // In particular, the deadline may pass after the eligibility cut and before the
            // Context cut. budget.duration then has the same composition as any later STOP.
            DurableAgentContinuation allowed = documents.read(originalRef, DurableAgentContinuation.class);
            same(allowed.runId(), runId, "original eligible continuation Run");
            DurableAgentFrame allowedFrame = documents.read(allowed.frameRef(), DurableAgentFrame.class);
            same(allowedFrame.agentRunId(), runId, "original eligible frame Run");
            same(allowedFrame.bindingDigest(), deploymentDigest, "original eligible deployment");
        } else {
            if (contextProof != null && contextProof.allowed() && "STOP".equals(eligibilityDecision))
                throw unavailable("Outer ALLOW cannot override original eligibility STOP");
            same(originalRef, selectedResultRef, "adoption result");
        }
    }

    private boolean sourceProofEnabled(Origin original) {
        // Online READ uses the existing original Step-source adoption proof and selected receipt.
        // Its outer STOP composes with, but never overwrites, an inner reviewed-execution decision.
        return ManagedProfileCapabilities.context(original.invocation.profile())
                ||ManagedProfileCapabilities.memory(original.invocation.profile())
                ||ManagedProfileCapabilities.child(original.invocation.profile())
                ||host.requiresOnlineReadAccess(original.invocation.releaseRef());
    }

    private static String adoptionText(Map<String,RawJsonValue> fields,String key) {
        if(!(fields.get(key) instanceof RawJsonValue.StringValue value))throw unavailable("Invalid adoption scalar");
        return value.value();
    }
    private static PostgresDurableEvidenceStore selectedStore(Assembly a) {
        if(!(a.evidence() instanceof PostgresDurableEvidenceStore store))throw unavailable("Atomic result selection requires original PG evidence");
        return store;
    }
    private static void requireNewEligibilityOrigin(Origin original,ReleaseExecutionSubject subject) {
        if(!ManagedProfileCapabilities.reviewedExecution(original.invocation.profile()))throw unavailable("Original Run lacks reviewed execution profile");
        same(original.invocation.releaseRef(),subject.releaseRef(),"original eligibility subject");
    }
    private static String refusal(ReleaseExecutionEligibility cut,
            ReleaseExecutionSubject subject,Instant deadline) {
        if(cut.state()==ReleaseExecutionEligibility.State.REVOKED)return "release.execution-revoked";
        if(cut.observedAt().isBefore(subject.validFrom()))return "release.review-not-yet-valid";
        if(!cut.observedAt().isBefore(subject.validUntil()))return "release.review-expired";
        if(!cut.observedAt().isBefore(deadline))return "budget.duration";
        return null;
    }

    /**
     * Carries the joined identity of an actual first step materialization.
     * @param original verified original admission, Session binding, and registration
     * @param release exact original release publication
     * @param step full step evidence produced by the actual materialization
     * @param actual native invocation that performed that materialization
     */
    protected record Materialization(Origin original, ReleaseManifest release, DurableStepEvidence step,
            EffectInvocation actual) {}

    /**
     * Joins an observed step to its original native invocation and retained admission.
     * A terminal frame without a step requires no materialization result.
     * @param input continuation identifying the original materialization input
     * @param effectId native effect identity that must match the current invocation
     * @param observed frame returned by the materialization being verified
     * @param context actual native effect authority for this invocation
     * @param blocks consumer of original input evidence blocks traversed during verification
     * @return the verified materialization, or empty for a terminal frame without a step
     */
    protected final Optional<Materialization> validateMaterialization(DurableAgentContinuation input, String effectId,
            DurableAgentFrame observed, DurableEffectContext context,
            BiConsumer<String, byte[]> blocks) {
        Assembly a = assembly();
        if (observed.currentStep().isEmpty()) {
            if (!observed.done()) {
                throw unavailable("Materialization returned neither a Step nor a terminal result");
            }
            return Optional.empty();
        }
        EffectInvocation actual =
                context
            .invocationAuthority()
            .orElseThrow(() -> unavailable("Native materialization authority missing"));
        if (EffectInvocation.current().orElse(null) != actual || !actual.operation().equals("DISPATCH")
                || !actual.runId().equals(input.runId()) || !actual.effectId().equals(effectId)
                || !input.runId().equals(observed.agentRunId())) {
            throw unavailable("Materialization does not identify its original native invocation");
        }
        var requested =
                new EvidenceDocuments(new DurableEvidenceStore() {
            public byte[] get(String ref) {
                byte[] bytes = a.evidence().get(ref);
                same(digest(bytes), "sha256:" + ref, "original materialization input block");
                blocks.accept("cfa.runtime-evidence-block/1", bytes);
                return bytes;
            }

            public void put(String ref, byte[] bytes) {
                throw unavailable("Read-only materialization input");
            }

            public Optional<String> receipt(String run, String effect, String op, String request) {
                throw unavailable("Read-only materialization input");
            }

            public void confirm(String run, String effect, String op, String request, String result) {
                throw unavailable("Read-only materialization input");
            }
        }).read(input.frameRef(), DurableAgentFrame.class);
        same(requested.agentRunId(), observed.agentRunId(), "materialization input Run");
        same(requested.bindingDigest(), observed.bindingDigest(), "materialization input deployment");
        if (!requested.currentStep().isEmpty()) {
            throw unavailable("Materialization input already contains a Step");
        }
        Origin original = a.protocol().transaction(c -> origin(c, a, observed));
        ReleaseManifest release = Objects.requireNonNull(host.publication(original.invocation.releaseRef()));
        same(release.digest(), original.invocation.releaseRef(), "materialization Release");
        MaterialJoins.release(release);
        DurableStepEvidence step = DurableStepEvidence.decode(observed.currentStep());
        var deployment = a
            .deployments()
            .resolve(new DurableAgentBindingDigest(observed.bindingDigest()))
            .orElseThrow(() -> unavailable("Materialization deployment unavailable"));
        // Validates the actual full Step and exact runtime/model/tool handles.
        step.request(deployment);
        verifyOriginalRegistration(a, original);
        host.verifySessionBinding(original.sessionBinding, original.registration);
        return Optional.of(new Materialization(original, release, step, actual));
    }

    @Override
    public Optional<String> captureMaterialization(DurableAgentContinuation input, String effectId,
            DurableAgentFrame observed, DurableEffectContext context) {
        validateMaterialization(input, effectId, observed, context, (schema, bytes) -> {});
        // Original full Step already belongs to the native materialize receipt. No qualification is invented.
        return Optional.empty();
    }

    @Override
    public void verifyMaterialization(DurableAgentContinuation input, String effectId, String observationRef,
            DurableAgentProcessActions.Observation original) {
        if (original.materializationRuntimeRef() != null) {
            throw unavailable("Source-only observation cannot substitute qualified runtime evidence");
        }
        Assembly a = assembly();
        a.protocol().transaction(c -> {
            Row receipt = row(c,
                    "SELECT request_digest,result_digest FROM cfa_durable_receipt "
                    + "WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize'",
                    a.settings().storageNamespaceRef(), input.runId(), effectId);
            same(receipt.text("request_digest"), input.frameRef(), "original materialization request");
            same("sha256:" + receipt.text("result_digest"), observationRef, "original materialization result");
            EvidenceDocuments documents = retainedDocuments(c, a);
            var retained = documents.read(receipt.text("result_digest"), DurableAgentProcessActions.Observation.class);
            same(JSON.writeValueAsBytes(retained), JSON.writeValueAsBytes(original),
                    "original materialization observation");
            var requested = documents.read(input.frameRef(), DurableAgentFrame.class);
            same(requested.agentRunId(), input.runId(), "original materialization Run");
            same(original.frame().agentRunId(), input.runId(), "materialized Run");
            same(requested.bindingDigest(), original.frame().bindingDigest(), "materialized binding");
            if (!requested.currentStep().isEmpty()) {
                throw unavailable("Materialization input already contains a Step");
            }
            Origin source = origin(c, a, original.frame(), false);
            source.registration.validateSessionBinding(source.sessionBinding);
            if (original.frame().currentStep().isEmpty()) {
                if (!original.frame().done()) {
                    throw unavailable("Materialization has neither Step nor terminal result");
                }
            } else {
                DurableStepEvidence.decode(original.frame().currentStep());
            }
            return null;
        });
    }

    private static EvidenceDocuments retainedDocuments(Connection connection, Assembly assembly) {
        return new EvidenceDocuments(new DurableEvidenceStore() {
            private long total;

            public byte[] get(String ref) {
                try {
                    byte[] bytes = PostgresSessionMaterials.read(connection, assembly.settings(), "sha256:" + ref,
                            "cfa.runtime-evidence-block/1");
                    total = Math.addExact(total, bytes.length);
                    if (total > 64L * 1024 * 1024) {
                        throw unavailable("Original materialization exceeds its read bound");
                    }
                    return bytes;
                } catch (SQLException failure) {
                    throw unavailable("Original materialization storage unavailable");
                }
            }

            public void put(String ref, byte[] bytes) {
                throw unavailable("Read-only original materialization");
            }

            public Optional<String> receipt(String run, String effect, String op, String request) {
                throw unavailable("Read-only original materialization");
            }

            public void confirm(String run, String effect, String op, String request, String result) {
                throw unavailable("Read-only original materialization");
            }
        });
    }

    /**
     * Joined original admission, retained Session binding, registration, and effective Run configuration.
     */
    protected static final class Origin {
        final ManagedExecutionHost.OriginalInvocation invocation;
        final CommandIntentInput.Submit submit;
        final String ownerBindingRef;
        final SessionBinding sessionBinding;
        final ExecutionRegistration registration;
        final ExecutionRequirement requirement;
        final Optional<SessionConfiguration> configuration;

        Origin(ManagedExecutionHost.OriginalInvocation invocation, CommandIntentInput.Submit submit,
                String ownerBindingRef, SessionBinding sessionBinding, ExecutionRegistration registration, ExecutionRequirement requirement,
                Optional<SessionConfiguration> configuration) {
            this.invocation = invocation;
            this.submit = submit;
            this.ownerBindingRef = WireScalars.digest(ownerBindingRef, "ownerBindingRef");
            this.sessionBinding = sessionBinding;
            this.registration = registration;
            this.requirement = requirement;
            this.configuration = Objects.requireNonNull(configuration);
        }
    }

    /**
     * Locks in the same Session-head, Turn order as admission; commands/admission are immutable.
     *
     * @param c caller-owned transaction used for all original authority reads and locks
     * @param a runtime assembly whose scope and stores own the original admission
     * @param frame native frame identifying the admitted Run and deployment
     * @return the verified original invocation and retained binding closure
     * @throws SQLException if original source rows cannot be read
     */
    protected static Origin origin(Connection c, Assembly a, DurableAgentFrame frame) throws SQLException {
        return origin(c, a, frame, true);
    }

    private static Origin origin(Connection c, Assembly a, DurableAgentFrame frame, boolean active) throws SQLException {
        Row discovered = row(c, "SELECT session_id FROM cfa_durable_admission WHERE scope_id=? AND run_id=?::uuid",
                a.protocol().scope(), frame.agentRunId());
        String sessionId = discovered.text("session_id");
        Row head = row(c,
                "SELECT h.*,d.transaction_domain_ref FROM cfa_durable_session_head h "
                + "JOIN cfa_durable_application_domain d ON d.scope_id=h.scope_id WHERE h.scope_id=? AND h.session_id=? FOR NO KEY UPDATE OF h",
                a.protocol().scope(), sessionId);
        Row turn = row(c,
                "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id=?::uuid FOR UPDATE",
                a.protocol().scope(), sessionId, frame.agentRunId());
        Row admission = row(c, "SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=?::uuid FOR UPDATE",
                a.protocol().scope(), frame.agentRunId());
        if (active) {
            same(turn.text("state"), "BOUND", "bound Turn");
        }
        if (active
                && (admission.values.get("released_at") != null
                || admission.values.get("source_release_basis_ref") != null)) {
            throw unavailable("Original admitted source has been released");
        }
        for (String name : List.of("request_id", "session_id", "turn_id", "submit_command_id", "release_ref",
                "input_digest")) {
            same(admission.text(name), turn.text(name), "admission/Turn " + name);
        }
        same(admission.text("run_id"), turn.text("run_id"), "admitted Run");
        same(admission.bytes("canonical_intent"), turn.bytes("canonical_intent"), "admission replay carrier");
        same(admission.instant("bound_at"), turn.instant("bound_at"), "bound time");
        // Admission accepted_at is the later CF Run admission, not the original SUBMIT acceptance.
        // The copied bound_at and immutable command receipt establish the two respective origins.
        same(admission.number("bound_revision"), turn.number("bound_revision"), "bound revision");
        same(admission.number("input_position"), turn.number("input_position"), "bound input position");
        same(admission.number("history_head"), turn.number("applied_history_head"), "committed history head");
        same(turn.text("definition_id"), frame.bindingDigest(), "pinned runtime deployment");
        same(head.text("definition_digest"), frame.bindingDigest(), "Session deployment");
        same(head.text("release_ref"), turn.text("release_ref"), "Session Release");
        same(digest(turn.bytes("input_bytes")), "sha256:" + turn.text("input_digest"), "original input bytes");
        same((long) turn.bytes("input_bytes").length, turn.number("input_byte_length"), "original input length");
        if (frame.invocationHistory() == null || frame.acceptedAt() == null) {
            throw unavailable("Original Session invocation history missing");
        }
        same(frame.invocationHistory().sessionId(), sessionId, "frame Session");
        same(frame.invocationHistory().snapshotHead(), turn.number("applied_history_head"), "frame committed history");
        same(Instant.parse(frame.acceptedAt()), turn.instant("accepted_at"), "frame acceptedAt");
        SessionRef session = SessionRef.of(head.text("command_scope_ref"), sessionId);
        TurnRef target = TurnRef.of(session, turn.text("turn_id"));
        CommandRef commandRef = CommandRef.of(session.scope(), turn.text("submit_command_id"));
        Row command = row(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?", a
                    .protocol()
                    .scope(), commandRef.commandId());
        same(command.text("kind"), "SUBMIT", "original command kind");
        same(command.text("scope_ref"), session.scope(), "original command scope");
        same(command.text("owner_session_id"), sessionId, "original command Session");
        same(command.text("target_turn_id"), target.turnId(), "original command Turn");
        same(command.text("profile_ref"), head.text("profile_ref"), "accepted Session profile");
        same(command.text("trusted_context_ref"), head.text("owner_binding_ref"), "admitted owner binding");
        same(command.instant("accepted_at"), turn.instant("accepted_at"), "original command acceptance");
        if (active) {
            same(command.number("accepted_visibility_revision"), head.number("visibility_revision"),
                    "original source visibility");
        }
        byte[] intentBytes = command.bytes("intent_bytes");
        same(digest(intentBytes), "sha256:" + command.text("intent_digest"), "original SUBMIT digest");
        var intent = JSON.readTree(intentBytes);
        var originalActor = new CommandIntentInput.IntentActor(intent.path("actor").path("issuerId").asString(),
                intent.path("actor").path("subjectId").asString(),
                CommandIntentInput.ActorKind.valueOf(intent.path("actor").path("kind").asString()));
        if (intent.has("delegation")) {
            throw unavailable("Managed execution does not admit delegated SUBMIT");
        }
        var decoded = SelectedCommandReader
            .forVersion(command.text("intent_schema"))
            .read(StrictJsonReader.read(JSON.writeValueAsBytes(intent.get("request")), 1_048_576),
                    new CommandReadContext.Submit(session, originalActor, Optional.empty()));
        same(decoded.canonicalIntent().bytes(), intentBytes, "exact original admitted SUBMIT");
        if (!(decoded.input() instanceof CommandIntentInput.Submit submit)) {
            throw unavailable("Original command is not SUBMIT");
        }
        same(CommandIntentCodec.encodeUserInput(submit.request().input()).bytes(), turn.bytes("input_bytes"),
                "original admitted user input");
        byte[] receiptBytes = command.bytes("receipt_bytes");
        same(digest(receiptBytes), "sha256:" + command.text("receipt_digest"), "original receipt bytes");
        CommandReceipt receipt = CommandReceiptReader.read(receiptBytes);
        same(receipt.commandRef(), commandRef, "original receipt identity");
        same(receipt.kind(), CommandReceipt.Kind.SUBMIT, "original receipt kind");
        if (!(receipt.result() instanceof CommandReceipt.TurnAccepted accepted)) {
            throw unavailable("Original receipt has no Turn");
        }
        same(accepted.turnRef(), target, "original receipt Turn");
        same(receipt.acceptedAt(), command.instant("accepted_at"), "receipt acceptance");
        same(receipt.admittedRevision(), command.number("admitted_revision"), "receipt admission revision");
        same(receipt.intentFingerprint().version(), command.text("intent_schema"), "receipt intent version");
        same(receipt.intentFingerprint().digest(), digest(intentBytes), "receipt intent digest");
        same(receipt.effectiveProfile().digest(), "sha256:" + head.text("profile_ref"), "receipt profile");
        if (!(receipt.effectiveProfile().value().execution() instanceof EffectiveProfile.PgExecution execution)
                || a.settings().profile().value().execution().actions().contains(EffectiveProfile.Action.RESPOND)
                && !execution.actions().contains(EffectiveProfile.Action.RESPOND)) {
            throw unavailable("Original profile is not Managed");
        }
        same(execution.transactionDomainRef(), head.text("transaction_domain_ref"), "original transaction domain");
        var retained = PostgresSessionBindings.readRetained(c, a.settings(), a.protocol().scope(), session);
        same(retained.definitionDigest(), frame.bindingDigest(), "original execution registration deployment");
        return new Origin(new ManagedExecutionHost.OriginalInvocation(target, commandRef, frame.agentRunId(),
                        frame.bindingDigest(), "sha256:" + turn.text("release_ref"), receipt.effectiveProfile(),
                        head.instant("created_at"), command.instant("accepted_at"), turn.instant("bound_at"),
                        turn.number("applied_history_head"), command.number("accepted_visibility_revision")), submit,
                "sha256:" + head.text("owner_binding_ref"), retained.binding(), retained.registration(), retained.requirement(),
                PostgresSessionConfigurations.verifyRun(c, a.settings(), a.protocol().scope(), frame));
    }

    /**
     * Checks that the retained registration matches the original Session and exact deployment.
     * @param a bound assembly that resolves the original deployment
     * @param original joined admission and retained registration to verify
     */
    protected static void verifyOriginalRegistration(Assembly a, Origin original) {
        original.registration.validateSessionBinding(original.sessionBinding);
        verifyRegistration(a, original.invocation.deploymentDigest(), original.registration);
    }

    /**
     * Requires the exact retained deployment to carry the original execution registration.
     * @param a bound assembly containing the deployment source
     * @param bindingDigest original immutable agent binding identity
     * @param original execution registration that must match the resolved deployment
     */
    protected static void verifyRegistration(Assembly a, String bindingDigest, ExecutionRegistration original) {
        var deployment = a
            .deployments()
            .resolve(new DurableAgentBindingDigest(bindingDigest))
            .orElseThrow(() -> unavailable("Original registered deployment unavailable"));
        same(DurableAgentBindingIdentity.create(deployment).digest(), bindingDigest, "original deployment identity");
        ExecutionRegistration actual = deployment
            .executionRegistration()
            .orElseThrow(() -> unavailable("Managed deployment has no execution registration"));
        same(actual.digest(), original.digest(), "original execution registration");
        original.validateDeployment(deployment);
    }

    /**
     * Transaction-local values of one exact source authority row.
     */
    protected static final class Row {
        final Map<String, Object> values;

        Row(Map<String, Object> values) {
            this.values = values;
        }

        String text(String name) {
            return Objects.requireNonNull(values.get(name), name).toString();
        }

        long number(String name) {
            return ((Number) Objects.requireNonNull(values.get(name), name)).longValue();
        }

        byte[] bytes(String name) {
            return (byte[]) Objects.requireNonNull(values.get(name), name);
        }

        Instant instant(String name) {
            Object value = Objects.requireNonNull(values.get(name), name);
            if (value instanceof Timestamp timestamp) {
                return timestamp.toInstant();
            }
            if (value instanceof OffsetDateTime time) {
                return time.toInstant();
            }
            throw unavailable("Authority timestamp type unavailable");
        }
    }

    /**
     * Reads exactly one original authority row with a bounded statement timeout.
     * The caller retains ownership of the connection and transaction.
     * @param c caller-owned source transaction
     * @param sql trusted fixed query selecting an original authority fact
     * @param args query parameter values in placeholder order
     * @return the single selected row
     * @throws SQLException if the source query fails
     * @throws IllegalStateException if the original row is missing or ambiguous
     */
    protected static Row row(Connection c, String sql, Object... args) throws SQLException {
        try (var statement = c.prepareStatement(sql)) {
            statement.setQueryTimeout(10);
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw unavailable("Original authority row unavailable");
                }
                Map<String, Object> values = new LinkedHashMap<>();
                var metadata = result.getMetaData();
                for (int i = 1; i <= metadata.getColumnCount(); i++) {
                    values.put(metadata.getColumnLabel(i), result.getObject(i));
                }
                if (result.next()) {
                    throw unavailable("Ambiguous original authority row");
                }
                return new Row(values);
            }
        }
    }

    protected static void same(Object left, Object right, String field) {
        boolean equal =
                left instanceof byte[] a && right instanceof byte[] b ? Arrays.equals(a, b) : Objects.equals(left, right);
        if (!equal) {
            throw unavailable("Exact material mismatch: " + field);
        }
    }

    protected static String digest(byte[] bytes) {
        return "sha256:" + EvidenceDigests.sha256(bytes);
    }

    protected static IllegalStateException unavailable(String reason) {
        return new IllegalStateException(reason);
    }
}
