package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.service.ManagedReleaseCatalog;
import io.github.ohyusu.longo.service.PublishedRelease;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.io.InputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * First-party Workspace execution over the original registered Product store and Managed authority.
 * All inputs are trusted deployment configuration. Publications and qualifications never grant
 * access to caller-supplied paths. Resources remain borrowed; this Host starts no worker or listener.
 * @hidden
 */
public final class RegisteredManagedWorkspaceHost implements ManagedWorkspaceHost {
    private static final String RAW = "opaque-bytes/v1";

    public enum WorkspaceAction { READ, PREPARE_MUTATION, PREPARE_COMMAND, APPLY_MUTATION, OBSERVE_MUTATION,
        APPLY_COMMAND, OBSERVE_COMMAND }
    @FunctionalInterface public interface CurrentWorkspaceAccess {
        void require(SessionRef original, WorkspaceAction action);
    }

    public record Configuration(ScopeContext source, SecurityAuthority security, ActorRef executor,
            ProductResourceStore store, SessionAccess sessions, String executionDomainRef,
            CurrentWorkspaceAccess access, EffectDisclosure disclosure, FileRetainedContent content,
            MeasuredRuntime measured, RuntimeQualificationReader qualifications, Duration journalRetention) {
        public Configuration {
            Objects.requireNonNull(source); Objects.requireNonNull(security); Objects.requireNonNull(executor);
            Objects.requireNonNull(store); Objects.requireNonNull(sessions); Objects.requireNonNull(access);
            Objects.requireNonNull(disclosure); Objects.requireNonNull(content); Objects.requireNonNull(measured);
            Objects.requireNonNull(qualifications); Objects.requireNonNull(journalRetention);
            executionDomainRef = WireScalars.digest(executionDomainRef, "executionDomainRef");
            if (executor.kind() != ActorRef.Kind.SERVICE || journalRetention.isNegative() || journalRetention.isZero())
                throw invalid();
        }
        @Override public String toString() { return "WorkspaceHostConfiguration[redacted]"; }
    }

