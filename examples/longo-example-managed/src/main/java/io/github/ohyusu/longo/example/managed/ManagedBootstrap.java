package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.service.*;
import java.nio.file.*;
import java.util.*;
import static io.github.ohyusu.longo.example.managed.ManagedConfiguration.*;

/**
 * Fixed first-party reference assembly for the packaged read and orders applications.
 */
public final class ManagedBootstrap implements ManagedServiceBootstrap {
    public ManagedBootstrap() {
    }

    @Override
    public ManagedServiceLaunch create(Path file) {
        List<AutoCloseable> resources = new ArrayList<>();
        try {
            var config = new ManagedConfiguration(file);
            var auth = new ManagedAuth(config);
            var actual = OrderedRuntimeArtifacts.capture();
            var source = config.source();
            var protection = config.protection(config.fields.get("material"), config.scope);
            String execution = text(config.fields, "executionScope");
            String defaultRef = text(config.fields, "defaultReleaseRef");
            List<PreparedRelease> prepared = new ArrayList<>();
            Map<String, String> modelSecrets = new HashMap<>(), compatibility = new HashMap<>();
            for (var element : config.releases()) {
                var value = object(element, Set.of("bundle", "modelSecret"),
                        config.application.equals("orders") ? Set.of("compatibilityRef") : Set.of());
                var release = PreparedRelease.load(config.path(text(value, "bundle")));
                actual.requireMatches(release.manifest());
                String ref = release.manifest().digest();
                if (modelSecrets.putIfAbsent(ref, config.secret(value.get("modelSecret"))) != null) {
                    throw invalid();
                }
                if (config.application.equals("orders")) {
                    compatibility.put(ref, text(value, "compatibilityRef"));
                }
                prepared.add(release);
            }
            if (!modelSecrets.containsKey(defaultRef)) {
                throw invalid();
            }
            Path state = config.state();
            PostgresManagedRuntime runtime;
            ManagedReleaseCatalog catalog;
            EffectDisclosure disclosure;
            InteractionMaterialResolver interactions;
            if (config.application.equals("read")) {
                List<PublishedRelease> publications = new ArrayList<>();
                Set<EffectDisclosure.OwnerReadGrant> grants = new HashSet<>();
                for (PreparedRelease release : prepared) {
                    if (!ReadReleaseSpec.read(release.definitionBytes()).source().equals(config.scope)) {
                        throw invalid();
                    }
                    var definition = ReadDefinition.open(release, actual, modelSecrets.get(release.manifest().digest()));
                    resources.add(definition);
                    publications.add(definition.publication());
                    grants.addAll(definition.disclosureGrants());
                }
                var registered = RegisteredManagedExecutionHost.create(publications);
                runtime = registered.runtime();
                catalog = registered.catalog();
                disclosure = EffectDisclosure.ownerAuthorizedReads(grants);
                interactions = InteractionMaterialResolver.UNAVAILABLE;
            } else {
                var orders = object(config.fields.get("orders"),
                        Set.of("target", "targetDeployment", "targetMaterial", "executor", "security",
                                "qualificationRegistry", "qualificationAuthorities"), Set.of());
                var targetDb = database(orders.get("target"), config.base);
                var targetDeployment = deployment(orders.get("targetDeployment"));
                var first = OrdersReleaseSpec.read(prepared.get(0).definitionBytes());
                if (!first.source().equals(config.scope) || first.target().equals(config.scope)) {
                    throw invalid();
                }
                var targetProtection = config.protection(orders.get("targetMaterial"), first.target());
                if (targetProtection
                    .identity()
                    .storageNamespaceRef()
                    .equals(protection.identity().storageNamespaceRef())) {
                    throw invalid();
                }
                var target = new PostgresRefundAuthority(targetDb, first.target(), first.accountId(),
                        config.scope.authorityId(),
                        new PostgresRefundAuthority.TargetAccess(OrdersDefinition.RESOURCE_NAMESPACE,
                                OrdersDefinition.REFUND_CREDENTIAL, first.targetBroker().authorityId(),
                                first.targetBroker().logicalId(), OrdersDefinition.REFUND_AUDIENCE), targetProtection,
                        10, targetDeployment);
                var executor = materialActor(orders.get("executor"));
                var securityFields = object(orders.get("security"), Set.of("authorityId", "realmId"), Set.of());
                var security =
                        new SecurityAuthority(text(securityFields, "authorityId"), text(securityFields, "realmId"));
                Path contentPath = subdirectory(state, "content"), pins = subdirectory(state, "pins");
                var content = FileRetainedContent.open(contentPath, pins);
                var measured = MeasuredRuntime.capture(contentPath, OrdersDefinition.RUNTIME_ENVIRONMENT_SCHEMA,
                        OrdersDefinition.RUNTIME_ENVIRONMENT_CODEC, List.of());
                Set<ActorRef> authorities = new HashSet<>();
                for (var actor : array(orders.get("qualificationAuthorities"), 1, 64)) {
                    if (!authorities.add(materialActor(actor))) {
                        throw invalid();
                    }
                }
                var qualifications = FileRuntimeQualificationReader.open(config.path(
                                text(orders, "qualificationRegistry")), content, authorities,
                        FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
                List<RegisteredManagedRefundHost.Registration> registrations = new ArrayList<>();
                for (PreparedRelease release : prepared) {
                    var spec = OrdersReleaseSpec.read(release.definitionBytes());
                    if (!spec.source().equals(config.scope) || !spec.target().equals(first.target())
                            || !spec.accountId().equals(first.accountId())
                            || !spec.targetBroker().equals(first.targetBroker())) {
                        throw invalid();
                    }
                    var definition = OrdersDefinition.open(release, actual, targetDb, target, targetDeployment, executor,
                            security, content, measured, qualifications, compatibility.get(release.manifest().digest()),
                            modelSecrets.get(release.manifest().digest()));
                    resources.add(definition);
                    registrations.add(definition.registration());
                }
                var registered = RegisteredManagedRefundHost.create(target, registrations);
                runtime = registered.runtime();
                catalog = registered.catalog();
                disclosure = registered.runtime();
                interactions = registered.runtime();
            }
            var profile = ManagedPreviewProfile.create(config.application, execution);
            var settings = new SessionContractSettings(profile, defaultRef, protection
                        .identity()
                        .storageNamespaceRef(), 16, 1024, 1024, catalog, auth.controls(), auth.interactions(),
                    interactions, Optional.of(protection), disclosure, runtime);
            var domain = ManagedDomain
                .of(DomainKey.of(config.scope.tenantId(), config.scope.applicationId()), execution, source,
                        key(config.secret(config.fields.get("inboxKey"))), catalog,
                        actual.artifact(ManagedServiceMain.class).content().digest().substring(7),
                        PostgresDurableAgentApplication.Settings.defaults(), settings, builder -> {}, runtime)
                .withReleaseAdmissionPolicy(modelSecrets.keySet());
            var owned = List.copyOf(resources);
            var launch = new ManagedServiceLaunch(List.of(domain), 1, auth.business(), config.listen(), 16, 128, () -> close(
                    owned))
                .withManagementAuthenticator(auth.management());
            System.out.println("MODE PREVIEW; production qualification NOT_EVALUATED");
            return launch;
        } catch (Exception failure) {
            try {
                close(resources);
            } catch (Exception ignored) {
                /* Sanitized below; all resource closes were attempted. */
            }
            throw new IllegalStateException("Managed starter assembly failed");
        }
    }

    private static Path subdirectory(Path root, String name) throws Exception {
        Path path = root.resolve(name);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(path);
        }
        return ManagedFiles.directory(path);
    }

    private static void close(List<AutoCloseable> resources) throws Exception {
        Exception failure = null;
        for (int i = resources.size() - 1; i >= 0; i--) {
            try {
                resources.get(i).close();
            } catch (Exception problem) {
                if (failure == null) {
                    failure = problem;
                }
            }
        }
        if (failure != null) {
            throw new IllegalStateException("Managed starter resource cleanup failed");
        }
    }
}
