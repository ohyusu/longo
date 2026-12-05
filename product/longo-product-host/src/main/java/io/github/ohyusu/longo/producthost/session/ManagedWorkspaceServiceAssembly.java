package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.http.SessionRequestAuthenticator;
import io.github.ohyusu.longo.http.ManagementRequestAuthenticator;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.sql.DataSource;

/**
 * Trusted first-party assembly over the existing Managed service lifecycle. This typed seam does
 * not parse deployment files, publish a Release, issue qualification or initialize a Product store.
 * A deployment bootstrap supplies original publications, actual factories and explicit authority. @hidden
 */
public final class ManagedWorkspaceServiceAssembly {
    private ManagedWorkspaceServiceAssembly() {}

    public record Domain(ScopeContext source, String executionScope, DataSource database, byte[] inboxKey,
            String applicationArtifactDigest, PostgresDurableAgentApplication.Settings applicationSettings,
            EffectiveProfile profile, MaterialProtection protection, ControlAuthorization controls,
            InteractionAuthorization interactions, SecurityAuthority security, ActorRef executor,
            TrustedOwner originalOwner, RegisteredManagedWorkspaceHost.CurrentWorkspaceAccess workspaceAccess,
            EffectDisclosure disclosure, Duration journalRetention,
            Consumer<DurableProcessEngineConfig.Builder> engineConfiguration) {
        public Domain {
            Objects.requireNonNull(source); Objects.requireNonNull(executionScope); Objects.requireNonNull(database);
            inboxKey = Objects.requireNonNull(inboxKey).clone(); Objects.requireNonNull(applicationArtifactDigest);
            Objects.requireNonNull(applicationSettings); Objects.requireNonNull(profile); Objects.requireNonNull(protection);
            Objects.requireNonNull(controls); Objects.requireNonNull(interactions); Objects.requireNonNull(security);
            Objects.requireNonNull(executor); Objects.requireNonNull(originalOwner); Objects.requireNonNull(workspaceAccess);
            Objects.requireNonNull(disclosure); Objects.requireNonNull(journalRetention); Objects.requireNonNull(engineConfiguration);
            if (!source.equals(protection.identity().scopeContext()) || !ManagedProfileCapabilities.workspaceOperations(profile))
                throw new IllegalArgumentException("Workspace service requires its original protected source and capability");
        }
        @Override public byte[] inboxKey() { return inboxKey.clone(); }
        @Override public String toString() { return "ManagedWorkspaceDomain[redacted]"; }
    }

    public record RuntimeRegistration(FileRetainedContent content, MeasuredRuntime measured, Path qualificationRegistry,
            Set<ActorRef> qualificationAuthorities) {
        public RuntimeRegistration {
            Objects.requireNonNull(content); Objects.requireNonNull(measured); Objects.requireNonNull(qualificationRegistry);
            qualificationAuthorities = Set.copyOf(qualificationAuthorities);
        }
        @Override public String toString() { return "ManagedWorkspaceRuntimeRegistration[redacted]"; }
    }

    public record Release(PreparedRelease publication, String compatibilityRef, SchemaContent defaults,
            byte[] defaultsBytes, Map<String, ResolvedModelBinding> models, Map<String, ResourceBinding> readResources,
            Map<String, Function<WorkspaceTarget, ManagedWorkspaceCommandConfiguration>> commandConfigurations,
            Function<PostgresManagedWorkspaceRuntime, DurableAgentDeployment> factory) {
        public Release {
            Objects.requireNonNull(publication); Objects.requireNonNull(compatibilityRef); Objects.requireNonNull(defaults);
            defaultsBytes = Objects.requireNonNull(defaultsBytes).clone(); models = Map.copyOf(models);
            readResources = Map.copyOf(readResources); commandConfigurations = Map.copyOf(commandConfigurations);
            Objects.requireNonNull(factory);
            MaterialJoins.verifyBlob(defaults.content(), defaultsBytes);
        }
        public Release(PreparedRelease publication, String compatibilityRef, SchemaContent defaults,
                byte[] defaultsBytes, Map<String, ResolvedModelBinding> models, Map<String, ResourceBinding> readResources,
                Function<PostgresManagedWorkspaceRuntime, DurableAgentDeployment> factory) {
            this(publication, compatibilityRef, defaults, defaultsBytes, models, readResources, Map.of(), factory);
        }
        @Override public byte[] defaultsBytes() { return defaultsBytes.clone(); }
        @Override public String toString() { return "ManagedWorkspaceRelease[redacted]"; }
    }

    /** The caller transfers this explicit owner only when calling create; all other handles remain borrowed. */
    public record Listener(SessionRequestAuthenticator authenticator,
            Optional<ManagementRequestAuthenticator> managementAuthenticator, InetSocketAddress address,
            int workers, int queueCapacity, AutoCloseable ownedResources) {
        public Listener {
            Objects.requireNonNull(authenticator); Objects.requireNonNull(managementAuthenticator);
            Objects.requireNonNull(address); Objects.requireNonNull(ownedResources);
        }
        @Override public String toString() { return "ManagedWorkspaceListener[redacted]"; }
    }

