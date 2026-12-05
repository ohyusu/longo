package io.github.ohyusu.longo.code.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class ProjectBaselineTest {
    @TempDir
    Path root;

    @Test
    void redirectedGradleBuildCannotCertifyTheCurrentWorkspace() {
        for (List<String> options :
                List.of(List.of("-p", "../other"), List.of("-p../other"), List.of("-p=../other"),
                        List.of("--project-dir", "../other"), List.of("--project-dir=../other"),
                        List.of("-b", "../other/build.gradle"), List.of("-b../other/build.gradle"),
                        List.of("--build-file", "../other/build.gradle"), List.of("--build-file=../other/build.gradle"),
                        List.of("-c", "../other/settings.gradle"), List.of("-c../other/settings.gradle"),
                        List.of("--settings-file", "../other/settings.gradle"),
                        List.of("--settings-file=../other/settings.gradle"))) {
            List<String> command = new ArrayList<>(List.of("gradle", "test"));
            command.addAll(options);
            assertAmbiguousScope(command, root);
        }
    }

    @Test
    void logicalGradleTaskPathsDoNotEstablishPhysicalDirectoryScope() throws Exception {
        Files.createDirectories(root.resolve("module"));
        Files.createDirectories(root.resolve("actual"));
        Files.writeString(root.resolve("settings.gradle"),
                "include('module')\nproject(':module').projectDir = file('actual')\n");
        for (String task : List.of(":module:test", "module:test", ":module:compileJava", ":test")) {
            assertAmbiguousScope(List.of("gradle", task), root);
            assertAmbiguousScope(List.of("gradle", task), root.resolve("module"));
        }
    }

    @Test
    void gradleOptionValuesAreNotVerificationTasks() {
        for (String option :
                List.of("-g", "--gradle-user-home", "--project-cache-dir", "-P", "--project-prop", "-D", "--system-prop")) {
            var result = classify(root, List.of("gradle", option, "test", "help"));
            assertThat(result.qualified()).as(option).isFalse();
        }
    }

    @Test
    void optionValueDoesNotUpgradeCompilationToBehavioralVerification() {
        var result = classify(root, List.of("gradle", "--gradle-user-home", "test", "compileJava"));
        assertThat(result.qualified()).isTrue();
        assertThat(result.kind()).isEqualTo("GRADLE_COMPILE");
        assertThat(result.scopePaths()).containsExactly(".");
    }

    @Test
    void ordinaryCurrentDirectoryTasksKeepTheirActualScope() throws Exception {
        Path module = Files.createDirectory(root.resolve("module"));
        var test = classify(module, List.of("gradle", "--no-daemon", "test", "--console=plain"));
        assertThat(test.qualified()).isTrue();
        assertThat(test.kind()).isEqualTo("GRADLE");
        assertThat(test.scopePaths()).containsExactly("module");
        var compile = classify(root, List.of("gradle", "-q", "compileJava"));
        assertThat(compile.qualified()).isTrue();
        assertThat(compile.kind()).isEqualTo("GRADLE_COMPILE");
        assertThat(compile.scopePaths()).containsExactly(".");
    }


    @Test
    void equivalentMavenPropertiesNeverPromoteSkippedTests() {
        for (String property : List.of("skipTests=true", "maven.test.skip=true", "skipTests", "maven.test.skip.exec",
                "maven.test.skip.exec=TRUE")) {
            for (List<String> spelling : mavenPropertySpellings(property)) {
                var result = classifyMaven(spelling, "test");
                assertThat(result.qualified()).as(spelling.toString()).isTrue();
                assertThat(result.kind()).as(spelling.toString()).isEqualTo("MAVEN_COMPILE");
            }
        }
    }

    @Test
    void equivalentMavenPropertiesRetainPartialAndExcludedVerification() {
        for (String property : List.of("test=OneTest", "it.test=OneTest", "test")) {
            for (List<String> spelling : mavenPropertySpellings(property)) {
                var result = classifyMaven(spelling, "test");
                assertThat(result.qualified()).as(spelling.toString()).isFalse();
                assertThat(result.reasonCode()).isEqualTo("VALIDATION_PARTIAL_TEST_SELECTION");
            }
        }
        for (String property : List.of("maven.main.skip=true", "maven.compiler.skip=true", "maven.test.failure.ignore=true")) {
            for (List<String> spelling : mavenPropertySpellings(property)) {
                assertThat(classifyMaven(spelling, "test").qualified()).as(spelling.toString()).isFalse();
            }
        }
    }

    @Test
    void mavenTestFiltersCannotCertifyTheEntireSuite() {
        for (String selector : List.of("groups", "excludedGroups", "surefire.includes", "surefire.excludes",
                "surefire.includesFile", "surefire.excludesFile", "surefire.includeJUnit5Engines",
                "surefire.excludeJUnit5Engines", "surefire.suiteXmlFiles", "failsafe.includes", "failsafe.excludes",
                "failsafe.includesFile", "failsafe.excludesFile", "failsafe.includeJUnit5Engines",
                "failsafe.excludeJUnit5Engines", "failsafe.suiteXmlFiles")) {
            for (List<String> spelling : mavenPropertySpellings(selector + "=smoke")) {
                var result = classifyMaven(spelling, "verify");
                assertThat(result.candidate()).as(spelling.toString()).isTrue();
                assertThat(result.qualified()).as(spelling.toString()).isFalse();
                assertThat(result.reasonCode()).isEqualTo("VALIDATION_PARTIAL_TEST_SELECTION");
            }
        }
    }

    @Test
    void mavenFilterNamesInUnrelatedArgumentsDoNotNarrowVerification() {
        for (List<String> options : List.of(List.of("-Dproject.groups=fast"), List.of("-DGroups=fast"),
                List.of("-Dmessage=surefire.includes"), List.of("--settings", "groups=fast"),
                List.of("-Dsurefire.includesFileEncoding=UTF-8"), List.of("-Dgroups="),
                List.of("-Dsurefire.includeJUnit5Engines="), List.of("-DskipITs=false"),
                List.of("-Dmaven.test.skip.exec=false"), List.of("-Dmaven.test.SKIP.exec=true"))) {
            assertThat(classifyMaven(options, "test").qualified()).as(options.toString()).isTrue();
        }
        assertThat(classifyMaven(List.of("-Dgroups=fast"), "compile").kind()).isEqualTo("MAVEN_COMPILE");
        for (List<String> filters : mavenPropertySpellings("skipITs")) {
            assertThat(classifyMaven(filters, "verify").reasonCode()).isEqualTo("VALIDATION_PARTIAL_TEST_SELECTION");
        }
    }

    @Test
    void mavenOptionValuesAreNeverLifecycleGoals() {
        for (String option : List.of("-D", "--define", "-P", "--activate-profiles", "-T", "--threads",
                "-b", "--builder", "-gs", "--global-settings", "-gt", "--global-toolchains",
                "-l", "--log-file", "-s", "--settings", "-t", "--toolchains", "--color")) {
            var result = classifyMaven(List.of(option, "test"), "help:evaluate");
            assertThat(result.qualified()).as(option).isFalse();
            assertThat(result.reasonCode()).isEqualTo("COMMAND_NOT_VALIDATION");
        }
    }

    @Test
    void opaqueMavenSettingsAndToolchainValuesPreserveTheActualGoal() {
        for (List<String> options : List.of(List.of("-t", "test"), List.of("--toolchains", "test"),
                List.of("-gttest"), List.of("--global-toolchains=test"), List.of("-ltest"),
                List.of("--log-file=test"), List.of("--settings=-DskipTests=true"))) {
            var compile = classifyMaven(options, "compile");
            assertThat(compile.qualified()).as(options.toString()).isTrue();
            assertThat(compile.kind()).isEqualTo("MAVEN_COMPILE");
            var test = classifyMaven(options, "test");
            assertThat(test.qualified()).as(options.toString()).isTrue();
            assertThat(test.kind()).isEqualTo("MAVEN");
        }
    }

    @Test
    void mavenSelectedModuleNamedTestDoesNotUpgradeCompilation() throws Exception {
        Files.createDirectory(root.resolve("test"));
        Files.writeString(root.resolve("test/pom.xml"), "<project/>");
        for (String option : List.of("-pl", "--projects")) {
            var compile = classifyMaven(List.of(option, "test"), "compile");
            assertThat(compile.qualified()).isTrue();
            assertThat(compile.kind()).isEqualTo("MAVEN_COMPILE");
            assertThat(compile.scopePaths()).containsExactly("test");
            var test = classifyMaven(List.of(option, "test"), "test");
            assertThat(test.qualified()).isTrue();
            assertThat(test.kind()).isEqualTo("MAVEN");
            assertThat(test.scopePaths()).containsExactly("test");
        }
    }

    @Test
    void ordinaryMavenTestGoalsRemainBehavioralVerification() {
        for (List<String> options : List.of(List.of("-q", "-B", "-ntp"), List.of("--color=never"),
                List.of("--"), List.of("-D", "skipTests=false"), List.of("--define=custom=test"))) {
            var result = classifyMaven(options, "test");
            assertThat(result.qualified()).as(options.toString()).isTrue();
            assertThat(result.kind()).isEqualTo("MAVEN");
            assertThat(result.scopePaths()).containsExactly(".");
        }
    }

    @Test
    void mavenNonExecutionAndUnknownOptionsCannotCertifyValidation() {
        for (List<String> options : List.of(List.of("-emp", "private-value"),
                List.of("--encrypt-password", "private-value"), List.of("--encrypt-master-password=private-value"))) {
            var result = classifyMaven(options, "test");
            assertThat(result.qualified()).isFalse();
            assertThat(result.reasonCode()).isEqualTo("VALIDATION_NOT_EXECUTED");
        }
        for (List<String> options : List.of(List.of("--future-option", "test"), List.of("-s"),
                List.of("--define="))) {
            var result = classifyMaven(options, "--quiet");
            assertThat(result.qualified()).isFalse();
            assertThat(result.reasonCode()).isEqualTo("AMBIGUOUS_VALIDATION_OPTIONS");
        }
    }

    private List<List<String>> mavenPropertySpellings(String property) {
        return List.of(List.of("-D" + property), List.of("-D", property),
                List.of("--define", property), List.of("--define=" + property));
    }

    private ProjectBaseline.VerificationCandidate classifyMaven(List<String> options, String goal) {
        List<String> command = new ArrayList<>(List.of("mvn"));
        command.addAll(options);
        command.add(goal);
        return ProjectBaseline.classifyVerification("maven", root, root, command, "argv");
    }

    private void assertAmbiguousScope(List<String> command, Path cwd) {
        var result = classify(cwd, command);
        assertThat(result.qualified()).as(command.toString()).isFalse();
        assertThat(result.reasonCode()).isEqualTo("AMBIGUOUS_VALIDATION_SCOPE");
        assertThat(result.scopePaths()).isEmpty();
    }

    private ProjectBaseline.VerificationCandidate classify(Path cwd, List<String> command) {
        return ProjectBaseline.classifyVerification("gradle", root, cwd, command, "argv");
    }
}
