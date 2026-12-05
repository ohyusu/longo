package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import static io.github.ohyusu.longo.service.application.ApplicationConfiguration.*;
import static io.github.ohyusu.longo.service.application.ManagedApplicationFactory.*;

/**
 * Public preparation and process launcher for explicitly supplied, trusted Managed applications.
 * READ and approved business WRITE use the same publication, Session authority and CF execution runtime.
 * Preview launch grants no qualification; business assembly requires an independent ACTIVE qualification.
 *
 * <p>A user application supplies its factory directly from its own main method. No command,
 * definition, network request or host config can name an arbitrary factory class to load.</p>
 */
public final class ManagedApplications {
    private ManagedApplications() {}

    /** Immutable prepared bytes, not publication authority or a running application. */
    public static final class Prepared {
        private final PreparedRelease original;
        private final String schema;
        private final byte[] definition;
        private Prepared(PreparedRelease original, String schema, byte[] definition) {
            this.original = original; this.schema = schema; this.definition = definition.clone();
        }
        /** @return exact immutable Release digest */
        public String releaseRef() { return original.manifest().digest(); }
        /** @return the application's original versioned definition schema */
        public String definitionSchema() { return schema; }
        /** @return a copy of the original application bytes */
        public byte[] definitionBytes() { return definition.clone(); }
        /**
         * Writes a new bundle only. Existing destinations are never overwritten.
         * @param newDirectory new bundle directory beneath an existing parent
         * @throws IOException if bytes cannot be installed
         */
        public void write(Path newDirectory) throws IOException { original.write(newDirectory); }
        @Override public String toString() { return "Prepared[releaseRef=" + releaseRef() + "]"; }
    }

    /**
     * Prepares exact Release bytes from the complete current ordered JAR classpath.
     * Calls describe, never open, and cannot resolve credentials or grant production qualification.
     * @param factory explicit trusted application factory
     * @param originalDefinition original bounded application data
     * @return prepared immutable bundle
     * @throws IOException if the current artifact closure cannot be observed
     */
    public static Prepared prepare(ManagedApplicationFactory factory, byte[] originalDefinition) throws IOException {
        Objects.requireNonNull(factory);
        PreparedRelease release = ApplicationPublication.prepare(factory, originalDefinition, OrderedRuntimeArtifacts.capture());
        return new Prepared(release, factory.definitionSchema(), ApplicationPublication.definition(release, factory));
    }

    /**
     * Prepares a fixed reviewed declarative Skill closure. This does not qualify or execute it.
     * @param factory trusted application author
     * @param originalDefinition exact original application bytes
     * @param skills fixed independently authored snapshot and review
     * @return immutable prepared bundle
     * @throws IOException if actual classpath cannot be measured
     */
    public static Prepared prepare(ManagedApplicationFactory factory, byte[] originalDefinition,
            SkillPublicationInputs skills) throws IOException {
        PreparedRelease release=ApplicationPublication.prepare(Objects.requireNonNull(factory),originalDefinition,
                OrderedRuntimeArtifacts.capture(),Objects.requireNonNull(skills));
        return new Prepared(release,factory.definitionSchema(),ApplicationPublication.definition(release,factory));
    }

    /**
     * Prepares the fixed native Context graph with the application's original READ deployment.
     * The Host must separately bind Retrieval sources and an explicit compatible Session profile;
     * graph preparation grants neither source access nor runtime qualification.
     * @param factory explicit trusted application factory
     * @param originalDefinition original bounded application data
     * @return exact immutable bundle containing the Context graph
     * @throws IOException if the current artifact closure cannot be observed
     */
    public static Prepared prepareContext(ManagedApplicationFactory factory, byte[] originalDefinition)
            throws IOException {
        PreparedRelease release = ApplicationPublication.prepareContext(Objects.requireNonNull(factory),
                originalDefinition, OrderedRuntimeArtifacts.capture(), Optional.empty());
        return new Prepared(release, factory.definitionSchema(), ApplicationPublication.definition(release, factory));
    }

