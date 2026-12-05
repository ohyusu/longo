package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.code.execution.OciResourceLimits;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** Exact operator-owned local registration. Request paths and Session READ grants cannot replace it. */
final class ManagedProductConfiguration {
    static final String ENVIRONMENT = "LONGO_MANAGED_CONFIGURATION_FILE";
    private static final int MAX_BYTES = 65_536;
    private final Path file;
    private final byte[] original;
    private final URI endpoint;
    private final Path credentialFile, catalogDirectory, workspaceRoot;
    private final String releaseRef, executionDomainRef;
    private final UUID storeId;
    private final CommandIntentInput.IntentActor actor;
    private final ProductModelProfile modelProfile;
    private final Worker worker;
    private final Commands commands;
    private final Map<Path, Object> pathIdentities;

    record Worker(Path jdkHome, List<Path> classpath, Path homeDirectory) {
        Worker { classpath = List.copyOf(classpath); }
    }
    sealed interface Commands permits DisabledCommands, HostCommands, OciCommands {}
    record DisabledCommands() implements Commands {}
    record HostCommands(Path homeDirectory, Path temporaryDirectory, boolean shellEnabled, Duration maximumDuration, String projectBuildSystem,
            Map<String,String> environment) implements Commands {
        HostCommands { environment = Map.copyOf(environment); }
        @Override public String toString() { return "ManagedHostCommands[redacted]"; }
    }
    record OciCommands(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, OciResourceLimits resources, boolean shellEnabled, Duration maximumDuration, String projectBuildSystem,
            Map<String,String> environment) implements Commands {
        OciCommands { environment = Map.copyOf(environment); }
        @Override public String toString() { return "ManagedOciCommands[redacted]"; }
    }

    static ManagedProductConfiguration fromEnvironment(Map<String, String> environment) throws IOException {
        String selected = environment.get(ENVIRONMENT);
        if (selected == null || selected.isBlank()) throw invalid("Managed configuration file is required");
        return read(Path.of(selected));
    }

    static ManagedProductConfiguration read(Path file) throws IOException {
        Path exact = existing(file, true);
        requireOwnerPrivate(exact);
        requireOwnerPrivate(exact.getParent());
        byte[] bytes = bounded(exact, MAX_BYTES);
        JsonNode n = WorkspaceResourceDocuments.read(bytes, MAX_BYTES);
        fields(n, "schema", "endpoint", "credentialFile", "actor", "releaseRef", "catalogDirectory",
                "workspaceRoot", "executionDomainRef", "worker", "modelProfile", "storeId", "commands");
        if (!text(n, "schema").equals("cfa.product-managed-configuration/1")) throw invalid("Unknown Managed configuration schema");
        URI endpoint = URI.create(text(n, "endpoint"));
        if (!"http".equals(endpoint.getScheme()) || !Set.of("127.0.0.1", "[::1]").contains(endpoint.getHost())
                || endpoint.getPort() < 1 || endpoint.getPort() > 65535 || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || !(endpoint.getPath().isEmpty() || endpoint.getPath().equals("/")))
            throw invalid("Managed Product requires an explicit numeric loopback HTTP endpoint");
        JsonNode actor = object(n, "actor"); fields(actor, "issuerId", "subjectId", "kind");
        var identity = new CommandIntentInput.IntentActor(text(actor, "issuerId"), text(actor, "subjectId"),
                CommandIntentInput.ActorKind.valueOf(text(actor, "kind")));
        JsonNode model = object(n, "modelProfile"); fields(model, "provider", "model", "reasoningEffort", "maxOutputTokens");
        // This operator input declares an explicit limit, independent of the process's default budget mode.
        var profile = ProductModelProfile.parse(text(model, "provider"), text(model, "model"),
                text(model, "reasoningEffort"), WorkspaceResourceDocuments.integer(model, "maxOutputTokens"),
                ProductModelProfile.OutputBudgetMode.FIXED.name());
        JsonNode w = object(n, "worker"); fields(w, "jdkHome", "classpath", "homeDirectory");
        JsonNode paths = w.get("classpath");
        if (paths == null || !paths.isArray() || paths.size() < 1 || paths.size() > 128) throw invalid("Worker classpath is bounded");
        List<Path> classpath = new ArrayList<>();
        for (var p : paths) {
            if (!p.isString()) throw invalid("Worker artifact path must be text");
            Path value = existing(Path.of(p.stringValue()), true);
            if (!value.toString().endsWith(".jar") || classpath.contains(value)) throw invalid("Worker requires distinct exact JAR paths");
            classpath.add(value);
        }
        var worker = new Worker(existing(Path.of(text(w, "jdkHome")), false), classpath,
                existing(Path.of(text(w, "homeDirectory")), false));
        requireOwnerPrivate(worker.homeDirectory());
        Path credential = existing(Path.of(text(n, "credentialFile")), true); requireOwnerPrivate(credential);
        Path catalog = existing(Path.of(text(n, "catalogDirectory")), false); requireOwnerPrivate(catalog);
        Path workspace = existing(Path.of(text(n, "workspaceRoot")), false);
        existing(workspace.resolve(".git"), false);
        if (catalog.startsWith(workspace) || workspace.startsWith(catalog)
                || worker.homeDirectory().startsWith(workspace) || workspace.startsWith(worker.homeDirectory()))
            throw invalid("Managed private state and worker home must be outside source workspace");
        Commands commands = commands(object(n, "commands"), workspace);
        return new ManagedProductConfiguration(exact, bytes, endpoint, credential, identity,
                WireScalars.digest(text(n, "releaseRef"), "releaseRef"), catalog, workspace,
                WireScalars.digest(text(n, "executionDomainRef"), "executionDomainRef"), worker, profile,
                UUID.fromString(text(n, "storeId")), commands);
    }

