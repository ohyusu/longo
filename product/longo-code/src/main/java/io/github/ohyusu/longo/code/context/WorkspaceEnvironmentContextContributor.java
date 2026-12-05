package io.github.ohyusu.longo.code.context;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Bounded task snapshot of non-secret facts that affect Code command execution.
 */
public final class WorkspaceEnvironmentContextContributor implements ContextContributor {
    private static final String CONTRIBUTOR_ID = "workspace-execution-environment";
    private static final List<String> PROJECT_SIGNALS = List.of("mvnw", "mvnw.cmd", "pom.xml", "gradlew", "gradlew.bat",
            "build.gradle", "build.gradle.kts", "package.json", "bun.lock", "bun.lockb", "pnpm-lock.yaml");
    private final ContextItem item;
    private final String digest;

    private WorkspaceEnvironmentContextContributor(ContextItem item, String digest) {
        this.item = Objects.requireNonNull(item, "item");
        this.digest = Objects.requireNonNull(digest, "digest");
    }

    public static WorkspaceEnvironmentContextContributor capture(Path workspace, Set<String> inheritedEnvironmentKeys) {
        return capture(workspace, inheritedEnvironmentKeys, Map.of("mechanism", "HOST_PROCESS"), false);
    }

    public static WorkspaceEnvironmentContextContributor capture(Path workspace, Set<String> inheritedEnvironmentKeys,
            Map<String, Object> commandEvidence, boolean shellEnabled) {
        Map<String, String> properties = new LinkedHashMap<>();
        for (String name : List.of("os.name", "os.arch", "java.version", "java.vendor", "java.home")) {
            properties.put(name, System.getProperty(name, ""));
        }
        return capture(workspace, inheritedEnvironmentKeys, System.getenv(), properties, commandEvidence, shellEnabled,
                Instant.now());
    }

    public static WorkspaceEnvironmentContextContributor capture(Path workspace, Set<String> inheritedEnvironmentKeys,
            Map<String, String> environment, Map<String, String> properties, Instant observedAt) {
        return capture(workspace, inheritedEnvironmentKeys, environment, properties, Map.of("mechanism", "HOST_PROCESS"),
                false, observedAt);
    }