    /**
     * Prepares the fixed Context graph with the original reviewed Skill materials, without qualifying execution.
     * @param factory explicit trusted application factory
     * @param originalDefinition original bounded application data
     * @param skills fixed independently authored snapshot and review
     * @return exact immutable bundle containing both original materials and the Context graph
     * @throws IOException if the current artifact closure cannot be observed
     */
    public static Prepared prepareContext(ManagedApplicationFactory factory, byte[] originalDefinition,
            SkillPublicationInputs skills) throws IOException {
        PreparedRelease release = ApplicationPublication.prepareContext(Objects.requireNonNull(factory),
                originalDefinition, OrderedRuntimeArtifacts.capture(), Optional.of(Objects.requireNonNull(skills)));
        return new Prepared(release, factory.definitionSchema(), ApplicationPublication.definition(release, factory));
    }

    /**
     * Prepares explicit Summary accounting and the fixed Context graph. The factory declaration
     * and full execution binding must match when opened; this grants no runtime qualification.
     */
    public static Prepared prepareSummary(ManagedApplicationFactory factory,byte[] originalDefinition)throws IOException{
        PreparedRelease release=ApplicationPublication.prepareSummary(Objects.requireNonNull(factory),originalDefinition,
                OrderedRuntimeArtifacts.capture(),Optional.empty());
        return new Prepared(release,factory.definitionSchema(),ApplicationPublication.definition(release,factory));
    }
    /** Prepares explicit Summary accounting with the exact supplied reviewed Skill materials. */
    public static Prepared prepareSummary(ManagedApplicationFactory factory,byte[] originalDefinition,
            SkillPublicationInputs skills)throws IOException{
        PreparedRelease release=ApplicationPublication.prepareSummary(Objects.requireNonNull(factory),originalDefinition,
                OrderedRuntimeArtifacts.capture(),Optional.of(Objects.requireNonNull(skills)));
        return new Prepared(release,factory.definitionSchema(),ApplicationPublication.definition(release,factory));
    }

    /**
     * Prepares the fixed managed graph with only its Child controller enabled. The complete
     * original READ Agent is validated before the first-party collection declaration is attached
     * when opened. Original child authority, targets and current permissions must be bound by the
     * Host separately; preparation grants none of them and enables no Context, Summary or Memory.
     * @param factory explicit trusted application factory
     * @param originalDefinition exact original bounded application bytes
     * @return immutable version-three bundle with the original native Child collection contract
     * @throws IOException if the complete ordered runtime artifacts cannot be measured
     */
    public static Prepared prepareChildren(ManagedApplicationFactory factory,byte[] originalDefinition)throws IOException{
        PreparedRelease release=ApplicationPublication.prepareChildren(Objects.requireNonNull(factory),originalDefinition,
                OrderedRuntimeArtifacts.capture());
        return new Prepared(release,factory.definitionSchema(),ApplicationPublication.definition(release,factory));
    }

    /** An opened actual deployment. The caller closes it after all workers and readers have stopped. */
    public static final class Opened implements AutoCloseable {
        private final ApplicationPublication.Opened original;
        private Opened(ApplicationPublication.Opened original) { this.original=original; }
        /** @return actual immutable publication; no qualification is granted */
        public PublishedRelease publication() { return original.publication(); }
        /** @return exact owner READ grants */
        public List<EffectDisclosure.OwnerReadGrant> ownerReadGrants() { return original.grants(); }
        /** @throws Exception if actual application resource shutdown is unconfirmed */
        @Override public void close() throws Exception { original.close(); }
    }

    /** The same borrowed original READ adapter serves execution checks and historical disclosure. */
    public interface OnlineReadAccess extends io.github.ohyusu.longo.durable.postgres.ManagedExecutionHost.ReadAccess,
            EffectDisclosure { }