    private ManagedProductConfiguration(Path file, byte[] original, URI endpoint, Path credentialFile,
            CommandIntentInput.IntentActor actor, String releaseRef, Path catalogDirectory, Path workspaceRoot,
            String executionDomainRef, Worker worker, ProductModelProfile modelProfile, UUID storeId, Commands commands) throws IOException {
        this.file = file; this.original = original.clone(); this.endpoint = endpoint; this.credentialFile = credentialFile;
        this.actor = actor; this.releaseRef = releaseRef; this.catalogDirectory = catalogDirectory;
        this.workspaceRoot = workspaceRoot; this.executionDomainRef = executionDomainRef; this.worker = worker;
        this.modelProfile = modelProfile;
        this.storeId = storeId;
        this.commands = commands;
        var paths = new LinkedHashMap<Path, Object>();
        for (Path path : List.of(file, file.getParent(), catalogDirectory, workspaceRoot, workspaceRoot.resolve(".git"), worker.jdkHome(), worker.homeDirectory()))
            paths.put(path, identity(path));
        for (Path path : worker.classpath()) paths.put(path, identity(path));
        if (commands instanceof HostCommands host) {
            paths.put(host.homeDirectory(), identity(host.homeDirectory()));
            paths.put(host.temporaryDirectory(), identity(host.temporaryDirectory()));
        } else if (commands instanceof OciCommands oci) paths.put(oci.runtimeExecutable(), identity(oci.runtimeExecutable()));
        pathIdentities = Map.copyOf(paths);
    }

    /**
     * The owner-private operator registration is this same-host Product's local resource authority,
     * including Workspace review and delivery to its exact configured source root. Remote Session
     * READ is checked separately and grants no local resource access. Removal, replacement, content
     * change or changed registered path identity immediately revokes this local authority.
     */
    void requireCurrentRegistration() {
        try {
            requireOwnerPrivate(file); requireOwnerPrivate(file.getParent());
            requireOwnerPrivate(catalogDirectory); requireOwnerPrivate(worker.homeDirectory());
            if (commands instanceof HostCommands host) {
                requireOwnerPrivate(host.homeDirectory()); requireOwnerPrivate(host.temporaryDirectory());
            }
            if (!Arrays.equals(original, bounded(file, MAX_BYTES))) throw invalid("Managed registration changed");
            for (var entry : pathIdentities.entrySet())
                if (!entry.getKey().equals(entry.getKey().toRealPath()) || !entry.getValue().equals(identity(entry.getKey())))
                    throw invalid("Managed registered path identity changed");
        } catch (IOException unavailable) { throw new IllegalStateException("Managed registration unavailable", unavailable); }
    }

