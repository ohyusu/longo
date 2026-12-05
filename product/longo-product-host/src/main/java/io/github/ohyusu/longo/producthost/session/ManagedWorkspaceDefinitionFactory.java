package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.service.application.release.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Opens one exact published first-party Coding definition. No request can select executable classes. @hidden */
public final class ManagedWorkspaceDefinitionFactory {
    @FunctionalInterface public interface ModelFactory {
        /** Resolves the published logical credential and exact endpoint/options through trusted deployment configuration. */
        ProductModelHandle open(ManagedWorkspaceReleaseSpec.Model model);
    }
    private ManagedWorkspaceDefinitionFactory() {}

    public static Opened open(PreparedRelease publication, String compatibilityRef, OrderedRuntimeArtifacts actual,
            ModelFactory models, Map<String, Function<WorkspaceTarget, ManagedWorkspaceCommandConfiguration>> commandConfigurations) {
        Objects.requireNonNull(publication); Objects.requireNonNull(actual); Objects.requireNonNull(models);
        compatibilityRef = WireScalars.digest(compatibilityRef, "compatibilityRef");
        var spec = ManagedWorkspaceReleaseSpec.read(publication.definitionBytes());
        var commands = Map.copyOf(commandConfigurations);
        if (!commands.keySet().equals(spec.commandsEnabled() ? Set.of("run_command") : Set.of()))
            throw new IllegalArgumentException("Published command tools require exact explicit configuration");
        actual.requireMatches(publication.manifest());
        ProductModelHandle handle = Objects.requireNonNull(models.open(spec.model()));
        try {
            var model = handle.model();
            if (!model.id().equals(spec.model().modelId())) throw new IllegalArgumentException("Published model identity differs");
            // Re-authoring validates the entire fixed application contract, including every actual class artifact,
            // provider declaration, Tool schema, policy and recovery bound. It never publishes or qualifies it.
            var expected = ManagedWorkspaceDefinition.prepare(spec, actual, model.getClass());
            if (!Arrays.equals(expected.manifest().bytes(), publication.manifest().bytes()))
                throw new IllegalArgumentException("Workspace publication differs from its actual definition and runtime");
            var release = publication.manifest(); var declared = release.modelBindings().get(ManagedWorkspaceDefinition.MODEL_BINDING);
            var credential = release.credentialSlots().get(declared.credentialSlot());
            var resolved = new ResolvedModelBinding(ManagedWorkspaceDefinition.MODEL_BINDING, spec.model().endpointUri(),
                    spec.model().endpointAuthorityId(), spec.model().accountId(), declared.credentialSlot(), spec.model().credential(),
                    credential.resolverContract().content().digest(), credential.audience());
            SchemaContent defaults = release.policies().context().configuration();
            var guardedCommands = new HashMap<String, Function<WorkspaceTarget, ManagedWorkspaceCommandConfiguration>>();
            commands.forEach((name, resolver) -> guardedCommands.put(name, target -> {
                if (!target.executionDomainRef().equals(spec.executionDomainRef())) throw new IllegalStateException("Published Workspace domain differs");
                var config = Objects.requireNonNull(resolver.apply(target));
                if (config.shellEnabled() != spec.shellEnabled() || config.maximumDuration().toMillis() != spec.toolTimeoutMillis())
                    throw new IllegalStateException("Published command configuration differs");
                return config;
            }));
            var opened = new Opened(handle);
            var factoryUsed = new AtomicBoolean();
            var readCredential = release.credentialSlots().get(ManagedWorkspaceReadAdapter.CREDENTIAL);
            var readResource = new ResourceBinding(ManagedWorkspaceReadAdapter.RESOURCE, spec.source().authorityId(),
                    spec.source().tenantId(), spec.source().applicationId(), ManagedWorkspaceReadAdapter.AUDIENCE,
                    spec.executionDomainRef().substring(7), ManagedWorkspaceReadAdapter.CREDENTIAL,
                    new CredentialRef(spec.source().authorityId(), ManagedWorkspaceReadAdapter.LOGICAL_ACCESS),
                    readCredential.resolverContract().content().digest(), readCredential.audience());
            opened.registration = new ManagedWorkspaceServiceAssembly.Release(publication, compatibilityRef, defaults,
                    publication.closure().get(defaults.content().digest()), Map.of(ManagedWorkspaceDefinition.MODEL_BINDING, resolved),
                    Map.of(ManagedWorkspaceReadAdapter.RESOURCE, readResource), Map.copyOf(guardedCommands), runtime -> {
                        opened.requireOpen();
                        if (!factoryUsed.compareAndSet(false, true)) throw new IllegalStateException("Workspace model deployment is already assembled");
                        return ManagedWorkspaceDefinition.deployment(spec, model, actual, runtime);
                    });
            return opened;
        } catch (RuntimeException | Error failure) {
            try { handle.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** The launch closes this owner after its service and workers. Every registered model handle is borrowed. */
    public static final class Opened implements AutoCloseable {
        private final ProductModelHandle model;
        private final AtomicBoolean closed = new AtomicBoolean();
        private ManagedWorkspaceServiceAssembly.Release registration;
        private Opened(ProductModelHandle model) { this.model = model; }
        public ManagedWorkspaceServiceAssembly.Release registration() { requireOpen(); return registration; }
        private void requireOpen() { if (closed.get()) throw new IllegalStateException("Workspace definition is closed"); }
        @Override public void close() { if (closed.compareAndSet(false, true)) model.close(); }
        @Override public String toString() { return "OpenedWorkspaceDefinition[redacted]"; }
    }
}