    /**
     * Binds current enterprise authority to exact already-opened publications for an independently
     * qualified Host. Pass this same value to createReviewedWithOnlineReads and SessionContractSettings.
     * It starts no service, grants no qualification, and owns none of the borrowed applications.
     * Original factory code, targets and reader routes remain frozen by each publication's artifact closure.
     * @param opened exact original application handles, all in one source protection domain
     * @param access current enterprise identity/resource callbacks
     * @return one adapter over the original source and result-adoption authorities
     */
    public static OnlineReadAccess onlineAccess(List<Opened> opened, ManagedApplicationAccess access) {
        List<Opened> applications = List.copyOf(Objects.requireNonNull(opened));
        if (applications.isEmpty() || applications.size() > 128) throw invalid();
        ScopeContext scope = applications.get(0).original.scope();
        if (applications.stream().anyMatch(value -> !scope.equals(value.original.scope()))) throw invalid();
        return new ApplicationOnlineReads(applications.stream().map(value -> value.original).toList(),
                new ApplicationAuth(scope, Objects.requireNonNull(access)));
    }

    /**
     * Assembles original READ and business WRITE instances using the existing registered domain.
     * No worker starts and no qualification is issued. The caller owns the application handles,
     * current business permissions, independent qualification reader and durable retained content.
     */
    public static RegisteredManagedExecutionHost.Assembly businessAssembly(List<Opened> opened, String domainRef,
            io.github.ohyusu.longo.durable.postgres.MeasuredRuntime measured,
            io.github.ohyusu.longo.durable.postgres.RuntimeQualificationReader qualifications,
            Map<String,String> compatibilityRefs, Map<String,String> deploymentEvidenceRefs,
            io.github.ohyusu.longo.durable.material.SecurityAuthority security,
            io.github.ohyusu.longo.durable.material.ActorRef executor,
            io.github.ohyusu.longo.durable.postgres.RetainedContent retained,
            ManagedApplicationAccess access) {
        var applications = List.copyOf(opened);
        if (applications.isEmpty() || applications.size() > 128) throw invalid();
        var scope = applications.get(0).original.scope();
        var reads = onlineAccess(applications, access);
        return RegisteredManagedExecutionHost.createBusiness(applications.stream().map(Opened::publication).toList(),
                domainRef, scope, measured, qualifications, compatibilityRefs, deploymentEvidenceRefs,
                new RegisteredManagedExecutionHost.BusinessAuthority(security, executor, retained, reads), reads);
    }

    /**
     * Resolves the original adapter and frozen preparation for the existing Operations facade.
     *
     * <p>The target lookup performs no new business write. A verified permanent receipt may be retained
     * as immutable Longo material before its referenced Tool result is returned. Current management and
     * resource authority still govern result confirmation separately; denial does not undo retained facts.</p>
     *
     * <p>The requested timeout starts when the resolved query is invoked, after original metadata lookup.
     * It is passed to the trusted adapter and does not bound Longo retention or response delivery. The adapter
     * and its Host own finite connection, network and statement I/O timeouts; this factory supplies no
     * asynchronous interruption or end-to-end wall-clock guarantee.</p>
     *
     * @param assembly original registered business Host and runtime
     * @param timeout positive requested target-query interval, at most one minute
     * @return proof resolver for the original frozen binding, with no latest-version fallback
     */
    public static io.github.ohyusu.longo.service.operations.DurableAgentOperations.ProofResolver businessProofs(
            RegisteredManagedExecutionHost.Assembly assembly, java.time.Duration timeout) {
        if (!(Objects.requireNonNull(assembly).runtime() instanceof io.github.ohyusu.longo.durable.postgres.PostgresManagedBusinessRuntime original))
            throw invalid();
        var scope = assembly.host().sourceScope();
        var expectedDomain = DomainKey.of(scope.tenantId(), scope.applicationId());
        return (domain, inspection) -> {
            if (!expectedDomain.equals(domain)) throw invalid();
            var receipt = original.inspectReceipt(inspection, timeout);
            return new io.github.ohyusu.longo.service.operations.DurableAgentOperations.BoundProofQuery(
                    inspection.bindingDigest(), receipt.operation(), receipt.query());
        };
    }

    /**
     * Opens exact retained bytes using a trusted factory. Restored packages are owned by the returned handle.
     * @param prepared original validated bundle
     * @param factory trusted actual factory
     * @param credentials current Host credential resolver
     * @param scope source protection domain
     * @return actual deployment requiring separate trusted qualification
     * @throws IOException if current classpath cannot be measured
     */
    public static Opened open(Prepared prepared,ManagedApplicationFactory factory,Credentials credentials,
            ScopeContext scope) throws IOException {
        return new Opened(ApplicationPublication.open(Objects.requireNonNull(prepared).original,
                Objects.requireNonNull(factory),OrderedRuntimeArtifacts.capture(),credentials,scope));
    }

