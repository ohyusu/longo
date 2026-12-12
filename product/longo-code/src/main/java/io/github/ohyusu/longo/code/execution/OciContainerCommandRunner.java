package io.github.ohyusu.longo.code.execution;

import java.util.stream.Collectors;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Fixed-policy Docker/Podman command environment used by the Coding Product.
 *
 * <p>Creation and execution are separate: the immutable container ID is forced
 * into a private journal before any start request. Recovery removes that exact
 * domain and confirms its absence through the pinned runtime connection. A late
 * start cannot recreate a removed ID. Process groups, redirected pipes and
 * ProcessHandle descendants are not the domain-membership authority.</p>
 *
 * <p>An unknown create with no discoverable identity remains unresolved; neither
 * a timeout nor a temporarily absent name permits workspace reuse. The Host must
 * retain exclusive workspace authority and the control directory until recovery
 * succeeds. This contract is implemented for POSIX Docker/Podman hosts, including
 * loopback Podman Machine on macOS; Windows is unsupported.</p>
 */
final class OciContainerCommandRunner implements CommandRunner.Dispatcher {
    private static final String POLICY_VERSION = "oci-command-v5";
    private static final Pattern DIGEST_REFERENCE = Pattern.compile("[a-z0-9][a-z0-9._:/-]{0,438}@sha256:[a-f0-9]{64}");
    private static final Pattern PLATFORM = Pattern.compile("linux/[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern ENVIRONMENT_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Set<String> HOST_PATH_ENVIRONMENT = Set.of("HOME", "TMPDIR", "GRADLE_USER_HOME",
            "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "MAVEN_OPTS", "JAVA_TOOL_OPTIONS", "PATH", "JAVA_HOME");
    private static final Set<String> WORKLOAD_ENVIRONMENT = Set.of("LANG", "LC_ALL");
    private static final Set<String> DISCOVERY_ENVIRONMENT = Set.of("HOME", "PATH", "LANG", "LC_ALL", "TMPDIR",
            "XDG_RUNTIME_DIR", "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG", "DOCKER_CERT_PATH", "DOCKER_TLS_VERIFY",
            "CONTAINER_HOST", "CONTAINER_CONNECTION", "CONTAINER_SSHKEY", "SSH_AUTH_SOCK");
    private final OciResourceLimits resources;
    private static final Duration REMOVE_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration CREATION_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CONTROL_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_CONTROL_OUTPUT_BYTES = 8 * 1_024;
    private static final List<String> PROBED_IMAGE_COMMANDS =
            List.of("java", "javac", "mvn", "gradle", "node", "npm", "bun", "python", "python3", "git", "which");
    private static final Pattern IMAGE_COMMAND_PATH = Pattern.compile("/[A-Za-z0-9_./+@:-]{1,1023}");
    private final Path runtime;
    private final String runtimeFamily;
    private final String runtimeDigest;
    private final String image;
    private final String platform;
    private final String containerWorkspacePath;
    private final Path workspace;
    private final Path executionHome;
    private final Path executionTemporaryDirectory;
    private final Path executionControlDirectory;
    private final String user;
    private final Map<String, String> controlEnvironment;
    private final List<String> connectionArguments;
    private final String connectionDigest;
    private final List<ProtectedMount> protectedMounts;
    private String workspaceBindingProofDigest;
    private Map<String, String> imageCommandPaths = Map.of();

    private OciContainerCommandRunner(Path runtime, String runtimeFamily, String runtimeDigest, String image,
            String platform, String containerWorkspacePath, Path workspace, Path executionHome,
            Path executionTemporaryDirectory, Path executionControlDirectory, String user,
            Map<String, String> controlEnvironment, RuntimeConnection connection, List<ProtectedMount> protectedMounts,
            OciResourceLimits resources) {
        this.resources = Objects.requireNonNull(resources, "resources");
        this.runtime = runtime;
        this.runtimeFamily = runtimeFamily;
        this.runtimeDigest = runtimeDigest;
        this.image = image;
        this.platform = platform;
        this.containerWorkspacePath = containerWorkspacePath;
        this.workspace = workspace;
        this.executionHome = executionHome;
        this.executionTemporaryDirectory = executionTemporaryDirectory;
        this.executionControlDirectory = executionControlDirectory;
        this.user = user;
        this.controlEnvironment = Map.copyOf(controlEnvironment);
        this.connectionArguments = connection.arguments();
        this.connectionDigest = connection.digest();
        this.protectedMounts = List.copyOf(protectedMounts);
    }

    static OciContainerCommandRunner create(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory) throws IOException {
        return create(runtimeExecutable, imageDigestReference, platform, containerWorkspacePath, workspace,
                executionHome, executionTemporaryDirectory, executionControlDirectory, discoveryEnvironment());
    }

    static OciContainerCommandRunner create(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory, Map<String, String> discoveryEnvironment) throws IOException {
        return create(runtimeExecutable, imageDigestReference, platform, containerWorkspacePath, workspace,
                executionHome, executionTemporaryDirectory, executionControlDirectory, discoveryEnvironment,
                OciResourceLimits.defaults());
    }

    static OciContainerCommandRunner create(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory, OciResourceLimits resources) throws IOException {
        return create(runtimeExecutable, imageDigestReference, platform, containerWorkspacePath, workspace,
                executionHome, executionTemporaryDirectory, executionControlDirectory, discoveryEnvironment(), resources);
    }

    private static OciContainerCommandRunner create(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory, Map<String, String> discoveryEnvironment, OciResourceLimits resources)
            throws IOException {
        CommandRunner.OciConfiguration configuration;
        try {
            configuration = new CommandRunner.OciConfiguration(runtimeExecutable, imageDigestReference, platform,
                    containerWorkspacePath, workspace, executionHome, executionTemporaryDirectory, executionControlDirectory, resources);
        } catch (IllegalArgumentException invalid) {
            throw new IOException(invalid.getMessage(), invalid);
        }
        var runner = construct(configuration, discoveryEnvironment);
        // Existing local assembly keeps its original recovery-before-probe behavior.
        runner.recoverExecutionDomains();
        runner.proveWorkspaceBinding();
        return runner;
    }

    private static OciContainerCommandRunner construct(CommandRunner.OciConfiguration c,
            Map<String, String> discoveryEnvironment) throws IOException {
        var layout = layout(c);
        RuntimeConnection connection = RuntimeConnection.resolve(layout.runtime().executable(), layout.runtime().family(),
                Map.copyOf(Objects.requireNonNull(discoveryEnvironment, "discoveryEnvironment")), layout.workspace(),
                layout.home(), layout.temporary());
        return new OciContainerCommandRunner(layout.runtime().executable(), layout.runtime().family(),
                layout.runtime().digest(), c.imageDigestReference(), c.platform(), c.containerWorkspacePath(),
                layout.workspace(), layout.home(), layout.temporary(), layout.control(), layout.user(),
                controlEnvironment(layout.control()), connection, layout.protectedMounts(), c.resources());
    }

    /** Only filesystem validation; never discovers a runtime connection or creates control directories. */
    private static Layout layout(CommandRunner.OciConfiguration c) throws IOException {
        Objects.requireNonNull(c, "configuration");
        RuntimeIdentity runtimeIdentity = runtimeIdentity(c.runtimeExecutable());
        if (!DIGEST_REFERENCE.matcher(c.imageDigestReference()).matches())
            throw new IOException("Container image must be a lowercase digest-pinned OCI reference");
        if (!PLATFORM.matcher(c.platform()).matches())
            throw new IOException("Container platform must be explicit and Linux-based");
        if (!c.containerWorkspacePath().equals("/workspace") && !c.containerWorkspacePath().equals("/testbed"))
            throw new IOException("Container workspace path must be /workspace or /testbed");
        Path workspace = c.workspace().toRealPath(), home = c.executionHome().toRealPath();
        Path temporary = c.executionTemporaryDirectory().toRealPath(), control = c.executionControlDirectory().toRealPath();
        requireMountPath(workspace, "workspace"); requireMountPath(home, "execution home");
        requireMountPath(temporary, "execution temporary directory"); requireControlPath(control);
        if (home.startsWith(workspace) || temporary.startsWith(workspace) || control.startsWith(workspace))
            throw new IOException("Container execution directories must remain outside the workspace mount");
        if (control.startsWith(home) || control.startsWith(temporary))
            throw new IOException("Container control directory must remain outside writable container mounts");
        if (runtimeIdentity.executable().startsWith(workspace) || runtimeIdentity.executable().startsWith(home)
                || runtimeIdentity.executable().startsWith(temporary))
            throw new IOException("Container runtime executable must be outside writable container mounts");
        String user = unixIdentity(workspace);
        if (!user.equals(unixIdentity(home)) || !user.equals(unixIdentity(temporary)))
            throw new IOException("Container writable mounts must share the workspace unix uid/gid");
        return new Layout(runtimeIdentity, workspace, home, temporary, control, user,
                protectedMounts(workspace, c.containerWorkspacePath()));
    }

    private record Layout(RuntimeIdentity runtime, Path workspace, Path home, Path temporary, Path control,
            String user, List<ProtectedMount> protectedMounts) { }

    static byte[] prepare(CommandRunner.OciConfiguration configuration, CommandRunner.OciSetupSink beforeProbe)
            throws IOException {
        Objects.requireNonNull(beforeProbe, "beforeProbe");
        // An existing domain belongs to a previous entered attempt. It cannot become a new probe.
        if (hasPendingDomains(configuration.executionControlDirectory()))
            throw new IOException("Original OCI setup has pending domains; explicit observation is required");
        var runner = construct(configuration, discoveryEnvironment());
        if (hasPendingDomains(runner.executionControlDirectory))
            throw new IOException("Original OCI setup changed before entry");
        byte[] context = runner.setupBytes(configuration, false);
        beforeProbe.persist(context.clone());
        runner.proveWorkspaceBinding();
        if (hasPendingDomains(runner.executionControlDirectory) || runner.imageCommandPaths.isEmpty())
            throw new IOException("Original OCI setup probe is not fully settled and proven");
        byte[] receipt = runner.setupBytes(configuration, true);
        requireMatchingSetup(context, receipt);
        return receipt;
    }

    /** The READY proof may add only the facts obtained by its original probe. */
    static void requireMatchingSetup(byte[] context, byte[] receipt) throws IOException {
        if (context == null || receipt == null || context.length == 0 || receipt.length == 0
                || context.length > 65_536 || receipt.length > 65_536)
            throw new IOException("Original OCI setup exceeds its bounded representation");
        try {
            var ready = (tools.jackson.databind.node.ObjectNode) CodeJson.object(new String(receipt, StandardCharsets.UTF_8));
            if (!"compileflow-oci-setup/v1".equals(setupText(ready, "schema"))
                    || !"READY".equals(setupText(ready, "phase"))
                    || !Arrays.equals(receipt, CodeJson.write(ready).getBytes(StandardCharsets.UTF_8))
                    || ready.remove("workspaceBindingProofDigest") == null
                    || ready.remove("imageCommandPaths") == null || ready.remove("fingerprint") == null)
                throw new IOException("Original OCI setup proof is invalid");
            ready.put("phase", "BEFORE_PROBE");
            if (!Arrays.equals(context, CodeJson.write(ready).getBytes(StandardCharsets.UTF_8)))
                throw new IOException("Original OCI setup context and receipt differ");
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IOException("Invalid original OCI setup material", invalid);
        }
    }

    static OciContainerCommandRunner openPrepared(CommandRunner.OciConfiguration configuration, byte[] originalSetup)
            throws IOException {
        return reopen(configuration, originalSetup, true);
    }

    static void recoverPrepared(CommandRunner.OciConfiguration configuration, byte[] fixedMechanismContext)
            throws IOException {
        // Uses the original saved endpoint and key identity, even if the user's default context changed.
        var runner = reopen(configuration, fixedMechanismContext, false);
        runner.recoverExecutionDomains();
        if (hasPendingDomains(runner.executionControlDirectory))
            throw new IOException("Original OCI setup domains remain unsettled");
    }

    private static OciContainerCommandRunner reopen(CommandRunner.OciConfiguration c, byte[] bytes, boolean ready)
            throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > 65_536)
            throw new IOException("Original OCI setup exceeds its bounded representation");
        try {
            var value = CodeJson.object(new String(bytes, StandardCharsets.UTF_8));
            if (!"compileflow-oci-setup/v1".equals(setupText(value, "schema"))
                    || !(ready ? "READY" : "BEFORE_PROBE").equals(setupText(value, "phase")))
                throw new IOException("Original OCI setup phase differs");
            var layout = layout(c);
            var connection = retainedConnection(layout, value.get("connectionArguments"));
            Map<String, String> environment = setupStringMap(value.get("controlEnvironment"));
            requireRetainedControlEnvironment(layout.control(), environment);
            var runner = new OciContainerCommandRunner(layout.runtime().executable(), layout.runtime().family(),
                    layout.runtime().digest(), c.imageDigestReference(), c.platform(), c.containerWorkspacePath(),
                    layout.workspace(), layout.home(), layout.temporary(), layout.control(), layout.user(), environment,
                    connection, layout.protectedMounts(), c.resources());
            if (ready) {
                runner.imageCommandPaths = setupStringMap(value.get("imageCommandPaths"));
                if (!runner.imageCommandPaths.keySet().equals(Set.copyOf(PROBED_IMAGE_COMMANDS))
                        || runner.imageCommandPaths.values().stream().anyMatch(path -> !path.equals("-")
                                && !IMAGE_COMMAND_PATH.matcher(path).matches()))
                    throw new IOException("Original OCI image command proof differs");
                runner.workspaceBindingProofDigest = runner.bindingProofDigest();
            }
            // Exact canonical equality validates every original field, configuration and current filesystem identity.
            if (!java.util.Arrays.equals(bytes, runner.setupBytes(c, ready)))
                throw new IOException("Original OCI setup configuration or identity changed");
            return runner;
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IOException("Invalid original OCI setup material", invalid);
        }
    }

    private byte[] setupBytes(CommandRunner.OciConfiguration c, boolean ready) throws IOException {
        var fields = new TreeMap<String, Object>();
        fields.put("schema", "compileflow-oci-setup/v1"); fields.put("phase", ready ? "READY" : "BEFORE_PROBE");
        fields.put("policy", POLICY_VERSION); fields.put("configuration", configurationFields(c));
        fields.put("runtimePath", runtime.toString()); fields.put("runtimeFamily", runtimeFamily);
        fields.put("runtimeDigest", runtimeDigest); fields.put("user", user);
        fields.put("connectionArguments", connectionArguments); fields.put("connectionDigest", connectionDigest);
        fields.put("controlEnvironment", new TreeMap<>(controlEnvironment));
        var identities = new TreeMap<String, Object>();
        for (Path path : List.of(workspace, executionHome, executionTemporaryDirectory, executionControlDirectory,
                Path.of(controlEnvironment.get("HOME")), Path.of(controlEnvironment.get("DOCKER_CONFIG")),
                Path.of(controlEnvironment.get("XDG_CONFIG_HOME")))) {
            var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.fileKey() == null || !path.toRealPath().equals(path))
                throw new IOException("Original OCI setup directory identity is unavailable");
            identities.put(path.toString(), attributes.fileKey().toString());
        }
        fields.put("directoryIdentities", identities);
        fields.put("protectedGitMounts", protectedMounts.stream().map(mount -> {
            var item = new TreeMap<String, Object>(); item.put("source", mount.source().toString()); item.put("target", mount.target());
            return item;
        }).toList());
        if (ready) {
            fields.put("workspaceBindingProofDigest", workspaceBindingProofDigest);
            fields.put("imageCommandPaths", new TreeMap<>(imageCommandPaths)); fields.put("fingerprint", fingerprint());
        }
        byte[] bytes = CodeJson.write(fields).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 65_536) throw new IOException("Original OCI setup material is too large");
        return bytes;
    }

    private static Map<String, Object> configurationFields(CommandRunner.OciConfiguration c) {
        var fields = new TreeMap<String, Object>();
        fields.put("runtimeExecutable", c.runtimeExecutable().toString()); fields.put("image", c.imageDigestReference());
        fields.put("platform", c.platform()); fields.put("containerWorkspacePath", c.containerWorkspacePath());
        fields.put("workspace", c.workspace().toString()); fields.put("executionHome", c.executionHome().toString());
        fields.put("executionTemporaryDirectory", c.executionTemporaryDirectory().toString());
        fields.put("executionControlDirectory", c.executionControlDirectory().toString());
        fields.put("resources", new TreeMap<>(c.resources().evidence())); return fields;
    }

    private static RuntimeConnection retainedConnection(Layout layout, tools.jackson.databind.JsonNode value) throws IOException {
        if (value == null || !value.isArray() || value.isEmpty() || value.size() > 2)
            throw new IOException("Original OCI connection arguments are invalid");
        var arguments = new ArrayList<String>();
        for (var argument : value) {
            if (!argument.isString()) throw new IOException("Original OCI connection argument must be text");
            arguments.add(argument.stringValue());
        }
        if (layout.runtime().family().equals("docker")) {
            if (arguments.size() != 1 || !arguments.get(0).startsWith("--host="))
                throw new IOException("Original Docker connection differs");
            return dockerConnection(arguments.get(0).substring(7));
        }
        if (!arguments.get(0).startsWith("--url=") || arguments.size() == 2 && !arguments.get(1).startsWith("--identity="))
            throw new IOException("Original Podman connection differs");
        return podmanConnection(arguments.get(0).substring(6), arguments.size() == 2 ? arguments.get(1).substring(11) : null,
                layout.workspace(), layout.home(), layout.temporary());
    }

    private static void requireRetainedControlEnvironment(Path control, Map<String, String> environment) throws IOException {
        var allowed = Set.of("PATH", "LANG", "LC_ALL", "TMPDIR", "XDG_RUNTIME_DIR", "HOME", "DOCKER_CONFIG",
                "XDG_CONFIG_HOME", "PODMAN_CONNECTIONS_CONF");
        if (!allowed.containsAll(environment.keySet())) throw new IOException("Original OCI control environment differs");
        var required = Map.of("HOME", control.resolve("runtime-home").toString(),
                "DOCKER_CONFIG", control.resolve("runtime-config/docker").toString(),
                "XDG_CONFIG_HOME", control.resolve("runtime-config/xdg").toString(),
                "PODMAN_CONNECTIONS_CONF", control.resolve("runtime-config/podman-connections.json").toString());
        for (var entry : required.entrySet())
            if (!entry.getValue().equals(environment.get(entry.getKey()))) throw new IOException("Original OCI private control directory differs");
        for (var entry : environment.entrySet()) requireEnvironmentValue(entry.getValue());
    }

    private static Map<String, String> setupStringMap(tools.jackson.databind.JsonNode node) throws IOException {
        if (node == null || !node.isObject()) throw new IOException("Original OCI setup field must be an object");
        var result = new TreeMap<String, String>();
        for (var entry : node.properties()) {
            if (!entry.getValue().isString()) throw new IOException("Original OCI setup map value must be text");
            result.put(entry.getKey(), entry.getValue().stringValue());
        }
        return Map.copyOf(result);
    }

    private static String setupText(tools.jackson.databind.JsonNode node, String key) throws IOException {
        if (node.get(key) == null || !node.get(key).isString()) throw new IOException("Original OCI setup text is absent");
        return node.get(key).stringValue();
    }

    private static RuntimeIdentity runtimeIdentity(Path runtimeExecutable) throws IOException {
        RuntimeExecutable runtime = runtimeExecutable(runtimeExecutable);
        return new RuntimeIdentity(runtime.path(), runtime.family(), CodeDigests.sha256(runtime.path()));
    }

    private record RuntimeExecutable(Path path, String family) {}

    static RuntimeExecutable runtimeExecutable(Path runtimeExecutable) throws IOException {
        Objects.requireNonNull(runtimeExecutable, "runtimeExecutable");
        if (File.separatorChar != '/') {
            throw new IOException("The OCI command boundary currently requires a POSIX host filesystem");
        }
        if (!runtimeExecutable.isAbsolute()) {
            throw new IOException("Container runtime executable must be an absolute path");
        }
        String requestedName = runtimeExecutable.getFileName().toString();
        String runtimeFamily = switch (requestedName) {
            case "docker", "docker.exe" -> "docker";
            case "podman", "podman.exe", "podman-remote", "podman-remote.exe" -> "podman";
            default -> throw new IOException("Container runtime executable must be docker or podman");
        };
        Path runtime = runtimeExecutable.toRealPath();
        if (!Files.isRegularFile(runtime, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(runtime)) {
            throw new IOException("Container runtime is not an executable regular file");
        }
        return new RuntimeExecutable(runtime, runtimeFamily);
    }

    static boolean hasPendingDomains(Path controlDirectory) throws IOException {
        if (!Files.isDirectory(controlDirectory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("OCI execution control directory is missing or invalid");
        }
        try (Stream<Path> files = Files.list(controlDirectory)) {
            return files.anyMatch(path -> path.getFileName().toString().endsWith(".domain")
                    || path.getFileName().toString().endsWith(".probe"));
        }
    }

    static void recover(Path runtimeExecutable, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory) throws IOException {
        if (!hasPendingDomains(executionControlDirectory)) {
            return;
        }
        Path canonicalWorkspace = workspace.toRealPath();
        Path canonicalHome = executionHome.toRealPath();
        Path canonicalTemporary = executionTemporaryDirectory.toRealPath();
        Path canonicalControl = executionControlDirectory.toRealPath();
        RuntimeIdentity runtime = runtimeIdentity(runtimeExecutable);
        if (runtime.executable().startsWith(canonicalWorkspace) || runtime.executable().startsWith(canonicalHome)
                || runtime.executable().startsWith(canonicalTemporary)) {
            throw new IOException("Container runtime executable must be outside writable container mounts");
        }
        RuntimeConnection connection = RuntimeConnection.resolve(runtime.executable(), runtime.family(),
                discoveryEnvironment(), canonicalWorkspace, canonicalHome, canonicalTemporary);
        recoverExecutionDomains(runtime.executable(), connection.arguments(), controlEnvironment(canonicalControl),
                canonicalControl, canonicalWorkspace,
                recoveryBinding(runtime.digest(), connection.digest(), canonicalWorkspace));
    }

    @Override
    public CommandRunner.CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment)
            throws IOException {
        return dispatch(command, cwd, environment, () -> true);
    }

    CommandRunner.CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment,
            java.util.function.BooleanSupplier admitted) throws IOException {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(cwd, "cwd");
        Objects.requireNonNull(environment, "environment");
        if (command.isEmpty()) {
            throw new IOException("Container command cannot be empty");
        }
        for (String argument : command) {
            if (argument == null || argument.indexOf('\0') >= 0) {
                throw new IOException("Container command arguments cannot be null or contain NUL");
            }
        }
        String containerCwd = containerWorkingDirectory(cwd);
        Path environmentFile = environmentFile(environment);
        String occurrence = UUID.randomUUID().toString().replace("-", "");
        String name = OciExecutionDomain.NAME_PREFIX + occurrence;
        Path containerIdFile = executionControlDirectory.resolve("container-" + occurrence + ".cid");
        List<String> argv = new ArrayList<>();
        argv.add(runtime.toString());
        argv.addAll(connectionArguments);
        argv.add("create");
        argv.add("--name=" + name);
        argv.add("--cidfile=" + containerIdFile);
        argv.add("--label=io.github.ohyusu.longo.boundary=command");
        argv.add("--hostname=longo");
        argv.add("--platform=" + platform);
        argv.add("--pull=never");
        argv.add("--network=none");
        argv.add("--read-only");
        argv.add("--cap-drop=ALL");
        argv.add("--security-opt=no-new-privileges");
        argv.addAll(resources.arguments());
        argv.add("--user=" + user);
        argv.add("--init");
        argv.add("--interactive");
        argv.add("--mount");
        argv.add(bindMount(workspace, containerWorkspacePath));
        for (ProtectedMount protectedMount : protectedMounts) {
            argv.add("--mount");
            argv.add(bindMount(protectedMount.source(), protectedMount.target(), true));
        }
        argv.add("--mount");
        argv.add(bindMount(executionHome, "/home/longo"));
        argv.add("--mount");
        argv.add(bindMount(executionTemporaryDirectory, "/tmp/compileflow"));
        argv.add("--workdir=" + containerCwd);
        argv.add("--env-file=" + environmentFile);
        argv.add("--entrypoint=" + command.get(0));
        argv.add(image);
        argv.addAll(command.subList(1, command.size()));

        OciExecutionDomain domain =
                OciExecutionDomain.prepare(executionControlDirectory, name, recoveryBinding(), environmentFile);
        ControlResult created = null;
        try {
            created = runControl(argv, controlEnvironment, workspace, CREATION_TIMEOUT);
            if (created.exitCode() != 0 || !Files.isRegularFile(containerIdFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Container creation did not produce a verifiable identifier");
            }
            domain.created(Files.readString(containerIdFile, StandardCharsets.UTF_8).trim());
        } catch (IOException | RuntimeException creationFailure) {
            ControlObservation observation = created != null
                    ? new ControlObservation(created.exitCode(), created.output(), created.truncated(),
                            false, true, "EXITED")
                    : creationFailure instanceof ControlFailure failure ? failure.observation
                            : new ControlObservation(null, "", false, false, false, "UNAVAILABLE");
            try {
                recordCreateDiagnostic(domain, observation);
            } catch (IOException | RuntimeException diagnosticFailure) {
                creationFailure.addSuppressed(diagnosticFailure);
            }
            // No start request is sent until the immutable ID is forced to disk.
            // Keep uncertain creation records: a timed-out create can arrive later.
            try {
                recoverExecutionDomains();
            } catch (IOException cleanupFailure) {
                creationFailure.addSuppressed(cleanupFailure);
            }
            throw new CommandRunner.DispatchOutcomeUnknownException("Container creation was not durably confirmed; "
                    + "recovery is required", creationFailure);
        }
        if (!admitted.getAsBoolean()) {
            try {
                recoverExecutionDomains();
            } catch (IOException cleanup) {
                throw new CommandRunner.DispatchOutcomeUnknownException(
                        "Command cancelled after container creation. Cleanup requires reconciliation", cleanup);
            }
            throw new IOException("Command cancelled or expired before container start");
        }
        Process delegate;
        try {
            recordResourceReceipt(domain.containerId());
            domain.starting();
            List<String> start = new ArrayList<>(List.of(runtime.toString()));
            start.addAll(connectionArguments);
            start.addAll(List.of("start", "--attach", "--interactive", domain.containerId()));
            ProcessBuilder builder = new ProcessBuilder(start).directory(workspace.toFile());
            builder.environment().clear();
            builder.environment().putAll(controlEnvironment);
            if (!admitted.getAsBoolean()) throw new IOException("Command expired before container start");
            delegate = builder.start();
        } catch (IOException | RuntimeException failure) {
            throw new CommandRunner.DispatchOutcomeUnknownException("Container start was not confirmed; the "
                    + "persisted execution domain requires recovery", failure);
        }
        long dispatchedAtNanos = System.nanoTime();
        ContainerProcess process = new ContainerProcess(delegate, runtime, domain, environmentFile, containerIdFile,
                controlEnvironment, connectionArguments, configuredEvidence());
        return new CommandRunner.CommandOccurrence(process, dispatchedAtNanos, process);
    }

    /**
     * One private attachment to the original create domain, never a dispatch or settlement receipt.
     * The existing workspace owner retains and reclaims it with its execution-control directory.
     */
    private void recordCreateDiagnostic(OciExecutionDomain domain, ControlObservation observation) throws IOException {
        Path destination = executionControlDirectory.resolve(domain.name() + ".create-diagnostic.json");
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Original OCI create diagnostic already exists");
        }
        Map<String, Object> diagnostic = new LinkedHashMap<>();
        diagnostic.put("schemaVersion", 1);
        diagnostic.put("kind", "OCI_CREATE_CONTROL");
        diagnostic.put("domainName", domain.name());
        diagnostic.put("bindingDigest", recoveryBinding());
        diagnostic.put("status", observation.status());
        diagnostic.put("exitCode", observation.exitCode());
        diagnostic.put("output", observation.output());
        diagnostic.put("truncated", observation.truncated());
        diagnostic.put("timedOut", observation.timedOut());
        diagnostic.put("outputSettled", observation.outputSettled());
        diagnostic.put("timeoutMillis", CREATION_TIMEOUT.toMillis());
        diagnostic.put("captureByteLimit", MAX_CONTROL_OUTPUT_BYTES);
        Path pending = Files.createTempFile(executionControlDirectory, ".create-diagnostic-", ".pending");
        try {
            setOwnerOnly(pending);
            byte[] bytes = CodeJson.write(diagnostic).getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE);
            try (FileChannel directory = FileChannel.open(executionControlDirectory, StandardOpenOption.READ)) {
                directory.force(true);
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private void recordResourceReceipt(String containerId) throws IOException {
        Path pending = Files.createTempFile(executionControlDirectory, "resource-receipt-", ".tmp");
        try {
            Files.writeString(pending,
                    CodeJson.write(Map.of("schemaVersion", 1, "containerId", containerId, "resources",
                            resources.evidence(), "ociArguments", resources.arguments())), StandardCharsets.UTF_8);
            Files.move(pending, executionControlDirectory.resolve("oci-resource-profile.json"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    @Override
    public void requireRecoverableExecutionDomain() {}

    @Override
    public synchronized void recoverExecutionDomains() throws IOException {
        recoverExecutionDomains(runtime, connectionArguments, controlEnvironment, executionControlDirectory,
                workspace, recoveryBinding());
    }

    private static void recoverExecutionDomains(Path runtime, List<String> connectionArguments,
            Map<String, String> controlEnvironment, Path executionControlDirectory, Path workspace, String binding)
            throws IOException {
        try (Stream<Path> files = Files.list(executionControlDirectory)) {
            for (Path path : files
                .filter(value -> value.getFileName().toString().endsWith(".domain"))
                .sorted()
                .toList()) {
                OciExecutionDomain domain = OciExecutionDomain.read(path, binding);
                if (domain.containerId().isEmpty()) {
                    // An absent name cannot prove a lost create request will not arrive.
                    List<String> inspect = new ArrayList<>(List.of(runtime.toString()));
                    inspect.addAll(connectionArguments);
                    inspect.addAll(List.of("inspect", "--format={{.Id}}", domain.name()));
                    String id = singleControlLine(runControl(inspect, controlEnvironment, executionControlDirectory,
                                    CONTROL_TIMEOUT), "Pending OCI domain");
                    domain.created(id);
                }
                if (!removeDomain(runtime, connectionArguments, controlEnvironment, domain)) {
                    throw new IOException("OCI execution domain cleanup is unconfirmed; workspace remains occupied");
                }
                domain.removed();
                Files.deleteIfExists(executionControlDirectory.resolve(
                        "container-" + domain.name().substring(OciExecutionDomain.NAME_PREFIX.length()) + ".cid"));
            }
        }
        OciExecutionDomain.recoverProbes(executionControlDirectory, workspace, binding);
    }

    private String recoveryBinding() {
        return recoveryBinding(runtimeDigest, connectionDigest, workspace);
    }

    private static String recoveryBinding(String runtimeDigest, String connectionDigest, Path workspace) {
        return CodeDigests.sha256(runtimeDigest + "\u0000" + connectionDigest + "\u0000" + workspace);
    }

    @Override
    public String fingerprint() {
        return POLICY_VERSION + '\u0000' + runtimeFamily + '\u0000' + runtimeDigest + '\u0000' + image + '\u0000'
                + platform + '\u0000' + containerWorkspacePath + '\u0000' + resources.memory() + '\u0000'
                + resources.cpus() + '\u0000' + resources.pids() + '\u0000' + connectionDigest + '\u0000'
                + workspaceBindingProofDigest + '\u0000' + imageCommandDigest();
    }

    @Override
    public Map<String, Object> configuredEvidence() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mechanism", "OCI_CONTAINER_COMMAND");
        result.put("resources", resources.evidence());
        result.put("runtimeFamily", runtimeFamily);
        result.put("runtimeDigest", runtimeDigest);
        result.put("imageDigest", image.substring(image.length() - 64));
        result.put("platform", platform);
        result.put("workspacePath", containerWorkspacePath);
        result.put("connectionDigest", connectionDigest);
        result.put("workspaceBinding", workspaceBindingProofDigest == null ? "UNVERIFIED" : "PROVEN");
        result.put("workspaceBindingProofDigest", workspaceBindingProofDigest == null ? "" : workspaceBindingProofDigest);
        result.put("imageCommandProbe", imageCommandPaths.isEmpty() ? "UNAVAILABLE" : "PROVEN");
        result.put("imageCommands", imageCommands());
        result.put("protectedGitMounts", protectedMounts.size());
        result.put("filesystemBoundary", "CONTAINER_ROOT_READ_ONLY_WORKSPACE_WRITE_ROOT_GIT_METADATA_READ_ONLY");
        result.put("networkBoundary", "DENIED");
        result.put("executionDomain", "OCI_CONTAINER");
        result.put("hostCrashRecovery", "PERSISTED_IMMUTABLE_CONTAINER_ID");
        return Map.copyOf(result);
    }

    private String containerWorkingDirectory(Path cwd) throws IOException {
        Path canonical = cwd.toRealPath();
        if (!canonical.startsWith(workspace)) {
            throw new IOException("Container command cwd escapes the workspace");
        }
        Path relative = workspace.relativize(canonical);
        return relative.toString().isEmpty()
                ? containerWorkspacePath
                : containerWorkspacePath + "/" + relative.toString().replace(File.separatorChar, '/');
    }

    @Override
    public Map<String, String> effectiveEnvironment(Map<String, String> environment) throws IOException {
        Map<String, String> translated = new TreeMap<>();
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (ENVIRONMENT_NAME.matcher(name).matches() == false) {
                throw new IOException("Invalid container environment variable name");
            }
            if (HOST_PATH_ENVIRONMENT.contains(name)) {
                continue;
            }
            if (!WORKLOAD_ENVIRONMENT.contains(name)) {
                continue;
            }
            requireEnvironmentValue(value);
            translated.put(name, value);
        }
        translated.put("HOME", "/home/longo");
        translated.put("TMPDIR", "/tmp/compileflow");
        translated.put("GRADLE_USER_HOME", "/home/longo/.gradle");
        translated.put("MAVEN_OPTS", "-Duser.home=/home/longo");
        translated.put("JAVA_TOOL_OPTIONS",
                "-Duser.home=/home/longo" + " -Djava.util.prefs.userRoot=/home/longo/.java/.userPrefs"
                + " -Djava.util.prefs.systemRoot=/home/longo/.java/.systemPrefs"
                + " -Djava.io.tmpdir=/tmp/compileflow");
        translated.put("XDG_CONFIG_HOME", "/home/longo/.config");
        translated.put("XDG_CACHE_HOME", "/home/longo/.cache");
        translated.put("NO_COLOR", "1");
        translated.put("TERM", "dumb");
        translated.put("GIT_OPTIONAL_LOCKS", "0");
        translated.put("GIT_TERMINAL_PROMPT", "0");
        translated.put("GIT_CONFIG_COUNT", "1");
        translated.put("GIT_CONFIG_KEY_0", "safe.directory");
        translated.put("GIT_CONFIG_VALUE_0", containerWorkspacePath);

        return Map.copyOf(translated);
    }

    private Path environmentFile(Map<String, String> environment) throws IOException {
        StringBuilder contents = new StringBuilder();
        new TreeMap<>(effectiveEnvironment(environment)).forEach((name, value) -> contents.append(name).append('=').append(value).append('\n'));
        Path path = Files.createTempFile(executionControlDirectory, "container-environment-", ".list");
        try {
            try {
                Files.setPosixFilePermissions(path,
                        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // create() already rejected hosts without unix identity support.
            }
            Files.writeString(path, contents, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            return path;
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(path);
            throw failure;
        }
    }

    private static void requireEnvironmentValue(String value) throws IOException {
        if (value == null || value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IOException("Container environment values cannot contain NUL or line breaks");
        }
    }

    private static String bindMount(Path source, String target) {
        return bindMount(source, target, false);
    }

    private static String bindMount(Path source, String target, boolean readOnly) {
        return "type=bind,source=" + source + ",target=" + target + (readOnly ? ",readonly" : ",rw");
    }

    private static void requireMountPath(Path path, String name) throws IOException {
        String value = path.toString();
        if (value.indexOf(',') >= 0 || value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IOException("Container " + name + " path is not representable by the OCI mount boundary");
        }
    }

    private static void requireControlPath(Path path) throws IOException {
        String value = path.toString();
        if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IOException("Container control directory path is not safely representable");
        }
    }

    private static String unixIdentity(Path path) throws IOException {
        try {
            Object uid = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            Object gid = Files.getAttribute(path, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            if (!(uid instanceof Number uidNumber) || !(gid instanceof Number gidNumber)) {
                throw new IOException("Container workspace has no numeric unix identity");
            }
            return uidNumber.longValue() + ":" + gidNumber.longValue();
        } catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
            throw new IOException("The OCI command boundary requires unix uid/gid filesystem attributes", unsupported);
        }
    }

    private static Map<String, String> discoveryEnvironment() {
        Map<String, String> result = new LinkedHashMap<>();
        DISCOVERY_ENVIRONMENT
            .stream()
            .sorted()
            .forEach(name -> {
                String value = System.getenv(name);
                if (value != null) {
                    result.put(name, value);
                }
            });
        return result;
    }

    private static Map<String, String> controlEnvironment(Path controlDirectory) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        for (String name : List.of("PATH", "LANG", "LC_ALL", "TMPDIR", "XDG_RUNTIME_DIR")) {
            String value = System.getenv(name);
            if (value != null) {
                result.put(name, value);
            }
        }
        Path home = Files.createDirectories(controlDirectory.resolve("runtime-home"));
        Path config = Files.createDirectories(controlDirectory.resolve("runtime-config"));
        result.put("HOME", home.toString());
        result.put("DOCKER_CONFIG", Files.createDirectories(config.resolve("docker")).toString());
        result.put("XDG_CONFIG_HOME", Files.createDirectories(config.resolve("xdg")).toString());
        result.put("PODMAN_CONNECTIONS_CONF", config.resolve("podman-connections.json").toString());
        return Map.copyOf(result);
    }

    private void proveWorkspaceBinding() throws IOException {
        String occurrence = UUID.randomUUID().toString().replace("-", "");
        String inboundValue = UUID.randomUUID().toString();
        String outboundValue = UUID.randomUUID().toString();
        String inboundName = ".longo-bind-proof-" + occurrence + ".in";
        String outboundName = ".longo-bind-proof-" + occurrence + ".out";
        Path inbound = workspace.resolve(inboundName);
        Path outbound = workspace.resolve(outboundName);
        if (Files.exists(inbound, LinkOption.NOFOLLOW_LINKS) || Files.exists(outbound, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Workspace binding probe paths already exist");
        }
        Path probeMarker = OciExecutionDomain.prepareProbe(executionControlDirectory, occurrence, recoveryBinding());
        CommandRunner.CommandOccurrence probeOccurrence = null;
        boolean dispatchAttempted = false;
        try {
            Files.writeString(inbound, inboundValue, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE);
            setOwnerOnly(inbound);
            if (!Files.isRegularFile(inbound, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Workspace binding input is not a regular file");
            }
            List<String> argv = new ArrayList<>(List.of("/bin/sh"));
            argv.add("-c");
            argv.add(
                    "set -eu; test \"$(cat \"$1\")\" = \"$3\"; printf '%s' \"$4\" > \"$2\"; "
                    + "for tool in java javac mvn gradle node npm bun python python3 git which; do "
                    + "resolved=$(command -v \"$tool\" 2>/dev/null || true); "
                    + "printf 'compileflow-command\\t%s\\t%s\\n' \"$tool\" \"${resolved:--}\"; done");
            argv.add("compileflow-binding-proof");
            argv.add(containerWorkspacePath + "/" + inboundName);
            argv.add(containerWorkspacePath + "/" + outboundName);
            argv.add(inboundValue);
            argv.add(outboundValue);
            dispatchAttempted = true;
            probeOccurrence = dispatch(argv, workspace, Map.of());
            Process probe = probeOccurrence.process();
            ControlResult result;
            try {
                result = collectControl(probe, CONTROL_TIMEOUT);
            } finally {
                if (probe.isAlive()) {
                    probe.destroyForcibly();
                }
            }
            if (result.exitCode() != 0 || result.truncated()) {
                throw new IOException(
                        "OCI runtime did not prove the configured workspace binding: " + safeControlOutput(result.output()));
            }
            if (!Files.isRegularFile(outbound, LinkOption.NOFOLLOW_LINKS)
                    || !Files.readString(outbound, StandardCharsets.UTF_8).equals(outboundValue)) {
                throw new IOException("OCI runtime workspace binding is not bidirectionally observable");
            }
            imageCommandPaths = parseImageCommandProbe(result.output());
            workspaceBindingProofDigest = bindingProofDigest();
        } finally {
            if (!dispatchAttempted || (probeOccurrence != null && probeOccurrence.backendCleanupVerified())) {
                OciExecutionDomain.removeProbe(probeMarker, workspace, occurrence);
            }
        }
    }

    private String bindingProofDigest() {
        return CodeDigests.sha256(String.join("\u0000", POLICY_VERSION, workspace.toString(), runtimeDigest,
                connectionDigest, image, platform, "BIDIRECTIONAL_WORKSPACE_SENTINEL_V1"));
    }

    static Map<String, String> parseImageCommandProbe(String output) {
        Objects.requireNonNull(output, "output");
        Map<String, String> parsed = new LinkedHashMap<>();
        for (String line : output.split("\\R")) {
            String[] fields = line.split("\\t", -1);
            if (fields.length != 3 || !fields[0].equals("compileflow-command")
                    || !PROBED_IMAGE_COMMANDS.contains(fields[1]) || parsed.containsKey(fields[1])) {
                continue;
            }
            String value = fields[2];
            if (value.equals("-") || IMAGE_COMMAND_PATH.matcher(value).matches()) {
                parsed.put(fields[1], value);
            }
        }
        if (parsed.size() != PROBED_IMAGE_COMMANDS.size()) {
            return Map.of();
        }
        return Map.copyOf(parsed);
    }

    private String imageCommands() {
        if (imageCommandPaths.isEmpty()) {
            return "(unavailable)";
        }
        return PROBED_IMAGE_COMMANDS
            .stream()
            .map(command -> command + "="
                    + (imageCommandPaths.get(command).equals("-") ? "(missing)" : imageCommandPaths.get(command)))
            .collect(Collectors.joining(","));
    }

    private String imageCommandDigest() {
        return CodeDigests.sha256(imageCommands());
    }

    private static RuntimeConnection resolveDockerConnection(Path runtime, Map<String, String> environment,
            Path workspace) throws IOException {
        String explicitEndpoint = environment.get("DOCKER_HOST");
        if (explicitEndpoint != null && !explicitEndpoint.isBlank()) {
            return dockerConnection(explicitEndpoint.trim());
        }
        ControlResult result = runControl(List.of(runtime.toString(), "context", "inspect", "--format",
                        "{{.Endpoints.docker.Host}}"), environment, workspace, CONTROL_TIMEOUT);
        String endpoint = singleControlLine(result, "Docker context endpoint");
        return dockerConnection(endpoint);
    }

    private static RuntimeConnection dockerConnection(String endpoint) throws IOException {
        URI uri = parseConnectionUri(endpoint, "Docker context endpoint");
        if (!"unix".equalsIgnoreCase(uri.getScheme()) || uri.getPath() == null || !Path.of(uri.getPath()).isAbsolute()) {
            throw new IOException("Docker context must resolve to an absolute host unix socket");
        }
        return new RuntimeConnection(List.of("--host=" + endpoint), CodeDigests.sha256("docker\u0000" + endpoint));
    }

    private static RuntimeConnection resolvePodmanConnection(Path runtime, Map<String, String> environment,
            Path workspace, Path executionHome, Path executionTemporaryDirectory) throws IOException {
        String namedConnection = environment.get("CONTAINER_CONNECTION");
        boolean named = namedConnection != null && !namedConnection.isEmpty();
        String explicitEndpoint = environment.get("CONTAINER_HOST");
        if (!named && explicitEndpoint != null && !explicitEndpoint.isBlank()) {
            return podmanConnection(explicitEndpoint.trim(), environment.get("CONTAINER_SSHKEY"), workspace,
                    executionHome, executionTemporaryDirectory);
        }
        // Podman gives a non-empty connection name precedence over CONTAINER_HOST.
        // Quote the exact name as a template string literal; never reinterpret or trim it.
        String selection = named ? "eq .Name " + CodeJson.write(namedConnection) : ".Default";
        String description = named ? "Podman named connection" : "Podman default connection";
        ControlResult result = runControl(List.of(runtime.toString(), "system", "connection", "list", "--format",
                        "{{if " + selection + "}}{{printf \"%s\\t%s\" .URI .Identity}}{{end}}"), environment, workspace,
                CONTROL_TIMEOUT);
        String connection = singleControlLine(result, description);
        String[] fields = connection.split("\\t", -1);
        if (fields.length > 2) {
            throw new IOException(description + " has an invalid transport binding");
        }
        String endpoint = fields[0].trim();
        String identity = fields.length == 2 ? fields[1].trim() : null;
        return podmanConnection(endpoint, identity, workspace, executionHome, executionTemporaryDirectory);
    }

    private static RuntimeConnection podmanConnection(String endpoint, String identityValue, Path workspace,
            Path executionHome, Path executionTemporaryDirectory) throws IOException {
        URI uri = parseConnectionUri(endpoint, "Podman connection");
        if ("unix".equalsIgnoreCase(uri.getScheme())) {
            if (uri.getPath() == null || !Path.of(uri.getPath()).isAbsolute()) {
                throw new IOException("Podman unix connection must use an absolute socket path");
            }
            return new RuntimeConnection(List.of("--url=" + endpoint), CodeDigests.sha256("podman\u0000" + endpoint));
        }
        if (!"ssh".equalsIgnoreCase(uri.getScheme()) || !isLoopback(uri.getHost())) {
            throw new IOException("Podman connection must be a host unix socket or loopback Podman Machine SSH");
        }
        if (identityValue == null || identityValue.isBlank()) {
            throw new IOException("Podman Machine connection must pin an SSH identity");
        }
        Path identity = Path.of(identityValue.trim());
        if (!identity.isAbsolute()) {
            throw new IOException("Podman Machine identity must be an absolute path");
        }
        Path canonicalIdentity = identity.toRealPath();
        if (!Files.isRegularFile(canonicalIdentity, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(canonicalIdentity)
                || canonicalIdentity.startsWith(workspace) || canonicalIdentity.startsWith(executionHome)
                || canonicalIdentity.startsWith(executionTemporaryDirectory)) {
            throw new IOException("Podman Machine identity must be a readable host-owned regular file");
        }
        String identityDigest = CodeDigests.sha256(canonicalIdentity);
        return new RuntimeConnection(List.of("--url=" + endpoint, "--identity=" + canonicalIdentity),
                CodeDigests.sha256("podman\u0000" + endpoint + "\u0000" + canonicalIdentity + "\u0000" + identityDigest));
    }

    private static URI parseConnectionUri(String endpoint, String description) throws IOException {
        try {
            URI uri = new URI(endpoint);
            if (uri.getScheme() == null || uri.getFragment() != null) {
                throw new IOException(description + " is not an absolute connection URI");
            }
            return uri;
        } catch (URISyntaxException invalid) {
            throw new IOException(description + " is not a valid URI", invalid);
        }
    }

    private static boolean isLoopback(String host) {
        return host != null
                && (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1")
                || host.equals("[::1]"));
    }

    private static String singleControlLine(ControlResult result, String description) throws IOException {
        if (result.exitCode() != 0 || result.truncated()) {
            throw new IOException(description + " discovery failed: " + safeControlOutput(result.output()));
        }
        List<String> lines = result
            .output()
            .lines()
            .map(String::trim)
            .filter(line -> !line.isEmpty())
            .toList();
        if (lines.size() != 1) {
            throw new IOException(description + " discovery did not produce exactly one value");
        }
        return lines.get(0);
    }

    private static ControlResult runControl(List<String> argv, Map<String, String> environment, Path directory,
            Duration timeout) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(argv).directory(directory.toFile()).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().putAll(environment);
        return collectControl(builder.start(), timeout);
    }

    private static ControlResult collectControl(Process process, Duration timeout) throws IOException {
        BoundedControlCapture capture = new BoundedControlCapture(process.getInputStream());
        BoundedControlCapture errors = new BoundedControlCapture(process.getErrorStream());
        Thread errorReader = new Thread(errors, "longo-oci-control-errors");
        errorReader.setDaemon(true);
        errorReader.start();
        Thread reader = new Thread(capture, "longo-oci-control-output");
        reader.setDaemon(true);
        reader.start();
        boolean exited;
        try {
            exited = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!exited) {
                process.destroyForcibly();
                process.waitFor(REMOVE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }
            reader.join(REMOVE_TIMEOUT.toMillis());
            errorReader.join(REMOVE_TIMEOUT.toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new ControlFailure("Interrupted while waiting for OCI runtime control command", interrupted,
                    controlObservation(process, capture, errors, false, false, "INTERRUPTED"));
        }
        boolean readersSettled = !reader.isAlive() && !errorReader.isAlive();
        boolean outputSettled = readersSettled && capture.failure() == null && errors.failure() == null;
        if (!exited) {
            throw new ControlFailure("OCI runtime control command timed out", null,
                    controlObservation(process, capture, errors, true, outputSettled, "TIMED_OUT"));
        }
        if (!readersSettled) {
            throw new ControlFailure("OCI runtime control output did not settle", null,
                    controlObservation(process, capture, errors, false, false, "OUTPUT_UNSETTLED"));
        }
        if (!outputSettled) {
            throw new ControlFailure("OCI runtime control output could not be read",
                    capture.failure() != null ? capture.failure() : errors.failure(),
                    controlObservation(process, capture, errors, false, false, "OUTPUT_READ_FAILED"));
        }
        return new ControlResult(process.exitValue(), capture.output() + errors.output(),
                capture.truncated() || errors.truncated());
    }

    private static ControlObservation controlObservation(Process process, BoundedControlCapture output,
            BoundedControlCapture errors, boolean timedOut, boolean outputSettled, String status) {
        Integer exitCode = null;
        // ContainerProcess.exitValue() also attempts backend cleanup. A diagnostic must not do that.
        if (!(process instanceof ContainerProcess)) {
            try {
                exitCode = process.exitValue();
            } catch (IllegalThreadStateException stillAlive) {
                // Terminating the local client does not confirm a terminal external operation.
            }
        }
        return new ControlObservation(exitCode, output.output() + errors.output(),
                output.truncated() || errors.truncated(), timedOut, outputSettled, status);
    }

    private static String safeControlOutput(String output) {
        return output.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static void setOwnerOnly(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // create() already rejected hosts without unix identity support.
        }
    }

    private static List<ProtectedMount> protectedMounts(Path workspace, String containerWorkspacePath)
            throws IOException {
        Path dotGit = workspace.resolve(".git");
        if (!Files.exists(dotGit, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        if (Files.isSymbolicLink(dotGit)) {
            throw new IOException("Workspace .git metadata cannot be a symbolic link");
        }
        List<ProtectedMount> result = new ArrayList<>();
        Path canonicalDotGit = dotGit.toRealPath();
        requireMountPath(canonicalDotGit, "Git metadata");
        result.add(new ProtectedMount(canonicalDotGit, containerWorkspacePath + "/.git"));
        if (Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
            Path gitDirectory = resolveGitMetadataPointer(dotGit, "gitdir:");
            addProtectedGitDirectory(result, workspace, containerWorkspacePath, gitDirectory);
            Path commonDirectoryFile = gitDirectory.resolve("commondir");
            if (Files.isRegularFile(commonDirectoryFile, LinkOption.NOFOLLOW_LINKS)) {
                Path commonDirectory = resolvePlainGitPointer(gitDirectory, commonDirectoryFile);
                addProtectedGitDirectory(result, workspace, containerWorkspacePath, commonDirectory);
            }
        }
        return List.copyOf(result);
    }

    private static Path resolveGitMetadataPointer(Path pointer, String prefix) throws IOException {
        String value = readBoundedGitPointer(pointer);
        if (!value.startsWith(prefix)) {
            throw new IOException("Workspace .git metadata pointer is invalid");
        }
        String location = value.substring(prefix.length()).trim();
        if (location.isEmpty() || location.indexOf('\0') >= 0 || location.indexOf('\n') >= 0
                || location.indexOf('\r') >= 0) {
            throw new IOException("Workspace .git metadata pointer is invalid");
        }
        Path candidate = Path.of(location);
        return (candidate.isAbsolute() ? candidate : pointer.getParent().resolve(candidate)).toRealPath();
    }

    private static Path resolvePlainGitPointer(Path base, Path pointer) throws IOException {
        String value = readBoundedGitPointer(pointer);
        if (value.isBlank() || value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IOException("Git common metadata pointer is invalid");
        }
        Path candidate = Path.of(value.trim());
        return (candidate.isAbsolute() ? candidate : base.resolve(candidate)).toRealPath();
    }

    private static String readBoundedGitPointer(Path pointer) throws IOException {
        if (!Files.isRegularFile(pointer, LinkOption.NOFOLLOW_LINKS) || Files.size(pointer) > 4_096) {
            throw new IOException("Git metadata pointer must be a bounded regular file");
        }
        return Files.readString(pointer, StandardCharsets.UTF_8);
    }

    private static void addProtectedGitDirectory(List<ProtectedMount> mounts, Path workspace,
            String containerWorkspacePath, Path metadata) throws IOException {
        if (!metadata.startsWith(workspace) || !Files.isDirectory(metadata, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Git metadata outside the workspace cannot enter the OCI command boundary");
        }
        requireMountPath(metadata, "Git metadata");
        String relative = workspace.relativize(metadata).toString().replace(File.separatorChar, '/');
        String target = relative.isEmpty() ? containerWorkspacePath : containerWorkspacePath + "/" + relative;
        if (mounts
            .stream()
            .noneMatch(mount -> mount.source().equals(metadata))) {
            mounts.add(new ProtectedMount(metadata, target));
        }
    }

    private record RuntimeIdentity(Path executable, String family, String digest) {}

    private record RuntimeConnection(List<String> arguments, String digest) {
        private RuntimeConnection {
            arguments = List.copyOf(arguments);
            Objects.requireNonNull(digest, "digest");
        }

        private static RuntimeConnection resolve(Path runtime, String runtimeFamily, Map<String, String> environment,
                Path workspace, Path executionHome, Path executionTemporaryDirectory) throws IOException {
            return runtimeFamily.equals("docker")
                    ? resolveDockerConnection(runtime, environment, workspace)
                    : resolvePodmanConnection(runtime, environment, workspace, executionHome,
                            executionTemporaryDirectory);
        }
    }

    private record ProtectedMount(Path source, String target) {}

    private record ControlResult(int exitCode, String output, boolean truncated) {}

    private record ControlObservation(Integer exitCode, String output, boolean truncated,
            boolean timedOut, boolean outputSettled, String status) {}

    private static final class ControlFailure extends IOException {
        private final ControlObservation observation;

        private ControlFailure(String message, Throwable cause, ControlObservation observation) {
            super(message, cause);
            this.observation = observation;
        }
    }

    private static final class BoundedControlCapture implements Runnable {
        private final InputStream input;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream(MAX_CONTROL_OUTPUT_BYTES);
        private final AtomicBoolean truncated = new AtomicBoolean();
        private final AtomicReference<IOException> failure = new AtomicReference<>();

        private BoundedControlCapture(InputStream input) {
            this.input = input;
        }

        @Override
        public void run() {
            byte[] buffer = new byte[1_024];
            try (input) {
                for (int read; (read = input.read(buffer)) >= 0; ) {
                    int remaining = MAX_CONTROL_OUTPUT_BYTES - output.size();
                    if (remaining > 0) {
                        output.write(buffer, 0, Math.min(remaining, read));
                    }
                    if (read > remaining) {
                        truncated.set(true);
                    }
                }
            } catch (IOException readFailure) {
                failure.set(readFailure);
            }
        }

        private String output() {
            return output.toString(StandardCharsets.UTF_8);
        }

        private boolean truncated() {
            return truncated.get();
        }

        private IOException failure() {
            return failure.get();
        }
    }

    private static boolean removeDomain(Path runtime, List<String> connectionArguments,
            Map<String, String> controlEnvironment, OciExecutionDomain domain) {
        if (domain.containerId().isEmpty()) {
            return false;
        }
        try {
            if (domain.requiresExitReceipt()) {
                List<String> kill = new ArrayList<>(List.of(runtime.toString()));
                kill.addAll(connectionArguments);
                kill.addAll(List.of("kill", "--signal=KILL", domain.containerId()));
                runControl(kill, controlEnvironment, runtime.getParent(), REMOVE_TIMEOUT);
                List<String> wait = new ArrayList<>(List.of(runtime.toString()));
                wait.addAll(connectionArguments);
                wait.addAll(List.of("wait", domain.containerId()));
                ControlResult exited = runControl(wait, controlEnvironment, runtime.getParent(), REMOVE_TIMEOUT);
                if (exited.exitCode() != 0 || exited.truncated() || !exited.output().trim().matches("[0-9]{1,3}")) {
                    return false;
                }
            }
            // CREATED never crossed the start-request boundary. STARTING needs
            // an engine wait receipt. Persist this before metadata removal, so
            // recovery can handle a lost response after successful removal.
            domain.emptied();
            List<String> remove = new ArrayList<>(List.of(runtime.toString()));
            remove.addAll(connectionArguments);
            // Never use --force: Podman may force-delete storage when its OCI
            // runtime is unavailable, without proving that processes exited.
            remove.addAll(List.of("rm", domain.containerId()));
            runControl(remove, controlEnvironment, runtime.getParent(), REMOVE_TIMEOUT);
            List<String> inspect = new ArrayList<>(List.of(runtime.toString()));
            inspect.addAll(connectionArguments);
            inspect.addAll(List.of("ps", "--all", "--no-trunc", "--filter=id=" + domain.containerId(),
                    "--format={{.ID}}"));
            ControlResult remaining = runControl(inspect, controlEnvironment, runtime.getParent(), REMOVE_TIMEOUT);
            // A healthy empty listing is also a receipt after a prior remover or
            // engine restart. A nonzero exit or lost response proves nothing.
            boolean absent = remaining.exitCode() == 0 && !remaining.truncated() && remaining.output().isBlank();
            if (!absent) {
                // A delayed start may race with wait while the ID still exists.
                // Non-force removal refuses a running container; retry must
                // obtain a new wait receipt instead of trusting the old one.
                domain.removalRacedWithStart();
            }
            return absent;
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private static final class ContainerProcess extends Process implements CommandRunner.Evidence {
        private final Process delegate;
        private final Path runtime;
        private final OciExecutionDomain domain;
        private final Path environmentFile;
        private final Path containerIdFile;
        private final Map<String, String> controlEnvironment;
        private final List<String> connectionArguments;
        private final Map<String, Object> configuredEvidence;
        private final AtomicBoolean removalVerified = new AtomicBoolean();
        private final AtomicBoolean environmentDeleted = new AtomicBoolean();
        private final AtomicBoolean containerIdDeleted = new AtomicBoolean();

        @Override
        public Map<String, Object> snapshot() {
            Map<String, Object> result = new LinkedHashMap<>(configuredEvidence);
            result.put("launchStatus", "STARTED");
            result.put("executionDomainId", domain.containerId());
            result.put("backendCleanup", removalVerified.get() ? "VERIFIED" : "UNVERIFIED");
            return Map.copyOf(result);
        }

        @Override
        public boolean backendCleanupVerified() {
            return removalVerified.get();
        }

        private ContainerProcess(Process delegate, Path runtime, OciExecutionDomain domain, Path environmentFile,
                Path containerIdFile, Map<String, String> controlEnvironment, List<String> connectionArguments,
                Map<String, Object> configuredEvidence) {
            this.delegate = delegate;
            this.runtime = runtime;
            this.domain = domain;
            this.environmentFile = environmentFile;
            this.containerIdFile = containerIdFile;
            this.controlEnvironment = Map.copyOf(controlEnvironment);
            this.connectionArguments = List.copyOf(connectionArguments);
            this.configuredEvidence = Map.copyOf(configuredEvidence);
        }

        @Override
        public OutputStream getOutputStream() {
            return delegate.getOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return delegate.getInputStream();
        }

        @Override
        public InputStream getErrorStream() {
            return delegate.getErrorStream();
        }

        @Override
        public int waitFor() throws InterruptedException {
            int value = delegate.waitFor();
            deleteEnvironmentFile();
            if (!verifyRemoval()) {
                throw new IllegalStateException("Container runtime exited but container removal was not verified");
            }
            return value;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            boolean exited = delegate.waitFor(timeout, unit);
            if (exited) {
                deleteEnvironmentFile();
            }
            return exited && verifyRemoval();
        }

        @Override
        public int exitValue() {
            int value = delegate.exitValue();
            deleteEnvironmentFile();
            if (!verifyRemoval()) {
                throw new IllegalThreadStateException("Container removal has not been verified");
            }
            return value;
        }

        @Override
        public void destroy() {
            terminate(false);
        }

        @Override
        public Process destroyForcibly() {
            terminate(true);
            return this;
        }

        @Override
        public boolean isAlive() {
            if (delegate.isAlive()) {
                return true;
            }
            deleteEnvironmentFile();
            return !verifyRemoval();
        }

        @Override
        public long pid() {
            return delegate.pid();
        }

        @Override
        public ProcessHandle toHandle() {
            return delegate.toHandle();
        }

        @Override
        public Stream<ProcessHandle> children() {
            return Stream.empty();
        }

        @Override
        public Stream<ProcessHandle> descendants() {
            return Stream.empty();
        }

        @Override
        public boolean supportsNormalTermination() {
            return false;
        }

        private void terminate(boolean force) {
            verifyRemoval();
            if (force) {
                delegate.destroyForcibly();
            } else {
                delegate.destroy();
            }
            if (!delegate.isAlive()) {
                deleteEnvironmentFile();
                for (int attempt = 0; attempt < 3 && !verifyRemoval(); attempt++) {
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        private synchronized boolean verifyRemoval() {
            if (removalVerified.get()) {
                return true;
            }
            if (forceRemove()) {
                removalVerified.set(true);
                deleteContainerIdFile();
                return true;
            }
            return false;
        }

        private boolean forceRemove() {
            if (!removeDomain(runtime, connectionArguments, controlEnvironment, domain)) {
                return false;
            }
            try {
                domain.removed();
                return true;
            } catch (IOException failure) {
                return false;
            }
        }

        private void deleteEnvironmentFile() {
            if (!environmentDeleted.compareAndSet(false, true)) {
                return;
            }
            try {
                Files.deleteIfExists(environmentFile);
            } catch (IOException ignored) {
                // The private artifact tree remains host-owned and expires with its workspace.
            }
        }

        private void deleteContainerIdFile() {
            if (!containerIdDeleted.compareAndSet(false, true)) {
                return;
            }
            try {
                Files.deleteIfExists(containerIdFile);
            } catch (IOException ignored) {
                // A private opaque identifier remains within the host-owned evidence tree.
            }
        }
    }
}
