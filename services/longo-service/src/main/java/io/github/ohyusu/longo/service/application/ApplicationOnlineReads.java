package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.ManagedExecutionHost;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.durable.session.*;
import java.time.Instant;
import java.util.*;
import static io.github.ohyusu.longo.service.application.ManagedApplicationFactory.*;

/** Exact published READ adapters over the existing source, selection and disclosure authorities. */
final class ApplicationOnlineReads implements ManagedApplications.OnlineReadAccess {
    private final Map<String, ApplicationPublication.Opened> applications;
    private final ApplicationAuth auth;
    private final EffectDisclosure publishedReads;

    ApplicationOnlineReads(List<ApplicationPublication.Opened> opened, ApplicationAuth auth) {
        this.auth = Objects.requireNonNull(auth);
        Map<String, ApplicationPublication.Opened> exact = new TreeMap<>();
        Set<EffectDisclosure.OwnerReadGrant> staticGrants = new HashSet<>();
        for (var application : opened) {
            if (exact.putIfAbsent(application.publication().releaseRef(), application) != null)
                throw invalid();
            staticGrants.addAll(application.grants());
        }
        if (exact.isEmpty() || exact.size() > 128) throw invalid();
        this.applications = Collections.unmodifiableMap(exact);
        this.publishedReads = staticGrants.isEmpty() ? EffectDisclosure.DENY : EffectDisclosure.ownerAuthorizedReads(staticGrants);
    }

    @Override public void requireCurrent(ManagedExecutionHost.ReadInvocation source) {
        var application = application(source.original().releaseRef());
        registration(application).validateSessionBinding(source.binding());
        if (auth.currentOwner(source.actor(), source.ownerBindingRef())
                .filter(owner -> owner.permissions().contains(io.github.ohyusu.longo.http.SessionPrincipal.Permission.READ))
                .isEmpty()) throw forbidden();
        // A fixed application declares the complete scopes needed for its task. This is not row-level authorization.
        for (Resource resource : readResources(application)) {
            if (resource.onlineTarget().isEmpty()) continue;
            TargetResource target = target(application, resource);
            if (!auth.permitsRead(source.actor(), source.ownerBindingRef(), target)) throw forbidden();
        }
    }

    @Override public ToolResult dispatch(ManagedExecutionHost.ReadInvocation source, DurableToolBinding actual,
            ToolInvocation invocation, DurableEffectContext attempt) {
        requireCurrent(source);
        var application = application(source.original().releaseRef());
        DurableToolBinding expected = application.deployment().tools().stream()
                .filter(tool -> tool.toolName().equals(invocation.toolName())).findFirst().orElseThrow(ApplicationOnlineReads::invalid);
        if (!expected.equals(actual) || actual.tool().tool().effectKind() != EffectKind.READ_ONLY
                || !invocation.runId().value().equals(source.original().runId())) throw invalid();
        var declaration = application.description().tools().stream()
                .filter(tool -> tool.spec().name().equals(actual.toolName())).findFirst().orElse(null);
        // The first-party Child collection binding has its own source and dispatch authority.
        if (declaration == null || ApplicationPublication.resource(application.description(), declaration.resourceId()).onlineTarget().isEmpty())
            return actual.executor().execute(invocation, attempt);
        Resource resource = ApplicationPublication.resource(application.description(), declaration.resourceId());
        var reader = application.instance().onlineReaders().get(actual.toolName());
        if (reader == null) throw invalid();
        if (!Instant.now().isBefore(attempt.deadline()))
            throw new io.github.ohyusu.longo.api.tool.ToolExecutionException(
                    io.github.ohyusu.longo.api.tool.ToolFailureKind.UNKNOWN, "read.deadline", "Read deadline elapsed");
        Thread invocationThread = Thread.currentThread();
        var request = new OnlineReadRequest(source.actor(), source.ownerBindingRef(), source.original().turnRef(),
                target(application, resource), invocation);
        // Do not discard an observed late result here. Native receipt retention precedes the separate selection veto.
        return Objects.requireNonNull(reader.read(request, new ToolExecutionContext(attempt.deadline(),
                () -> invocationThread.isInterrupted() || !Instant.now().isBefore(attempt.deadline()))));
    }