    /**
     * Loads and validates a bundle against this exact installed factory and artifact closure without opening resources.
     * @param factory explicit trusted factory
     * @param directory original bundle directory
     * @return validated prepared bundle
     * @throws IOException if required files are unavailable
     */
    public static Prepared load(ManagedApplicationFactory factory, Path directory) throws IOException {
        OrderedRuntimeArtifacts actual = OrderedRuntimeArtifacts.capture();
        PreparedRelease original = PreparedRelease.load(directory);
        actual.requireMatches(original.manifest());
        byte[] definition = ApplicationPublication.definition(original, factory);
        PreparedRelease expected = ApplicationPublication.recreate(original, factory, actual);
        if (!Arrays.equals(expected.manifest().bytes(), original.manifest().bytes())) throw invalid();
        return new Prepared(original, factory.definitionSchema(), definition);
    }

    /**
     * Runs a process until shutdown, with independent business and management authentication.
     * Host config is strict cfa.managed-read-host/v1; only declared logical credentials are resolvable.
     * Optional Session controls and Fork bounds enable their declared capabilities independently.
     * Existing Sessions continue to use their original accepted profile.
     * Service close owns the opened Instances; the existing Main closes HTTP and workers first.
     * @param factory factory supplied by the application main, not by a request or config
     * @param hostConfiguration deployment-owned configuration path
     * @throws Exception if preparation, startup or shutdown cannot complete
     */
    public static void serve(ManagedApplicationFactory factory, Path hostConfiguration) throws Exception {
        ManagedServiceMain.run(launch(Objects.requireNonNull(factory), hostConfiguration, LaunchMode.READ));
    }

    /**
     * Runs with the application's existing enterprise identity and current resource authorities.
     * The host configuration must omit auth; configured credentials cannot shadow this adapter.
     * @param factory explicit trusted application factory
     * @param hostConfiguration deployment resources and exact published releases
     * @param access borrowed current enterprise authority, never closed by the application
     * @throws Exception if startup or shutdown is unconfirmed
     */
    public static void serve(ManagedApplicationFactory factory, Path hostConfiguration,
            ManagedApplicationAccess access) throws Exception {
        ManagedServiceMain.run(launch(factory, hostConfiguration, access));
    }

    /**
     * Prepares the ordinary Managed launch for an existing Java process. It opens declared resources
     * but starts no listener or worker. Use ManagedServiceMain.run, or assemble its domains and transport
     * in the host's existing lifecycle; close workers/readers before closing launch.resources().
     * @param factory explicit trusted application factory
     * @param hostConfiguration deployment configuration without a static auth section
     * @param access current enterprise identity and resource checks
     * @return one resource-owning launch; never start it twice
     * @throws Exception if the exact publication or current resource binding cannot be opened
     */
    public static ManagedServiceLaunch launch(ManagedApplicationFactory factory, Path hostConfiguration,
            ManagedApplicationAccess access) throws Exception {
        return launch(Objects.requireNonNull(factory), hostConfiguration, LaunchMode.READ, Objects.requireNonNull(access));
    }

    /**
     * Runs the same READ application with explicit shared Memory capability and current Host grants.
     * Uses the current Host configuration and the ordinary Agent process graph; it enables neither
     * Context nor Summary. Session controls and Fork bounds remain explicit, independent declarations.
     * The caller prepares the original bundle with {@link #prepare} as usual.
     * A new process rebuilds READ/USE_MEMORY authorization from its current configured identities.
     * This PREVIEW entry grants no production qualification.
     * @param factory application-owned factory supplied directly by its main method
     * @param hostConfiguration existing strict host configuration containing explicit business grants
     * @throws Exception if preparation, startup or shutdown cannot complete
     */
    public static void serveMemory(ManagedApplicationFactory factory, Path hostConfiguration) throws Exception {
        ManagedServiceMain.run(launch(Objects.requireNonNull(factory), hostConfiguration, LaunchMode.MEMORY));
    }