    ClientOptions clientOptions() {
        return ClientOptions.of(endpoint, this::credential, actor.issuerId(), actor.subjectId(),
                ClientOptions.ActorKind.valueOf(actor.kind().name()), Duration.ofSeconds(30), 4_194_304, 4_194_304);
    }

    private String credential() {
        requireCurrentRegistration();
        try {
            existing(credentialFile, true); requireOwnerPrivate(credentialFile);
            String value = new String(bounded(credentialFile, 8192), StandardCharsets.UTF_8).strip();
            if (value.isEmpty() || !value.matches("[\\x21-\\x7e]+")) throw invalid("Managed credential must be a bounded bearer token");
            return value;
        } catch (IOException unavailable) { throw new IllegalStateException("Managed credential unavailable", unavailable); }
    }

    CommandIntentInput.IntentActor actor() { return actor; }
    URI endpoint() { return endpoint; }
    String currentCredential() { return credential(); }
    String releaseRef() { return releaseRef; }
    Path catalogDirectory() { return catalogDirectory; }
    Path workspaceRoot() { return workspaceRoot; }
    String executionDomainRef() { return executionDomainRef; }
    Worker worker() { return worker; }
    Commands commands() { return commands; }
    Optional<ManagedWorkspaceCommandSetup> commandSetup(ProductResourceStore store) {
        requireCurrentRegistration();
        if (!store.storeId().equals(storeId)) throw invalid("Managed command store differs from the original registration");
        if (!(commands instanceof OciCommands oci)) return Optional.empty();
        return Optional.of(new ManagedWorkspaceCommandSetup(store, executionDomainRef,
                new ManagedWorkspaceCommandSetup.Configuration(oci.runtimeExecutable(), oci.imageDigestReference(),
                        oci.platform(), oci.containerWorkspacePath(), oci.resources(), oci.shellEnabled(),
                        oci.projectBuildSystem(), oci.maximumDuration(), oci.environment())));
    }
    ProductModelProfile modelProfile() { return modelProfile; }
    UUID storeId() { return storeId; }
    @Override public String toString() { return "ManagedProductConfiguration[redacted]"; }