    /** Creates no listener or worker. ManagedServiceMain owns the returned launch and starts only after preload succeeds. */
    public static ManagedServiceLaunch create(Path originalProductConfiguration, Domain domain,
            RuntimeRegistration runtime, List<Release> releases, Listener listener) {
        Objects.requireNonNull(listener);
        var owned = new CloseOnce(listener.ownedResources());
        try {
            Objects.requireNonNull(domain); Objects.requireNonNull(runtime);
            var inputs = List.copyOf(releases);
            var configuration = ManagedProductConfiguration.read(originalProductConfiguration);
            configuration.requireCurrentRegistration();
            if (Runtime.version().feature() < 21
                    || !configuration.worker().homeDirectory().equals(Path.of(System.getProperty("user.home")).toRealPath()))
                throw new IllegalArgumentException("Managed service and worker require the same original JVM home and Java 21+");
            if (!configuration.actor().equals(domain.originalOwner().actor()))
                throw new IllegalArgumentException("Managed original owner actor differs from Product registration");
            if (listener.address().isUnresolved() || listener.address().getPort() != configuration.endpoint().getPort()
                    || !listener.address().getAddress().equals(java.net.InetAddress.getByName(configuration.endpoint().getHost())))
                throw new IllegalArgumentException("Managed listener differs from the original Product endpoint");
            if (inputs.isEmpty() || inputs.stream().noneMatch(value -> value.publication().manifest().digest().equals(configuration.releaseRef())))
                throw new IllegalArgumentException("Managed original default Release is not registered");
            var store = ProductResourceStore.openExisting(configuration.catalogDirectory(), configuration.workspaceRoot(), configuration.modelProfile());
            if (!store.storeId().equals(configuration.storeId())) throw new IllegalArgumentException("Managed original Product store differs");
            var access = new ManagedOriginalSessionAccess(domain.source(), domain.executionScope(),
                    domain.originalOwner(), configuration::requireCurrentRegistration);
            var qualifications = FileRuntimeQualificationReader.open(runtime.qualificationRegistry(), runtime.content(),
                    runtime.qualificationAuthorities(), FileRuntimeQualificationReader.Use.PRODUCTION);
            var hostConfiguration = new RegisteredManagedWorkspaceHost.Configuration(domain.source(), domain.security(),
                    domain.executor(), store, access, configuration.executionDomainRef(), (session, action) -> {
                        configuration.requireCurrentRegistration(); domain.workspaceAccess().require(session, action);
                    }, domain.disclosure(), runtime.content(), runtime.measured(), qualifications, domain.journalRetention());
            var registrations = new ArrayList<RegisteredManagedWorkspaceHost.Registration>();
            for (var input : inputs) {
                if (!runtime.content().put(input.defaultsBytes()).equals(input.defaults().content().digest()))
                    throw new IllegalStateException("Managed original defaults differ");
                registrations.add(new RegisteredManagedWorkspaceHost.Registration(input.publication().manifest(),
                        input.publication().closure(), input.compatibilityRef(), input.defaults(), input.models(),
                        input.readResources(), input.commandConfigurations(), input.factory()));
            }
            var registered = RegisteredManagedWorkspaceHost.create(hostConfiguration, registrations);
            var settings = new SessionContractSettings(domain.profile(), configuration.releaseRef(),
                    domain.protection().identity().storageNamespaceRef(), 16, 1024, 1024, registered.catalog(),
                    domain.controls(), domain.interactions(), registered.runtime(), Optional.of(domain.protection()),
                    registered.runtime(), registered.runtime());
            var managed = ManagedDomain.of(DomainKey.of(domain.source().tenantId(), domain.source().applicationId()),
                    domain.executionScope(), domain.database(), domain.inboxKey(), registered.catalog(),
                    domain.applicationArtifactDigest(), domain.applicationSettings(), settings,
                    domain.engineConfiguration(), registered.runtime())
                    .withReleaseAdmissionPolicy(registered.publications().keySet())
                    .withOriginalSessionAssembly(domain.source(), original -> {
                        access.bind(original);
                        ManagedWorkspacePreload.restore(store, configuration::requireCurrentRegistration, registered.host()::preload);
                    });
            return new ManagedServiceLaunch(List.of(managed), 1, listener.authenticator(), listener.address(),
                    listener.workers(), listener.queueCapacity(), owned, listener.managementAuthenticator());
        } catch (Exception | Error failure) {
            try { owned.close(); } catch (Exception | Error cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Managed Workspace service assembly unavailable", failure);
        }
    }

    private static final class CloseOnce implements AutoCloseable {
        private final AutoCloseable resources;
        private boolean started, finished;
        private Throwable failure;
        private CloseOnce(AutoCloseable resources) { this.resources = resources; }
        @Override public synchronized void close() throws Exception {
            if (started) {
                if (!finished || failure != null) throw new IllegalStateException("Managed resource cleanup is unconfirmed", failure);
                return;
            }
            started = true;
            try { resources.close(); }
            catch (Exception | Error problem) { failure = problem; throw problem; }
            finally { finished = true; }
        }
    }
}