    /** Runs the explicitly enabled Memory capability with current enterprise grants. */
    public static void serveMemory(ManagedApplicationFactory factory, Path hostConfiguration,
            ManagedApplicationAccess access) throws Exception {
        ManagedServiceMain.run(launch(Objects.requireNonNull(factory), hostConfiguration, LaunchMode.MEMORY,
                Objects.requireNonNull(access)));
    }

    /**
     * Runs explicit same-domain Child applications through the original Managed service lifecycle.
     * Explicit children declarations pin target identities before workers start. Each target declares
     * Publication and one update for its original configuration; follow-up goals reuse that configuration.
     * Optional Session controls and Fork bounds apply only to the parent. INITIALIZE requires a new
     * target-state file; RESTORE requires and validates the original file and creation scopes.
     * Preparing a Child definition alone grants neither target access nor execution qualification.
     * @param factory application-owned trusted factory
     * @param hostConfiguration current deployment configuration with children and optional parent controls
     * @throws Exception if target restoration, startup or shutdown cannot complete
     */
    public static void serveChildren(ManagedApplicationFactory factory, Path hostConfiguration) throws Exception {
        ManagedServiceMain.run(launch(Objects.requireNonNull(factory), hostConfiguration, LaunchMode.CHILD));
    }

    /** Runs exact Child targets with explicit target-owner resolution and current enterprise grants. */
    public static void serveChildren(ManagedApplicationFactory factory, Path hostConfiguration,
            ManagedApplicationAccess access) throws Exception {
        ManagedServiceMain.run(launch(Objects.requireNonNull(factory), hostConfiguration, LaunchMode.CHILD,
                Objects.requireNonNull(access)));
    }

    /**
     * Explicitly installs existing source-database migrations. Never called by serve; no database,
     * role or production qualification is created. The install config is distinct from host config.
     * @param installConfiguration local cfa.managed-read-install/v1 config with schema and source
     * @throws Exception if installation is not confirmed; inspect database state before retrying
     */
    public static void adminInstall(Path installConfiguration) throws Exception {
        Path file = installConfiguration.toAbsolutePath().normalize();
        Map<String, RawJsonValue> fields = object(StrictJsonReader.read(ManagedFiles.read(file, 65536), 65536).root(),
                Set.of("schema", "source"), Set.of());
        if (!"cfa.managed-read-install/v1".equals(text(fields, "schema"))) throw invalid();
        try (var source = database(fields.get("source"), ManagedFiles.directory(file.getParent()))) {
            Flyway.configure().dataSource(source).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
            migrate(source, "cfa_evidence_schema_history", "classpath:db/longo/durable");
            migrate(source, "cfa_session_schema_history", "classpath:db/longo/session");
        }
    }

    /**
     * Small CLI dispatcher for an application's own main method. Supported commands:
     * prepare definition-file new-bundle; prepare-children definition-file new-bundle; inspect bundle;
     * serve host-config; serve-memory host-config; serve-children host-config; admin-install install-config.
     * No argument selects a class or a provider implementation. Failures are sanitized.
     * @param arguments command and paths
     * @param factory explicit application-owned factory
     */
    public static void run(String[] arguments, ManagedApplicationFactory factory) {
        try {
            Objects.requireNonNull(factory);
            Prepared prepared;
            if (arguments.length == 3 && arguments[0].equals("prepare")) {
                prepared = prepare(factory, ManagedFiles.read(Path.of(arguments[1]), MAX_DEFINITION_BYTES));
                prepared.write(Path.of(arguments[2]));
            } else if(arguments.length==3&&arguments[0].equals("prepare-children")){
                prepared=prepareChildren(factory,ManagedFiles.read(Path.of(arguments[1]),MAX_DEFINITION_BYTES));
                prepared.write(Path.of(arguments[2]));
            } else if (arguments.length == 2 && arguments[0].equals("inspect")) {
                prepared = load(factory, Path.of(arguments[1]));
            } else if (arguments.length == 2 && arguments[0].equals("serve")) {
                serve(factory, Path.of(arguments[1])); return;
            } else if (arguments.length == 2 && arguments[0].equals("serve-memory")) {
                serveMemory(factory, Path.of(arguments[1])); return;
            } else if (arguments.length == 2 && arguments[0].equals("serve-children")) {
                serveChildren(factory, Path.of(arguments[1])); return;
            } else if (arguments.length == 2 && arguments[0].equals("admin-install")) {
                adminInstall(Path.of(arguments[1]));
                System.out.println("Installation confirmed; no service started"); return;
            } else throw invalid();
            System.out.println(new String(ApplicationPublication.json(Map.of("releaseRef", prepared.releaseRef(),
                    "definitionSchema", prepared.definitionSchema(), "qualification", "NOT_EVALUATED")), StandardCharsets.UTF_8));
        } catch (Exception failure) {
            throw new IllegalStateException("Managed READ application command failed");
        }
    }