    static WorkspaceEnvironmentContextContributor capture(Path workspace, Set<String> inheritedEnvironmentKeys,
            Map<String, String> environment, Map<String, String> properties, Map<String, Object> commandEvidence,
            boolean shellEnabled, Instant observedAt) {
        Path root = Objects.requireNonNull(workspace, "workspace").toAbsolutePath().normalize();
        List<String> keys =
                new ArrayList<>(Objects.requireNonNull(inheritedEnvironmentKeys, "inheritedEnvironmentKeys"));
        keys.sort(Comparator.naturalOrder());
        Map<String, String> exactEnvironment = Objects.requireNonNull(environment, "environment");
        Map<String, String> exactProperties = Objects.requireNonNull(properties, "properties");
        Map<String, Object> exactCommandEvidence = Objects.requireNonNull(commandEvidence, "commandEvidence");
        String mechanism = fact(exactCommandEvidence, "mechanism");
        boolean isolated = mechanism.equals("OCI_CONTAINER_COMMAND");
        List<String> projectSignals = PROJECT_SIGNALS
            .stream()
            .filter(name -> Files.isRegularFile(root.resolve(name), LinkOption.NOFOLLOW_LINKS))
            .toList();
        String javaHome = !isolated && keys.contains("JAVA_HOME") ? safe(exactEnvironment.get("JAVA_HOME")) : "";
        String hostJavaHome = safe(exactProperties.get("java.home"));
        StringBuilder content = new StringBuilder();
        content
            .append("Longo Code command-environment snapshot for this task.\n")
            .append(
                    "These are Host-observed context facts, not authorization and not proof that a tool exists "
                    + "or a command will succeed.")
            .append('\n')
            .append(
                    "This snapshot is private execution context. Never mention recording, inspecting, or "
                    + "remembering it in user-visible progress or the final answer.")
            .append('\n')
            .append("command.executionMechanism=")
            .append(mechanism.isEmpty() ? "UNKNOWN" : mechanism)
            .append("; shellMode=")
            .append(shellEnabled ? "enabled" : "disabled")
            .append('\n');
        if (isolated) {
            content
                .append("command.platform=")
                .append(fact(exactCommandEvidence, "platform"))
                .append("; workspacePath=")
                .append(fact(exactCommandEvidence, "workspacePath"))
                .append('\n');
            content
                .append("command.imageCommandProbe=")
                .append(fact(exactCommandEvidence, "imageCommandProbe"))
                .append("; commands=")
                .append(fact(exactCommandEvidence, "imageCommands"))
                .append('\n');
        }
        content
            .append(isolated ? "controllerHost.platform=" : "platform=")
            .append(safe(exactProperties.get("os.name")))
            .append("; arch=")
            .append(safe(exactProperties.get("os.arch")))
            .append('\n')
            .append(isolated ? "controllerHostJVM.version=" : "hostJVM.version=")
            .append(safe(exactProperties.get("java.version")))
            .append("; vendor=")
            .append(safe(exactProperties.get("java.vendor")))
            .append('\n')
            .append(isolated ? "controllerHostJVM.javaHome=" : "hostJVM.javaHome=")
            .append(hostJavaHome)
            .append('\n')
            .append("commandEnvironment.configuredInheritanceKeys=")
            .append(keys.isEmpty() ? "(none)" : String.join(",", keys))
            .append('\n')
            .append("commandEnvironment.JAVA_HOME=")
            .append(isolated ? "(image-defined; not inherited)" : javaHome.isEmpty() ? "(unset)" : javaHome)
            .append('\n')
            .append("workspaceRootProjectSignals=")
            .append(projectSignals.isEmpty() ? "(none)" : String.join(",", projectSignals))
            .append('\n');
        if (isolated) {
            content.append(
                    "warning=run_command executes inside the declared OCI platform. Controller Host paths, including "
                    + "controllerHostJVM.javaHome, are not valid command paths. The image's PATH, JAVA_HOME and "
                    + "installed toolchains are authoritative; do not copy Controller Host paths into a command. "
                    + "Prefer a proven image command when a project wrapper depends on a listed missing helper. "
                    + "If a direct argv command reports a missing image toolchain, retain that failure as evidence "
                    + "instead of retrying it through a shell wrapper.");
            content.append('\n');
        } else if (!javaHome.isEmpty() && !hostJavaHome.isEmpty() && !samePath(javaHome, hostJavaHome)) {
            content.append(
                    "warning=The inherited command JAVA_HOME differs from the JVM running Longo. Do not "
                    + "assume they provide the same JDK; use project configuration or one explicit diagnostic "
                    + "before selecting a workaround.");
            content.append('\n');
        }
        String value = content.toString();
        String digest = CodeDigests.sha256("compileflow-workspace-execution-environment-v1\n" + value);
        ContextItem item = ContextItem
            .builder("snapshot", value, Objects.requireNonNull(observedAt, "observedAt"))
            .metadata(Map.of("snapshot.sha256", digest, "environment.keys", Integer.toString(keys.size()),
                    "project.signals", Integer.toString(projectSignals.size())))
            .build();
        return new WorkspaceEnvironmentContextContributor(item, digest);
    }

    private static String fact(Map<String, Object> evidence, String name) {
        Object value = evidence.get(name);
        return value instanceof String text ? safe(text) : "";
    }

    @Override
    public ContributionIdentity identity() {
        return new ContributionIdentity(CONTRIBUTOR_ID, "1-" + digest.substring(0, 16), Optional.of(digest));
    }

    @Override
    public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
        Objects.requireNonNull(context, "context");
        return CompletableFuture.completedFuture(List.of(item));
    }

    private static boolean samePath(String left, String right) {
        try {
            Path leftPath = Path.of(left).toAbsolutePath().normalize();
            Path rightPath = Path.of(right).toAbsolutePath().normalize();
            if (Files.exists(leftPath) && Files.exists(rightPath)) {
                return leftPath.toRealPath().equals(rightPath.toRealPath());
            }
            return leftPath.equals(rightPath);
        } catch (IOException | RuntimeException invalid) {
            return left.equals(right);
        }
    }

    private static String safe(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder result = new StringBuilder(Math.min(value.length(), 4_096));
        for (int offset = 0; offset < value.length() && result.length() < 4_096; ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            int type = Character.getType(codePoint);
            boolean unsafe = Character.isISOControl(codePoint) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
            result.append(unsafe ? '�' : new String(Character.toChars(codePoint)));
        }
        return result.toString().strip();
    }
}
