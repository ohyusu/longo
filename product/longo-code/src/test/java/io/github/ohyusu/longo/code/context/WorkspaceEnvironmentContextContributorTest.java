package io.github.ohyusu.longo.code.context;

import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceEnvironmentContextContributorTest {
    @TempDir
    Path workspace;

    @Test
    void publishesBoundedNonSecretFactsAndFlagsJavaHomeMismatch() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.writeString(workspace.resolve("mvnw"), "#!/bin/sh\n");
        WorkspaceEnvironmentContextContributor source = WorkspaceEnvironmentContextContributor.capture(workspace,
                Set.of("PATH", "JAVA_HOME", "LANG"),
                Map.of("PATH", "/secret/path-that-must-not-be-rendered", "JAVA_HOME", "/toolchains/jdk-11", "LANG",
                        "en_US.UTF-8", "DEEPSEEK_API_KEY", "must-not-leak"),
                Map.of("os.name", "Test OS", "os.arch", "arm64", "java.version", "17.0.12", "java.vendor", "Test Vendor",
                        "java.home", "/toolchains/jdk-17"), Instant.parse("2026-08-16T10:00:00Z"));

        List<ContextItem> items = source.contribute(step()).toCompletableFuture().join();

        assertThat(source.identity().id()).isEqualTo("workspace-execution-environment");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).content())
            .contains("hostJVM.version=17.0.12")
            .contains("commandEnvironment.configuredInheritanceKeys=JAVA_HOME,LANG,PATH")
            .contains("commandEnvironment.JAVA_HOME=/toolchains/jdk-11")
            .contains("workspaceRootProjectSignals=mvnw,pom.xml")
            .contains("inherited command JAVA_HOME differs")
            .doesNotContain("must-not-leak")
            .doesNotContain("secret/path-that-must-not-be-rendered");
    }

    @Test
    void excludesJavaHomeWhenTheHostDoesNotAllowItToBeInherited() {
        for (Set<String> allowed : List.of(Set.<String>of(), Set.of("PATH"))) {
            WorkspaceEnvironmentContextContributor source = WorkspaceEnvironmentContextContributor.capture(workspace,
                    allowed, Map.of("JAVA_HOME", "/toolchains/not-inherited-jdk", "PATH", "/host/bin"),
                    Map.of("java.home", "/toolchains/controller-jdk"), Instant.parse("2026-08-16T10:00:00Z"));

            String content = source.contribute(step()).toCompletableFuture().join().get(0).content();
            assertThat(content)
                .contains("commandEnvironment.configuredInheritanceKeys=" + (allowed.isEmpty() ? "(none)" : "PATH"))
                .contains("commandEnvironment.JAVA_HOME=(unset)")
                .doesNotContain("/toolchains/not-inherited-jdk")
                .doesNotContain("inherited command JAVA_HOME differs");
        }
    }

    @Test
    void doesNotClaimMismatchForEquivalentNormalizedJavaHomes() {
        WorkspaceEnvironmentContextContributor source = WorkspaceEnvironmentContextContributor.capture(workspace,
                Set.of("JAVA_HOME"), Map.of("JAVA_HOME", workspace.resolve("jdk/../jdk").toString()),
                Map.of("os.name", "Test OS", "os.arch", "x64", "java.version", "21", "java.vendor", "Test", "java.home",
                        workspace.resolve("jdk").toString()), Instant.parse("2026-08-16T10:00:00Z"));

        String content = source.contribute(step()).toCompletableFuture().join().get(0).content();
        assertThat(content).doesNotContain("warning=");
    }

    @Test
    void distinguishesTheOciCommandWorldFromControllerHostPaths() {
        WorkspaceEnvironmentContextContributor source = WorkspaceEnvironmentContextContributor.capture(workspace,
                Set.of("JAVA_HOME", "PATH"), Map.of("JAVA_HOME", "/opt/host-jdk", "PATH", "/opt/host-bin"),
                Map.of("os.name", "Mac OS X", "os.arch", "arm64", "java.version", "17", "java.vendor", "Test",
                        "java.home", "/opt/controller-jdk"),
                Map.of("mechanism", "OCI_CONTAINER_COMMAND", "platform", "linux/amd64", "workspacePath", "/testbed",
                        "imageCommandProbe", "PROVEN", "imageCommands",
                        "java=/usr/bin/java,mvn=/usr/bin/mvn,which=(missing)"), false,
                Instant.parse("2026-08-16T10:00:00Z"));

        String content = source.contribute(step()).toCompletableFuture().join().get(0).content();

        assertThat(content)
            .contains("command.executionMechanism=OCI_CONTAINER_COMMAND; shellMode=disabled")
            .contains("command.platform=linux/amd64; workspacePath=/testbed")
            .contains("command.imageCommandProbe=PROVEN; commands=java=/usr/bin/java,mvn=/usr/bin/mvn,which=(missing)")
            .contains("controllerHost.platform=Mac OS X; arch=arm64")
            .contains("controllerHostJVM.javaHome=/opt/controller-jdk")
            .contains("commandEnvironment.configuredInheritanceKeys=JAVA_HOME,PATH")
            .contains("commandEnvironment.JAVA_HOME=(image-defined; not inherited)")
            .doesNotContain("/opt/host-jdk")
            .contains("Controller Host paths")
            .contains("do not copy Controller Host paths into a command")
            .contains("Prefer a proven image command")
            .doesNotContain("inherited command JAVA_HOME differs");
    }

    private static HarnessStepContext step() {
        return HarnessStepContext
            .builder(AgentId.of("environment-test-agent"), RunId.of("environment-test-run"),
                    TurnId.of("environment-test-turn"), Instant.parse("2026-08-16T10:00:30Z"))
            .build();
    }
}