    private enum LaunchMode { READ, MEMORY, CHILD }

    private static ManagedServiceLaunch launch(ManagedApplicationFactory factory, Path configuration, LaunchMode mode) throws Exception {
        return launch(factory, configuration, mode, null);
    }

    private static ManagedServiceLaunch launch(ManagedApplicationFactory factory, Path configuration,
            LaunchMode mode, ManagedApplicationAccess access) throws Exception {
        List<AutoCloseable> opened = new ArrayList<>();
        try {
            ApplicationConfiguration config = new ApplicationConfiguration(configuration);
            if ((mode == LaunchMode.CHILD) != config.fields.containsKey("children")) throw invalid();
            ApplicationChildTargets children = mode == LaunchMode.CHILD ? ApplicationChildTargets.read(config) : null;
            ManagedChildTargetState childState = children == null ? null : children.openState();
            if (childState != null) opened.add(childState);
            ApplicationAuth auth = new ApplicationAuth(config, access);
            OrderedRuntimeArtifacts actual = OrderedRuntimeArtifacts.capture();
            ScopeContext scope = config.scope;
            var protection = config.protection(config.fields.get("material"), scope);
            String execution = text(config.fields, "executionScope"), defaultRef = text(config.fields, "defaultReleaseRef");
            List<PublishedRelease> publications = new ArrayList<>();
            List<ApplicationPublication.Opened> applications = new ArrayList<>();
            Set<EffectDisclosure.OwnerReadGrant> grants = new HashSet<>();
            Set<String> refs = new HashSet<>();
            for (RawJsonValue entry : config.releases()) {
                Map<String, RawJsonValue> value = object(entry, Set.of("bundle", "credentials"), Set.of());
                PreparedRelease release = PreparedRelease.load(config.path(text(value, "bundle")));
                if (!refs.add(release.manifest().digest())) throw invalid();
                if (children != null) children.requireRelease(release, defaultRef);
                Map<Credential, RawJsonValue> credentials = new HashMap<>();
                for (RawJsonValue item : array(value.get("credentials"), 1, 17)) {
                    var declared = object(item, Set.of("authorityId", "logicalId", "secret"), Set.of());
                    var ref = new Credential(text(declared, "authorityId"), text(declared, "logicalId"));
                    if (credentials.putIfAbsent(ref, declared.get("secret")) != null) throw invalid();
                }
                // Validate configured references before resolving any secret or opening application resources.
                byte[] definition = ApplicationPublication.definition(release, factory);
                Description description = Objects.requireNonNull(factory.describe(definition.clone()));
                if (!credentials.keySet().equals(ApplicationPublication.credentials(description))) throw invalid();
                if (ApplicationPublication.hasOnline(description) && access == null) throw invalid();
                Credentials current = ref -> {
                    RawJsonValue secret = credentials.get(ref);
                    if (secret == null) throw invalid();
                    try { return config.secret(secret); }
                    catch (IOException failure) { throw new IllegalStateException("Declared credential is unavailable"); }
                };
                var application = ApplicationPublication.open(release, factory, actual, current, scope);
                opened.add(application); applications.add(application); publications.add(application.publication()); grants.addAll(application.grants());
            }
            if (!refs.contains(defaultRef)) throw invalid();
            var targetProfile = children == null ? null : children.targetProfile(execution);
            if (children != null) children.requireConfigured(refs, defaultRef);
            ApplicationOnlineReads onlineReads = applications.stream().anyMatch(value -> ApplicationPublication.hasOnline(value.description()))
                    ? new ApplicationOnlineReads(applications, auth) : null;
            var registered = onlineReads != null
                    ? children != null
                            ? RegisteredManagedExecutionHost.createWithOnlineReads(publications, onlineReads,
                                    children.registrations(targetProfile, auth, childState), auth.children())
                            : mode == LaunchMode.MEMORY
                                    ? RegisteredManagedExecutionHost.createWithOnlineReads(publications, onlineReads, auth.memory())
                                    : RegisteredManagedExecutionHost.createWithOnlineReads(publications, onlineReads)
                    : children != null
                            ? RegisteredManagedExecutionHost.createWithChildren(publications,
                                    children.registrations(targetProfile, auth, childState), auth.children())
                            : mode == LaunchMode.MEMORY
                                    ? RegisteredManagedExecutionHost.createWithMemory(publications, auth.memory())
                                    : RegisteredManagedExecutionHost.create(publications);
            var baseProfile = sessionProfile(config, execution, mode == LaunchMode.MEMORY);
            if (children != null) baseProfile = children.parentProfile(baseProfile);
            var profile = sessionForkProfile(config, baseProfile);
            var settings = new SessionContractSettings(profile, defaultRef, protection.identity().storageNamespaceRef(),
                    16, 1024, 1024, registered.catalog(), auth.controls(), InteractionAuthorization.DENY,
                    InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection),
                    onlineReads == null ? EffectDisclosure.ownerAuthorizedReads(grants) : onlineReads, registered.runtime());
            var source = config.source();
            // Own it before any later startup step. Close applications before their host source pool.
            opened.add(0, source);
            var domain = ManagedDomain.of(DomainKey.of(scope.tenantId(), scope.applicationId()), execution, source,
                    key(config.secret(config.fields.get("inboxKey"))), registered.catalog(),
                    actual.artifact(ManagedServiceMain.class).content().digest().substring(7),
                    PostgresDurableAgentApplication.Settings.defaults(), settings, builder -> {}, registered.runtime())
                    .withReleaseAdmissionPolicy(refs);
            if (childState != null) domain = domain.withChildTargetState(childState);
            List<AutoCloseable> owned = List.copyOf(opened);
            System.out.println("MODE PREVIEW; production qualification NOT_EVALUATED");
            return new ManagedServiceLaunch(List.of(domain), 1, auth.business(), config.listen(), 16, 128,
                    () -> close(owned)).withManagementAuthenticator(auth.management());
        } catch (Exception | Error failure) {
            try { close(opened); } catch (Exception | Error cleanup) {
                if (failure != cleanup) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    static EffectiveProfile sessionProfile(ApplicationConfiguration config, String execution, boolean memoryEnabled) throws Exception {
        var base = ApplicationPreviewProfile.create(execution);
        var configured = config.sessionControls().map(controls -> controls.apply(base)).orElse(base);
        return memoryEnabled ? EffectiveProfile.withManagedMemory(configured) : configured;
    }

    static EffectiveProfile sessionForkProfile(ApplicationConfiguration config, EffectiveProfile base) {
        return config.sessionForks().map(limits -> EffectiveProfile.withSessionForks(base, limits)).orElse(base);
    }

    private static void close(List<AutoCloseable> resources) throws Exception {
        Throwable failure = null;
        for (int index = resources.size() - 1; index >= 0; index--) {
            try { resources.get(index).close(); }
            catch (Exception | Error problem) {
                if (failure == null) failure = problem;
                else if (failure != problem) failure.addSuppressed(problem);
            }
        }
        if (failure instanceof Error error) throw error;
        if (failure != null) throw new IllegalStateException("Application resource cleanup was not confirmed", failure);
    }
    private static void migrate(DataSource source, String history, String location) {
        Flyway.configure().dataSource(source).table(history).baselineOnMigrate(true).baselineVersion("0")
                .locations(location).load().migrate();
    }
}
