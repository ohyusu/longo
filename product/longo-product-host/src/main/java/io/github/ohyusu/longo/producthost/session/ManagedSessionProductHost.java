package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.task.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Production same-host Managed facade. The configured service retains Session and execution ownership. */
public final class ManagedSessionProductHost implements CodeProductHost {
    private final ProductSessionCodeHost delegate;
    private final ManagedWorkspacePreparation resources;
    private final AtomicBoolean closed = new AtomicBoolean();

    public ManagedSessionProductHost() {
        this(configuration());
    }

    ManagedSessionProductHost(ManagedProductConfiguration configuration) {
        if (Runtime.version().feature() < 21) throw new IllegalArgumentException("Managed Product requires Java 21 or later");
        configuration.requireCurrentRegistration();
        try {
            if (!configuration.worker().homeDirectory().equals(java.nio.file.Path.of(System.getProperty("user.home")).toRealPath()))
                throw new IllegalArgumentException("Managed worker home must equal this JVM user.home; set it at process launch");
        } catch (IOException unavailable) { throw new IllegalStateException("Managed process home unavailable", unavailable); }
        var store = ProductResourceStore.openExisting(configuration.catalogDirectory(), configuration.workspaceRoot(), configuration.modelProfile());
        if (!store.storeId().equals(configuration.storeId())) throw new IllegalArgumentException("Managed original catalog identity differs");
        AgentClient client = AgentClient.open(configuration.clientOptions());
        ManagedWorkspacePreparation created = null;
        try {
            created = new ManagedWorkspacePreparation(configuration, store, client, client::close);
            var assembly = ProductSessionAssembly.managed(client, configuration.actor(), configuration.releaseRef(), store,
                    created::requireSubmit).withCreationAccepted(created);
            var worker=configuration.worker();
            var workspace=new ManagedSessionWorkspaceService(store,client,configuration.executionDomainRef(),configuration.workspaceRoot(),
                    (session,action)->configuration.requireCurrentRegistration(),
                    new ProductManagedDeliveryService.WorkerConfiguration(worker.jdkHome(),worker.classpath(),worker.homeDirectory()),
                    reviewEvidence(store,configuration.workspaceRoot()),
                    new ManagedTargetWorkspaceFactory(configuration));
            delegate = new ProductSessionCodeHost(assembly,workspace);
            resources = created;
            resources.recover(assembly);
        } catch (RuntimeException | IOException failure) {
            if (created == null) client.close(); else created.close();
            throw new IllegalStateException("Managed Product assembly unavailable", failure);
        }
    }

    @Override public Optional<CodeSessionAuthority> sessionAuthority() { return delegate.sessionAuthority(); }
    @Override public boolean supportsRunInputControls() { return false; }
    @Override public CodeTask open(CodeTaskRequest request) { return delegate.open(request); }
    @Override public void close() {
        if (closed.compareAndSet(false, true)) { delegate.close(); resources.close(); }
    }
    static ProductRunEvidenceStore reviewEvidence(ProductResourceStore store,Path workspace) {
        // The resource store already owns the evidence component; no ordinary catalog root entry may be added.
        return new ProductRunEvidenceStore(store.resourceDataDirectory().resolve("evidence"),workspace);
    }
    private static ManagedProductConfiguration configuration() {
        try { return ManagedProductConfiguration.fromEnvironment(System.getenv()); }
        catch (IOException failure) { throw new IllegalStateException("Managed Product configuration unavailable", failure); }
    }
}