    /**
     * The closure contains exactly the published Release artifacts. Resolved defaults are separately
     * retained in the configured content store. The factory constructs borrowed handles once.
     */
    public record Registration(ReleaseManifest release, Map<String, byte[]> retainedContent,
            String compatibilityRef, SchemaContent defaults, Map<String, ResolvedModelBinding> models,
            Map<String, ResourceBinding> readResources,
            Map<String, Function<WorkspaceTarget, ManagedWorkspaceCommandConfiguration>> commandConfigurations,
            Function<PostgresManagedWorkspaceRuntime, DurableAgentDeployment> deploymentFactory) {
        public Registration {
            Objects.requireNonNull(release); retainedContent = copyContent(retainedContent);
            compatibilityRef = WireScalars.digest(compatibilityRef, "compatibilityRef");
            Objects.requireNonNull(defaults); models = Map.copyOf(models); readResources = Map.copyOf(readResources);
            commandConfigurations = Map.copyOf(commandConfigurations);
            Objects.requireNonNull(deploymentFactory);
            if (models.isEmpty() || models.size() > 16 || readResources.size() > 16) throw invalid();
            models.forEach((slot, model) -> { if (!slot.equals(model.modelSlot())) throw invalid(); });
            var commands = release.toolBindings().entrySet().stream()
                    .filter(entry -> entry.getValue() instanceof WorkspaceToolBinding tool
                            && tool.operation() == WorkspaceToolBinding.Operation.COMMAND)
                    .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());
            if (!commands.equals(commandConfigurations.keySet())) throw invalid();
        }
        /** Mutation-only registration; command declarations require explicit per-tool trusted configuration. */
        public Registration(ReleaseManifest release, Map<String, byte[]> retainedContent,
                String compatibilityRef, SchemaContent defaults, Map<String, ResolvedModelBinding> models,
                Map<String, ResourceBinding> readResources,
                Function<PostgresManagedWorkspaceRuntime, DurableAgentDeployment> deploymentFactory) {
            this(release, retainedContent, compatibilityRef, defaults, models, readResources, Map.of(), deploymentFactory);
        }
        @Override public Map<String, byte[]> retainedContent() { return copyContent(retainedContent); }
        @Override public String toString() { return "WorkspaceReleaseRegistration[redacted]"; }
    }

    public record Assembly(RegisteredManagedWorkspaceHost host, PostgresManagedWorkspaceRuntime runtime,
            ManagedReleaseCatalog catalog, Map<String, PublishedRelease> publications) {
        public Assembly {
            Objects.requireNonNull(host); Objects.requireNonNull(runtime); Objects.requireNonNull(catalog);
            publications = Map.copyOf(publications);
            if (publications.isEmpty()) throw invalid();
        }
    }

    private record Ready(Registration input, PublishedRelease publication, DurableAgentDeployment deployment,
            ExecutionRegistration registration,
            RuntimeEvidence runtime, Map<String, ManagedWorkspaceFileAdapter> files,
            Map<String, ManagedWorkspaceCommandAdapter> commands, Map<String, ManagedWorkspaceReadAdapter> reads) { }
    private final Configuration config;
    private final WorkspaceExecutionResources resources;
    private volatile Map<String, Ready> ready;

    private RegisteredManagedWorkspaceHost(Configuration config) {
        this.config = config;
        resources = new WorkspaceExecutionResources(config.store(), config.sessions(), config.executionDomainRef(),
                (session, action) -> config.access().require(session, WorkspaceAction.valueOf(action.name())));
    }

    public static Assembly create(Configuration config, List<Registration> registrations) {
        Objects.requireNonNull(config);
        var inputs = List.copyOf(registrations);
        if (inputs.isEmpty() || inputs.size() > 1024
                || inputs.stream().map(value -> value.release().digest()).distinct().count() != inputs.size()) throw invalid();
        var host = new RegisteredManagedWorkspaceHost(config);
        var runtime = new PostgresManagedWorkspaceRuntime(host);
        Map<String, Ready> states = new LinkedHashMap<>();
        Map<String, PublishedRelease> publications = new LinkedHashMap<>();
        for (var input : inputs) {
            var state = host.prepare(input, runtime);
            states.put(input.release().digest(), state); publications.put(input.release().digest(), state.publication());
        }
        host.ready = Map.copyOf(states);
        // No draft becomes visible before every exact registration and qualification has been checked.
        states.values().forEach(value -> runtime.validateDeployment(value.deployment()));
        return new Assembly(host, runtime, ManagedReleaseCatalog.of(List.copyOf(publications.values())), publications);
    }

    private Ready prepare(Registration input, PostgresManagedWorkspaceRuntime runtime) {
        var release = input.release(); MaterialJoins.release(release);
        var draft = Objects.requireNonNull(input.deploymentFactory().apply(runtime));
        if (draft.executionRegistration().isPresent() || draft.question().isPresent()
                || draft.models().size() != input.models().size()
                || !release.modelBindings().keySet().equals(input.models().keySet())
                || draft.tools().size() != release.toolBindings().size()) throw invalid();
        Map<String, ExecutionRegistration.ModelRoute> models = new LinkedHashMap<>();
        for (var entry : release.modelBindings().entrySet()) {
            var actual = draft.models().stream().filter(value -> value.model().modelId().equals(entry.getValue().modelId()))
                    .reduce((a, b) -> { throw invalid(); }).orElseThrow(RegisteredManagedWorkspaceHost::invalid);
            models.put(entry.getKey(), new ExecutionRegistration.ModelRoute(actual.model().provider(),
                    actual.model().modelId(), "sha256:" + actual.implementationDigest()));
        }
        Map<String, ExecutionRegistration.ToolRoute> routes = new LinkedHashMap<>();
        Map<String, ManagedWorkspaceFileAdapter> files = new LinkedHashMap<>();
        Map<String, ManagedWorkspaceCommandAdapter> commands = new LinkedHashMap<>();
        Map<String, ManagedWorkspaceReadAdapter> reads = new LinkedHashMap<>();
        for (var actual : draft.tools()) {
            var declared = release.toolBindings().get(actual.toolName());
            ExecutionRegistration.ToolRoute route;
            if (declared instanceof WorkspaceToolBinding workspace) {
                if (!(release.resourceContracts().get(workspace.resourceSlot()) instanceof WorkspaceResourceContract resource)
                        || !resource.executionDomainRef().equals(config.executionDomainRef())) throw invalid();
                runtime.validateBinding(actual);
                route = new ExecutionRegistration.WorkspaceRoute(actual.toolName(), actual.tool().provider(),
                        "sha256:" + actual.implementationDigest(), workspace.resourceSlot(), workspace.operation(),
                        config.executionDomainRef());
                var materials = new ManagedWorkspaceFileAdapter.Materials() {
                            public void retain(String digest, byte[] bytes) {
                                if (!digest.equals(config.content().put(bytes))) throw invalid();
                            }
                            public byte[] read(String digest) { return config.content().content(digest, RAW); }
                        };
                if (workspace.operation() == WorkspaceToolBinding.Operation.MUTATION) {
                    files.put(actual.toolName(), new ManagedWorkspaceFileAdapter(resources, workspace.resourceSlot(),
                            actual.toolName(), materials, Clock.systemUTC(), config.journalRetention(), FaultInjector.NONE));
                } else {
                    requireCommandCodecs(release);
                    commands.put(actual.toolName(), new ManagedWorkspaceCommandAdapter(resources, workspace.resourceSlot(),
                            actual.toolName(), materials, input.commandConfigurations().get(actual.toolName()),
                            Clock.systemUTC(), config.journalRetention(), FaultInjector.NONE));
                }
            } else if (declared instanceof ReadToolBinding read) {
                if (actual.tool().tool().effectKind() != EffectKind.READ_ONLY || actual.executor() == runtime
                        || actual.reconciler().orElse(null) == runtime) throw invalid();
                var matches = input.readResources().entrySet().stream()
                        .filter(value -> value.getValue().resourceSlot().equals(read.resourceSlot())).toList();
                if (matches.size() != 1) throw invalid();
                if (actual.executor() == runtime.readExecutor()) {
                    runtime.validateReadBinding(actual);
                    requireReadResource(matches.get(0).getValue());
                    if (!read.resourceSlot().equals(ManagedWorkspaceReadAdapter.RESOURCE)
                            || !read.credentialSlot().equals(ManagedWorkspaceReadAdapter.CREDENTIAL)) throw invalid();
                    reads.put(actual.toolName(), new ManagedWorkspaceReadAdapter(resources, actual.toolName(), Clock.systemUTC()));
                }
                route = new ExecutionRegistration.ReadRoute(actual.toolName(), actual.tool().provider(),
                        "sha256:" + actual.implementationDigest(), matches.get(0).getKey());
            } else throw invalid();
            if (routes.putIfAbsent(actual.toolName(), route) != null) throw invalid();
        }
        if (files.isEmpty() && commands.isEmpty()) throw invalid();
        SessionBindingResolver.Prepared.validateBindings(release, input.readResources(), input.models(), input.defaults());
        var registration = new ExecutionRegistration(release.digest(), input.readResources(), input.models(),
                input.defaults(), models, routes);
        registration.validateRelease(release);
        var deployment = draft.withExecutionRegistration(registration);
        var publication = PublishedRelease.of(release.bytes(), input.retainedContent(), deployment);
        var descriptor = config.measured().descriptor();
        var qualified = config.qualifications().requireActive(release.digest(), descriptor.digest(), input.compatibilityRef());
        var compatibility = qualified.compatibility();
        if (!compatibility.digest().equals(input.compatibilityRef())) throw invalid();
        var startup = new RuntimeAttestation(release.digest(), descriptor.digest(), compatibility.digest(),
                "workspace-worker-" + UUID.randomUUID(), Instant.now().truncatedTo(ChronoUnit.MICROS));
        MaterialJoins.runtime(startup, compatibility, descriptor, release);
        var environmentCodec = release.codecs().get(descriptor.environment().codecId());
        if (environmentCodec == null || environmentCodec.encoding() != CodecDescriptor.Encoding.EXACT_BYTES
                || !environmentCodec.schemaId().equals(descriptor.environment().schemaId())
                || environmentCodec.schemaRevision() != descriptor.environment().schemaRevision()) throw invalid();
        Map<String, Blob> evidence = new HashMap<>();
        for (var blob : compatibility.evidence()) if (evidence.putIfAbsent(blob.digest(), blob) != null) throw invalid();
        if (!evidence.keySet().equals(qualified.evidence().keySet())) throw invalid();
        qualified.evidence().forEach((digest, bytes) -> MaterialJoins.verifyBlob(evidence.get(digest), bytes));
        input.retainedContent().forEach((digest, bytes) -> retainRelease(release.digest(), digest, bytes));
        byte[] defaults = content(input.defaults().content().digest(), RAW);
        MaterialJoins.verifyBlob(input.defaults().content(), defaults);
        retainRelease(release.digest(), input.defaults().content().digest(), defaults);
        retainRelease(release.digest(), release.digest(), release.bytes());
        retainRelease(release.digest(), registration.digest(), registration.bytes());
        retainRelease(release.digest(), descriptor.digest(), descriptor.bytes());
        retainRelease(release.digest(), descriptor.environment().content().digest(), config.measured().environmentBytes());
        retainRelease(release.digest(), compatibility.digest(), compatibility.bytes());
        retainRelease(release.digest(), startup.digest(), startup.bytes());
        qualified.evidence().forEach((digest, bytes) -> retainRelease(release.digest(), digest, bytes));
        try (var in = config.content().openArtifact(descriptor.distributionDigest())) {
            long bytes = in.transferTo(java.io.OutputStream.nullOutputStream());
            config.content().retainReleaseArtifact(descriptor.distributionDigest(), bytes, release.digest());
        } catch (IOException unavailable) { throw new IllegalStateException("Workspace runtime distribution unavailable", unavailable); }
        return new Ready(input, publication, deployment, registration,
                new RuntimeEvidence(startup, compatibility, descriptor), Map.copyOf(files), Map.copyOf(commands), Map.copyOf(reads));
    }

    private static void requireCommandCodecs(ReleaseManifest release) {
        if (release.codecs().values().stream().filter(codec ->
                PostgresManagedWorkspaceRuntime.COMMAND_INPUT_SCHEMA.equals(codec.schemaId())
                        && codec.schemaRevision() == 1 && codec.encoding() == CodecDescriptor.Encoding.EXACT_BYTES).count() != 1)
            throw invalid();
        Map<String, String> required = Map.of(ManagedWorkspaceCommandAdapter.ENVIRONMENT_CODEC,
                PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA,
                ManagedWorkspaceCommandAdapter.RUNNER_CODEC, PreparedWorkspaceCommand.CommandSpecification.RUNNER_SCHEMA);
        required.forEach((id, schema) -> {
            var codec = release.codecs().get(id);
            if (codec == null || !schema.equals(codec.schemaId()) || codec.schemaRevision() != 1
                    || codec.encoding() != CodecDescriptor.Encoding.EXACT_BYTES) throw invalid();
        });
    }

    private void retainRelease(String release, String digest, byte[] bytes) {
        if (!digest.equals(config.content().put(bytes))) throw invalid();
        config.content().retainReleaseArtifact(digest, bytes.length, release);
    }

    /** Authenticate original creation outside the Session transaction before historical approval/recovery reads. */
    @Override public CompletionStage<Void> preload(SessionRef original) {
        return resources.resolveRetained(original).thenApply(ignored -> null);
    }
    @Override public ScopeContext sourceScope() { return config.source(); }
    @Override public SecurityAuthority securityAuthority() { return config.security(); }
    @Override public ActorRef executor() { return config.executor(); }
    @Override public Set<String> releaseRefs() { return states().keySet(); }
    @Override public ReleaseManifest publication(String ref) { return exact(ref).input().release(); }
    @Override public void requireCurrentPublication(String ref) { current(exact(ref)); }

    @Override public SessionBindingResolver.Prepared prepareSession(TrustedOwner owner, ReleaseManifest release,
            String definition, EffectiveProfile profile) {
        owner.require(TrustedOwner.Action.CREATE_SESSION);
        var state = exact(release.digest());
        if (!ManagedProfileCapabilities.workspaceOperations(profile)
                || !DurableAgentBindingIdentity.create(state.deployment()).digest().equals(definition)) throw invalid();
        current(state);
        var input = state.input(); Map<String, byte[]> raw = new TreeMap<>();
        for (var blob : SessionBindingResolver.Prepared.requiredBlobs(release)) raw.put(blob.digest(), content(blob.digest(), RAW));
        raw.put(input.defaults().content().digest(), content(input.defaults().content().digest(), RAW));
        input.models().values().forEach(value -> raw.put(value.resolverContractRef(), content(value.resolverContractRef(), RAW)));
        input.readResources().values().forEach(value -> raw.put(value.resolverContractRef(), content(value.resolverContractRef(), RAW)));
        return SessionBindingResolver.Prepared.closed(release, state.registration(), definition, profile,
                input.readResources(), input.models(), input.defaults(), raw.values().stream()
                        .map(bytes -> new SessionBindingResolver.Block(RAW, bytes)).toList());
    }
    @Override public void verifySessionBinding(SessionBinding binding, ExecutionRegistration registration) {
        var state = exact(binding.releaseRef()); registration.validateSessionBinding(binding);
        if (!state.registration().digest().equals(registration.digest())) throw invalid();
        current(state);
    }
    @Override public RuntimeEvidence materializationRuntime(ReleaseManifest release, DurableStepEvidence step, EffectInvocation actual) {
        var state = exact(release.digest()); nativeInvocation(actual, state);
        var registered = state.deployment().runtime();
        if (step.runtimeGeneration() != registered.generation()
                || !step.runtimeCapabilityDigest().equals(registered.capabilityDigest())) throw invalid();
        current(state); return state.runtime();
    }
    @Override public RuntimeEvidence dispatchRuntime(PreparedWorkspaceMutation original, EffectInvocation actual) {
        var state = exact(original.source().releaseRef()); nativeInvocation(actual, state); current(state); return state.runtime();
    }
    @Override public boolean supportsCommands() { return states().values().stream().anyMatch(state -> !state.commands().isEmpty()); }
    @Override public RuntimeEvidence dispatchRuntime(PreparedWorkspaceCommand original, EffectInvocation actual) {
        commandAdapter(original.source(), original.source().resourceBindingId());
        var state = exact(original.source().releaseRef()); nativeInvocation(actual, state); current(state); return state.runtime();
    }
    @Override public WorkspaceTarget prepareWorkspaceTarget(PreparedOperationSource original, String slot) {
        return route(original, slot).operation() == WorkspaceToolBinding.Operation.MUTATION
                ? adapter(original, slot).prepareTarget(original, slot) : commandAdapter(original, slot).prepareTarget(original, slot);
    }
    @Override public WorkspaceTarget originalWorkspaceTarget(PreparedOperationSource original, String slot) {
        return route(original, slot).operation() == WorkspaceToolBinding.Operation.MUTATION
                ? adapter(original, slot).originalTarget(original, slot) : commandAdapter(original, slot).originalTarget(original, slot);
    }
    @Override public PreparedWorkspaceMutation prepareMutation(Preparation original) {
        current(exact(original.source().releaseRef()));
        return adapter(original.source(), original.source().resourceBindingId()).prepare(original);
    }
    @Override public ToolResult executeMutation(VerifiedWorkspaceDispatch<PreparedWorkspaceMutation> dispatch) {
        var original = dispatch.prepared().source(); current(exact(original.releaseRef()));
        return adapter(original, original.resourceBindingId()).execute(dispatch);
    }
    @Override public ToolResult executeRead(VerifiedWorkspaceRead read) {
        var state = exact(read.releaseRef()); current(state);
        if (!state.registration().equals(read.registration())) throw invalid();
        requireReadResource(read.resource());
        var adapter = state.reads().get(read.invocation().toolName());
        if (adapter == null) throw invalid();
        return adapter.execute(read);
    }
    @Override public EffectReconcileOutcome<ToolResult> observeMutation(VerifiedWorkspaceReconciliation<PreparedWorkspaceMutation> original) {
        var source = original.prepared().source();
        return adapter(source, source.resourceBindingId()).observe(original);
    }
    @Override public PreparedWorkspaceCommand prepareCommand(Preparation original) {
        current(exact(original.source().releaseRef()));
        return commandAdapter(original.source(), original.source().resourceBindingId()).prepare(original);
    }
    @Override public ToolResult executeCommand(VerifiedWorkspaceDispatch<PreparedWorkspaceCommand> dispatch) {
        var source = dispatch.prepared().source(); current(exact(source.releaseRef()));
        return commandAdapter(source, source.resourceBindingId()).execute(dispatch);
    }
    @Override public EffectReconcileOutcome<ToolResult> observeCommand(VerifiedWorkspaceReconciliation<PreparedWorkspaceCommand> original) {
        var source = original.prepared().source();
        return commandAdapter(source, source.resourceBindingId()).observe(original);
    }
    @Override public String viewRef(TrustedOwner viewer) { return config.disclosure().viewRef(viewer); }
    @Override public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall original) { return false; }
    @Override public boolean permitsOperation(TrustedOwner viewer, TurnRef turn, PreparedOperation original) {
        if (!turn.equals(original.source().turnRef())
                || !viewer.currentAuthority().test(TrustedOwner.Action.READ)) return false;
        WorkspaceTarget target;
        if (original instanceof PreparedWorkspaceMutation mutation) target = mutation.target();
        else if (original instanceof PreparedWorkspaceCommand command) target = command.target();
        else return false;
        if (!target.equals(originalWorkspaceTarget(original.source(), original.source().resourceBindingId()))) return false;
        return config.disclosure().permitsOperation(viewer, turn, original);
    }
    @Override public Optional<ReadDisclosureBinding> bindRead(ReadDisclosureSource source) {
        var state = exact(source.releaseRef());
        if (!state.reads().containsKey(source.actualBinding().toolName())) return config.disclosure().bindRead(source);
        var registration = source.executionRegistration().orElseThrow(RegisteredManagedWorkspaceHost::invalid);
        var session = source.sessionBinding().orElseThrow(RegisteredManagedWorkspaceHost::invalid);
        if (!state.registration().equals(registration) || !session.sessionRef().equals(source.turnRef().sessionRef())) throw invalid();
        registration.validateSessionBinding(session);
        var route = (ExecutionRegistration.ReadRoute) registration.toolRoutes().get(source.actualBinding().toolName());
        requireReadResource(registration.resourceBindings().get(route.resourceBindingId()));
        // This callback runs under the source transaction: historical() performs no SessionAccess or setup.
        resources.historical(source.turnRef().sessionRef());
        var release = state.input().release();
        var contract = (ReadResourceContract) release.resourceContracts().get(ManagedWorkspaceReadAdapter.RESOURCE);
        return Optional.of(new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, source.turnRef(), release,
                source.actualBinding().toolName(), ManagedWorkspaceReadAdapter.RESOURCE, contract.contract().content().digest(),
                ManagedWorkspaceReadAdapter.CREDENTIAL, Optional.empty(), Optional.empty(), Optional.empty()));
    }
    @Override public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding source) {
        var state = exact(source.releaseRef());
        if (!state.reads().containsKey(source.toolBindingId())) return config.disclosure().permitsRead(viewer, source);
        if (source.kind() != ReadDisclosureBinding.Kind.SESSION_OWNER
                || !source.resourceSlot().equals(ManagedWorkspaceReadAdapter.RESOURCE)
                || !source.credentialSlot().equals(ManagedWorkspaceReadAdapter.CREDENTIAL)
                || !viewer.currentAuthority().test(TrustedOwner.Action.READ)) return false;
        resources.historical(source.turnRef().sessionRef());
        config.access().require(source.turnRef().sessionRef(), WorkspaceAction.READ);
        return config.disclosure().permitsRead(viewer, source);
    }

    private void requireReadResource(ResourceBinding resource) {
        if (resource == null || !resource.resourceSlot().equals(ManagedWorkspaceReadAdapter.RESOURCE)
                || !resource.targetAuthorityId().equals(config.source().authorityId())
                || !resource.tenantId().equals(config.source().tenantId()) || !resource.applicationId().equals(config.source().applicationId())
                || !resource.accountId().equals(ManagedWorkspaceReadAdapter.AUDIENCE)
                || !resource.namespace().equals(config.executionDomainRef().substring(7))
                || !resource.credentialSlot().equals(ManagedWorkspaceReadAdapter.CREDENTIAL)
                || !resource.credentialRef().equals(new CredentialRef(config.source().authorityId(), ManagedWorkspaceReadAdapter.LOGICAL_ACCESS))
                || !resource.audience().equals(ManagedWorkspaceReadAdapter.AUDIENCE)) throw invalid();
    }
    @Override public byte[] content(String digest, String schema) { return config.content().content(digest, schema); }
    @Override public InputStream openArtifact(String digest) { return config.content().openArtifact(digest); }
    @Override public void retainArtifact(String digest, long length, TurnRef owner) { config.content().retainArtifact(digest, length, owner); }

    private ManagedWorkspaceFileAdapter adapter(PreparedOperationSource original, String slot) {
        if (route(original, slot).operation() != WorkspaceToolBinding.Operation.MUTATION) throw invalid();
        var adapter = exact(original.releaseRef()).files().get(original.toolBindingId());
        if (adapter == null) throw invalid(); return adapter;
    }
    private ManagedWorkspaceCommandAdapter commandAdapter(PreparedOperationSource original, String slot) {
        if (route(original, slot).operation() != WorkspaceToolBinding.Operation.COMMAND) throw invalid();
        var adapter = exact(original.releaseRef()).commands().get(original.toolBindingId());
        if (adapter == null) throw invalid(); return adapter;
    }
    private ExecutionRegistration.WorkspaceRoute route(PreparedOperationSource original, String slot) {
        var state = exact(original.releaseRef());
        if (!(state.registration().toolRoutes().get(original.toolBindingId()) instanceof ExecutionRegistration.WorkspaceRoute route)
                || !route.resourceBindingId().equals(slot)) throw invalid();
        return route;
    }
    private void current(Ready state) {
        var previous = state.runtime().compatibility();
        var current = config.qualifications().requireActive(state.input().release().digest(),
                state.runtime().descriptor().digest(), previous.digest());
        if (!previous.equals(current.compatibility())) throw invalid();
    }
    private static void nativeInvocation(EffectInvocation actual, Ready state) {
        if (!"DISPATCH".equals(actual.operation()) || EffectInvocation.current().orElse(null) != actual
                || state.runtime().attestation().observedAt().isAfter(actual.observedBeginInvocationAcceptedAt())) throw invalid();
    }
    private Ready exact(String ref) {
        var state = states().get(WireScalars.digest(ref, "releaseRef"));
        if (state == null) throw new IllegalStateException("Original Workspace Release unavailable"); return state;
    }
    private Map<String, Ready> states() {
        var result = ready;
        if (result == null) throw new IllegalStateException("Workspace Host assembly incomplete"); return result;
    }
    private static Map<String, byte[]> copyContent(Map<String, byte[]> input) {
        Objects.requireNonNull(input); if (input.size() > 4096) throw invalid();
        Map<String, byte[]> result = new LinkedHashMap<>(); long total = 0;
        for (var entry : input.entrySet()) {
            byte[] bytes = Objects.requireNonNull(entry.getValue()); total = Math.addExact(total, bytes.length);
            if (total > 1_073_741_824L) throw invalid();
            result.put(WireScalars.digest(entry.getKey(), "contentRef"), bytes.clone());
        }
        return Collections.unmodifiableMap(result);
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid registered Workspace composition"); }
}