    private static Commands commands(JsonNode node, Path workspace) throws IOException {
        return switch (text(node, "backend")) {
            case "DISABLED" -> { fields(node, "backend"); yield new DisabledCommands(); }
            case "HOST_UNCONFINED" -> {
                fields(node, "backend", "homeDirectory", "temporaryDirectory", "shellEnabled", "maximumDurationMillis", "projectBuildSystem", "environment");
                Path home = existing(Path.of(text(node, "homeDirectory")), false);
                Path temporary = existing(Path.of(text(node, "temporaryDirectory")), false);
                requireOwnerPrivate(home); requireOwnerPrivate(temporary);
                if (home.startsWith(workspace) || workspace.startsWith(home) || temporary.startsWith(workspace)
                        || workspace.startsWith(temporary) || home.startsWith(temporary) || temporary.startsWith(home))
                    throw invalid("Managed command private directories must be disjoint from the source workspace");
                yield new HostCommands(home, temporary, shellEnabled(node), maximumDuration(node), buildSystem(node), environment(node));
            }
            case "OCI_PREPARED" -> {
                fields(node, "backend", "runtimeExecutable", "imageDigestReference", "platform", "containerWorkspacePath",
                        "resources", "shellEnabled", "maximumDurationMillis", "projectBuildSystem", "environment");
                Path executable = existing(Path.of(text(node, "runtimeExecutable")), true);
                if (!Files.isExecutable(executable)) throw invalid("Managed OCI runtime must be executable");
                String image = text(node, "imageDigestReference"), platform = text(node, "platform"), container = text(node, "containerWorkspacePath");
                if (!image.matches("[^\\s@]+@sha256:[0-9a-f]{64}") || !platform.matches("linux/[a-z0-9_]+(?:/[a-z0-9_]+)?")
                        || !container.startsWith("/") || !Path.of(container).normalize().toString().equals(container))
                    throw invalid("Managed OCI deployment requires an exact image, platform and container workspace");
                JsonNode limits = object(node, "resources"); fields(limits, "cpus", "memory", "pids");
                long pids = WireScalars.parsePositiveCount(text(limits, "pids"), "pids");
                if (pids > Integer.MAX_VALUE) throw invalid("Managed OCI pids exceed bounds");
                yield new OciCommands(executable, image, platform, container,
                        new OciResourceLimits(text(limits, "cpus"), text(limits, "memory"), (int) pids), shellEnabled(node), maximumDuration(node), buildSystem(node), environment(node));
            }
            default -> throw invalid("Unknown Managed command backend");
        };
    }
    private static boolean shellEnabled(JsonNode node) {
        var value = node.get("shellEnabled");
        if (value == null || !value.isBoolean()) throw invalid("Managed shell policy must be explicit");
        return value.booleanValue();
    }
    private static Duration maximumDuration(JsonNode node) {
        long value = WireScalars.parsePositiveCount(text(node, "maximumDurationMillis"), "maximumDurationMillis");
        if (value > 86_400_000) throw invalid("Managed command duration exceeds bounds");
        return Duration.ofMillis(value);
    }
    private static String buildSystem(JsonNode node) {
        String value = text(node, "projectBuildSystem");
        if (value.length() > 128 || value.indexOf('\0') >= 0) throw invalid("Managed project build system exceeds bounds");
        return value;
    }
    private static Map<String,String> environment(JsonNode node) {
        var values = object(node, "environment"); if (values.size() > 64) throw invalid("Managed command environment exceeds bounds");
        var result = new TreeMap<String,String>();
        values.properties().forEach(entry -> {
            if (!entry.getKey().matches("[A-Za-z_][A-Za-z0-9_]{0,127}") || !entry.getValue().isString()
                    || entry.getValue().stringValue().length() > 8192 || entry.getValue().stringValue().indexOf('\0') >= 0)
                throw invalid("Invalid Managed command environment");
            result.put(entry.getKey(), entry.getValue().stringValue());
        });
        return Map.copyOf(result);
    }

    private static Path existing(Path path, boolean file) throws IOException {
        WorkspaceResourcePlan.absolute(path);
        if (!path.equals(path.toRealPath()) || Files.isSymbolicLink(path)) throw invalid("Managed path must be canonical and non-link");
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (file ? !attributes.isRegularFile() : !attributes.isDirectory()) throw invalid("Managed registered path has wrong kind");
        return path;
    }
    private static Object identity(Path path) throws IOException {
        var key = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        if (key == null) throw invalid("Managed resource requires stable filesystem identity");
        return key;
    }
    private static void requireOwnerPrivate(Path path) throws IOException {
        OwnerPrivateStateFiles.requirePrivate(path, "Managed configuration/state");
        UserPrincipal current = FileSystems.getDefault().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (!Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(current)) throw invalid("Managed configuration/state owner differs");
    }
    private static byte[] bounded(Path path, int limit) throws IOException {
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] value = input.readNBytes(limit + 1);
            if (value.length == 0 || value.length > limit) throw invalid("Managed private file exceeds bounds");
            return value;
        }
    }
    private static void fields(JsonNode node, String... names) {
        if (!node.isObject() || !node.propertyNames().equals(Set.of(names))) throw invalid("Unknown or missing Managed configuration fields");
    }
    private static String text(JsonNode node, String field) { return WorkspaceResourceDocuments.string(node, field); }
    private static JsonNode object(JsonNode node, String field) { return WorkspaceResourceDocuments.object(node, field); }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