    @Override public String viewRef(TrustedOwner viewer) {
        Objects.requireNonNull(viewer).require(TrustedOwner.Action.READ);
        var grants = new ArrayList<Map<String,Object>>();
        for (var entry : applications.entrySet()) {
            var application = entry.getValue();
            readResources(application).stream().filter(resource -> resource.onlineTarget().isPresent())
                    .sorted(Comparator.comparing(Resource::id)).forEach(resource -> grants.add(Map.of(
                            "releaseRef", entry.getKey(), "resourceId", resource.id(),
                            "permitted", auth.permitsRead(viewer.actor(), viewer.ownerBindingRef(), target(application, resource)))));
        }
        return InternalMaterialCodec.encode(Map.of("schema", "cfa.online-read-disclosure-view/1", "ownerBindingRef", viewer.ownerBindingRef(),
                "publishedReads", publishedReads.viewRef(viewer), "resources", grants), 1_048_576).digest();
    }

    @Override public boolean permits(TrustedOwner viewer, TurnRef exactTurn, PreparedCall original) { return false; }

    @Override public Optional<ReadDisclosureBinding> bindRead(ReadDisclosureSource source) {
        var application = applications.get(Objects.requireNonNull(source).releaseRef());
        if (application == null) return Optional.empty();
        var declaration = application.description().tools().stream()
                .filter(tool -> tool.spec().name().equals(source.actualBinding().toolName())).findFirst().orElse(null);
        if (declaration == null || ApplicationPublication.resource(application.description(), declaration.resourceId()).onlineTarget().isEmpty())
            return publishedReads.bindRead(source);
        if (!application.deployment().tools().contains(source.actualBinding())
                || source.actualBinding().tool().tool().effectKind() != EffectKind.READ_ONLY) throw invalid();
        SessionBinding session = source.sessionBinding().orElseThrow(ApplicationOnlineReads::invalid);
        ExecutionRegistration registration = source.executionRegistration().orElseThrow(ApplicationOnlineReads::invalid);
        if (!registration.equals(registration(application))) throw invalid();
        registration.validateSessionBinding(session);
        ReleaseManifest release = release(application);
        ReadResourceContract contract = (ReadResourceContract) release.resourceContracts().get(declaration.resourceId());
        return Optional.of(new ReadDisclosureBinding(ReadDisclosureBinding.Kind.TARGET_RESOURCE, source.turnRef(), release,
                declaration.spec().name(), declaration.resourceId(), contract.contract().content().digest(), contract.credentialSlot(),
                Optional.of(session), Optional.of(declaration.resourceId()),
                Optional.of(target(application, ApplicationPublication.resource(application.description(), declaration.resourceId())))));
    }

    @Override public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
        if (!Objects.requireNonNull(viewer).currentAuthority().test(TrustedOwner.Action.READ)) return false;
        Objects.requireNonNull(original);
        if (original.kind() == ReadDisclosureBinding.Kind.SESSION_OWNER) return publishedReads.permitsRead(viewer, original);
        var application = applications.get(original.releaseRef());
        if (application == null) return false;
        var declaration = application.description().tools().stream()
                .filter(tool -> tool.spec().name().equals(original.toolBindingId())).findFirst().orElse(null);
        if (declaration == null || !declaration.resourceId().equals(original.resourceSlot())) return false;
        Resource resource = ApplicationPublication.resource(application.description(), declaration.resourceId());
        if (resource.onlineTarget().isEmpty() || !original.target().orElseThrow().equals(target(application, resource))) return false;
        registration(application).validateSessionBinding(original.sessionBinding().orElseThrow());
        return auth.permitsRead(viewer.actor(), viewer.ownerBindingRef(), original.target().orElseThrow());
    }

    private ApplicationPublication.Opened application(String releaseRef) {
        var value = applications.get(releaseRef); if (value == null) throw invalid(); return value;
    }
    private static ExecutionRegistration registration(ApplicationPublication.Opened application) {
        return application.deployment().executionRegistration().orElseThrow(ApplicationOnlineReads::invalid);
    }
    private static ReleaseManifest release(ApplicationPublication.Opened application) {
        return ReleaseManifest.read(application.publication().manifest(), application.publication().releaseRef());
    }
    private static List<Resource> readResources(ApplicationPublication.Opened application) {
        return application.description().tools().stream().map(ReadTool::resourceId).distinct().sorted()
                .map(id -> ApplicationPublication.resource(application.description(), id)).toList();
    }
    static TargetResource target(ApplicationPublication.Opened application, Resource resource) {
        var target = resource.onlineTarget().orElseThrow(ApplicationOnlineReads::invalid);
        return new TargetResource(target.authorityId(), application.scope().tenantId(), application.scope().applicationId(),
                target.accountId(), target.namespace(), target.kind(), target.resourceId());
    }
    private static DurableAgentManagedRuntime.ExecutionRefused forbidden() {
        return new DurableAgentManagedRuntime.ExecutionRefused("read.resource-forbidden");
    }
    private static IllegalStateException invalid() { return new IllegalStateException("Original online READ binding is unavailable or inconsistent"); }
}
