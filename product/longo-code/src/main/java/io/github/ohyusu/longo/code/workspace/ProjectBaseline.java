package io.github.ohyusu.longo.code.workspace;

import java.util.ArrayList;
import java.util.stream.Collectors;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Small, deterministic project validation baseline without loading build tooling.
 */
public final class ProjectBaseline {
    private static final int MAX_BUILD_FILE_BYTES = 1_048_576;
    private static final Set<String> MAVEN_TEST_FILTER_PROPERTIES = Set.of(
            "groups", "excludedGroups",
            "surefire.includes", "surefire.excludes", "surefire.includesFile", "surefire.excludesFile",
            "surefire.includeJUnit5Engines", "surefire.excludeJUnit5Engines", "surefire.suiteXmlFiles",
            "failsafe.includes", "failsafe.excludes", "failsafe.includesFile", "failsafe.excludesFile",
            "failsafe.includeJUnit5Engines", "failsafe.excludeJUnit5Engines", "failsafe.suiteXmlFiles");
    private static final List<String> ROOT_NODE_TEST_FILES = List.of("test.js", "test.mjs", "test.cjs");
    private static final List<String> MARKERS = List.of("pom.xml", "mvnw", "mvnw.cmd", "settings.gradle",
            "settings.gradle.kts", "build.gradle", "build.gradle.kts", "gradlew", "gradlew.bat", "verify.sh",
            "package.json", "test.js", "test.mjs", "test.cjs");

    private ProjectBaseline() {
    }

    public static Map<String, Object> capture(Path root) {
        List<String> markers = MARKERS
            .stream()
            .filter(marker -> regularFile(root.resolve(marker)))
            .toList();
        boolean maven = markers
            .stream()
            .anyMatch(marker -> marker.equals("pom.xml") || marker.startsWith("mvnw"));
        boolean gradle = markers
            .stream()
            .anyMatch(marker -> marker.endsWith(".gradle") || marker.endsWith(".gradle.kts")
                    || marker.startsWith("gradlew"));
        String buildSystem = maven && gradle ? "mixed" : maven ? "maven" : gradle ? "gradle" : "unknown";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("buildSystem", buildSystem);
        result.put("markers", markers);
        result.put("multiModuleHint", multiModule(root, maven, gradle));
        result.put("javaRuntimeFeature", Runtime.version().feature());
        result.put("suggestedValidationArgv", validationCommand(root, buildSystem));
        return result;
    }

    public static VerificationCandidate classifyVerification(String buildSystem, Path root, Path cwd,
            List<String> command, String mode) {
        if (!mode.equals("argv")) {
            return VerificationCandidate.rejected("UNCLASSIFIED_SHELL",
                    "Shell commands are not admitted as verification");
        }
        String executable = Path.of(command.get(0)).getFileName().toString().toLowerCase(Locale.ROOT);
        if (workspaceRootVerifyScript(root, cwd, command, executable)) {
            return VerificationCandidate.accepted("PROJECT_VERIFY_SCRIPT",
                    "The workspace-root verify.sh completed without arguments", List.of("."));
        }
        if (workspaceRootNodeTest(root, cwd, command, executable)) {
            String script = workspacePath(root, cwd, command.get(1));
            return VerificationCandidate.accepted("NODE_TEST",
                    "Node executed a workspace-root test script without arguments",
                    ROOT_NODE_TEST_FILES.contains(script) ? List.of(".") : List.of(script));
        }
        if ((executable.equals("node") || executable.equals("node.exe")) && command.size() == 3
                && command.get(1).equals("--check")) {
            String script = workspacePath(root, cwd, command.get(2));
            if (script.isEmpty() || !javascriptSource(script) || !regularFile(root.resolve(script))) {
                return VerificationCandidate.rejected("VALIDATION_SCOPE_OUTSIDE_WORKSPACE",
                        "node --check did not name a JavaScript source inside the workspace");
            }
            return VerificationCandidate.accepted("JAVASCRIPT_SYNTAX",
                    "Node checked the syntax of one explicitly scoped JavaScript source", List.of(script));
        }
        if ((executable.equals("javac") || executable.equals("javac.exe"))
                && command.stream().skip(1).anyMatch(ProjectBaseline::javaSourceArgument)) {
            List<String> sources = javacSourceArguments(command.subList(1, command.size()))
                .stream()
                .map(argument -> workspacePath(root, cwd, argument))
                .filter(path -> !path.isEmpty())
                .distinct()
                .sorted()
                .toList();
            if (sources.isEmpty()) {
                return VerificationCandidate.rejected("VALIDATION_SCOPE_OUTSIDE_WORKSPACE",
                        "javac did not name a Java source inside the workspace");
            }
            if (command.stream().skip(1).anyMatch(argument -> argument.startsWith("@"))) {
                return VerificationCandidate.notAccepted("JAVA_COMPILE", "AMBIGUOUS_VALIDATION_OPTIONS",
                        "javac argument-file options were not inspected for compilation mode", sources);
            }
            if (javacSkipsCompilation(command.subList(1, command.size()))) {
                return VerificationCandidate.notAccepted("JAVA_COMPILE", "VALIDATION_NOT_EXECUTED",
                        "javac declaration printing or annotation-processing-only mode does not compile sources",
                        sources);
            }
            return VerificationCandidate.accepted("JAVA_COMPILE", "javac compiled explicitly scoped Java sources",
                    sources);
        }
        if ((executable.equals("git") || executable.equals("git.exe"))
                && command.subList(1, command.size()).equals(List.of("diff", "--check"))) {
            return VerificationCandidate.accepted("GIT_DIFF_CHECK", "git diff --check validated patch whitespace",
                    List.of(workspaceDirectory(root, cwd)));
        }
        if ((buildSystem.equals("maven") || buildSystem.equals("mixed"))
                && (executable.equals("mvn") || executable.equals("mvn.cmd") || executable.equals("mvnw")
                || executable.equals("mvnw.cmd"))) {
            MavenArguments invocation;
            try {
                invocation = mavenArguments(command.subList(1, command.size()));
            } catch (IllegalArgumentException ambiguous) {
                return VerificationCandidate.notAccepted("MAVEN", "AMBIGUOUS_VALIDATION_OPTIONS",
                        "Maven options could not be separated from validation goals", List.of(workspaceDirectory(root, cwd)));
            }
            List<String> arguments = invocation.options();
            List<String> goals = invocation.goals();
            boolean validationGoal = goals.stream().anyMatch(ProjectBaseline::mavenCompilationLifecycleGoal);
            if (arguments.stream().anyMatch(ProjectBaseline::mavenDoesNotExecuteGoals)) {
                return validationGoal
                        ? VerificationCandidate.notAccepted("MAVEN", "VALIDATION_NOT_EXECUTED",
                                "Maven help or version mode does not execute validation goals",
                                List.of(workspaceDirectory(root, cwd)))
                        : VerificationCandidate.rejected("VALIDATION_NOT_EXECUTED",
                                "Maven help or version mode does not execute validation goals");
            }
            if (arguments.stream().anyMatch(ProjectBaseline::mavenIgnoresBuildFailure)) {
                return validationGoal
                        ? VerificationCandidate.notAccepted("MAVEN", "VALIDATION_FAILURE_IGNORED",
                                "Maven fail-never mode cannot establish that validation succeeded",
                                List.of(workspaceDirectory(root, cwd)))
                        : VerificationCandidate.rejected("VALIDATION_FAILURE_IGNORED",
                                "Maven fail-never mode cannot establish that validation succeeded");
            }
            if (arguments.stream().anyMatch(ProjectBaseline::mavenUsesPartialReactor)) {
                return validationGoal
                        ? VerificationCandidate.notAccepted("MAVEN", "AMBIGUOUS_VALIDATION_SCOPE",
                                "Maven non-recursive or resumed reactor execution does not cover the inferred scope",
                                List.of(workspaceDirectory(root, cwd)))
                        : VerificationCandidate.rejected("AMBIGUOUS_VALIDATION_SCOPE",
                                "Maven non-recursive or resumed reactor execution does not cover the inferred scope");
            }
            MavenScope mavenScope = mavenScopes(root, cwd, arguments);
            if (!validationGoal) {
                return VerificationCandidate.rejected("COMMAND_NOT_VALIDATION",
                        "The Maven command does not establish exact project validation evidence");
            }
            if (!mavenScope.valid()) {
                return VerificationCandidate.notAccepted("MAVEN", "AMBIGUOUS_VALIDATION_SCOPE",
                        "The Maven reactor selection does not establish one exact workspace scope",
                        List.of(workspaceDirectory(root, cwd)));
            }
            boolean executesTests = goals.stream().anyMatch(ProjectBaseline::mavenTestExecutionGoal);
            boolean partialSelection = arguments.stream().anyMatch(ProjectBaseline::mavenNarrowsTestSelection);
            if (executesTests && !partialSelection && arguments.stream().noneMatch(ProjectBaseline::mavenSkipsValidation)
                    && arguments.stream().noneMatch(ProjectBaseline::mavenInvalidatesCompilationEvidence)) {
                return VerificationCandidate.accepted("MAVEN",
                        "Maven test or later verification lifecycle goal completed", mavenScope.scopePaths());
            }
            if ((!executesTests || arguments.stream().anyMatch(ProjectBaseline::mavenSkipsTestExecution))
                    && goals.stream().anyMatch(ProjectBaseline::mavenCompilationLifecycleGoal)
                    && arguments.stream().noneMatch(ProjectBaseline::mavenSkipsValidationExceptTestExecution)
                    && arguments.stream().noneMatch(ProjectBaseline::mavenInvalidatesCompilationEvidence)) {
                return VerificationCandidate.accepted("MAVEN_COMPILE",
                        "Maven lifecycle compilation completed without executing tests", mavenScope.scopePaths());
            }
            if (partialSelection) {
                return VerificationCandidate.notAccepted("MAVEN", "VALIDATION_PARTIAL_TEST_SELECTION",
                        "Maven test selection options do not establish full suite coverage", mavenScope.scopePaths());
            }
            if (arguments.stream().anyMatch(ProjectBaseline::mavenInvalidatesCompilationEvidence)) {
                return VerificationCandidate.notAccepted("MAVEN", "VALIDATION_COMPILATION_EXCLUDED",
                        "Maven options prevented complete compilation or reliable test failure reporting",
                        mavenScope.scopePaths());
            }
            return VerificationCandidate.notAccepted("MAVEN", "VALIDATION_TESTS_NOT_EXECUTED",
                    "The Maven command did not execute a complete recognized test lifecycle", mavenScope.scopePaths());
        }
        if ((buildSystem.equals("gradle") || buildSystem.equals("mixed"))
                && (executable.equals("gradle") || executable.equals("gradle.bat") || executable.equals("gradlew")
                || executable.equals("gradlew.bat"))) {
            return classifyGradleVerification(root, cwd, command.subList(1, command.size()));
        }
        return VerificationCandidate.rejected("COMMAND_NOT_VALIDATION",
                "The settled command is not a recognized project validation command");
    }

    private static boolean javaSourceArgument(String argument) {
        return !argument.startsWith("-") && argument.toLowerCase(Locale.ROOT).endsWith(".java");
    }

    private static List<String> javacSourceArguments(List<String> arguments) {
        var sources = new ArrayList<String>();
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            if (javacOptionTakesValue(argument)) {
                index++;
            } else if (javaSourceArgument(argument)) {
                sources.add(argument);
            }
        }
        return sources;
    }

    private static boolean javacSkipsCompilation(List<String> arguments) {
        boolean processingOnly = false;
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            if (javacOptionTakesValue(argument)) {
                index++;
                continue;
            }
            if (argument.equals("-Xprint")) {
                return true;
            }
            if (argument.equals("-proc:only")) {
                processingOnly = true;
            } else if (argument.equals("-proc:none") || argument.equals("-proc:full")) {
                processingOnly = false;
            }
        }
        return processingOnly;
    }

    private static boolean javacOptionTakesValue(String argument) {
        return switch (argument) {
            case "-d", "-s", "-h", "-encoding", "-classpath", "-cp", "--class-path",
                    "-sourcepath", "--source-path", "-processorpath", "--processor-path",
                    "--processor-module-path", "-processor", "-bootclasspath", "--boot-class-path",
                    "-extdirs", "-endorseddirs", "-profile", "--module-source-path", "--module-path", "-p",
                    "--upgrade-module-path", "--system", "--module-version", "--module", "-m",
                    "--add-modules", "--limit-modules", "--default-module-for-created-files",
                    "--add-exports", "--add-reads", "--patch-module", "--release", "--source", "-source",
                    "--target", "-target", "-Xmaxerrs", "-Xmaxwarns", "-Xstdout" -> true;
            default -> false;
        };
    }

    private static boolean javascriptSource(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        return normalized.endsWith(".js") || normalized.endsWith(".mjs") || normalized.endsWith(".cjs");
    }

    private static boolean workspaceRootVerifyScript(Path root, Path cwd, List<String> command, String executable) {
        if (!regularFile(root.resolve("verify.sh"))) {
            return false;
        }
        if (command.size() == 1) {
            return executable.equals("verify.sh") && workspacePath(root, cwd, command.get(0)).equals("verify.sh");
        }
        if (command.size() == 2 && (executable.equals("sh") || executable.equals("bash"))) {
            return workspacePath(root, cwd, command.get(1)).equals("verify.sh");
        }
        return false;
    }

    private static boolean workspaceRootNodeTest(Path root, Path cwd, List<String> command, String executable) {
        if (!executable.equals("node") && !executable.equals("node.exe") || command.size() != 2) {
            return false;
        }
        String script = workspacePath(root, cwd, command.get(1));
        return conventionalRootNodeTest(script) && regularFile(root.resolve(script));
    }

    private static boolean conventionalRootNodeTest(String script) {
        if (ROOT_NODE_TEST_FILES.contains(script)) {
            return true;
        }
        if (script.contains("/") || script.contains("\\")) {
            return false;
        }
        String normalized = script.toLowerCase(Locale.ROOT);
        boolean javascript = normalized.endsWith(".js") || normalized.endsWith(".mjs") || normalized.endsWith(".cjs");
        return javascript
                && (normalized.startsWith("test-") || normalized.startsWith("test_") || normalized.contains(".test.")
                || normalized.contains(".spec."));
    }

    /** Separates goals from CLI option values without reading private settings or toolchain files. */
    private static MavenArguments mavenArguments(List<String> arguments) {
        Set<String> values = Set.of("-D", "--define", "-P", "--activate-profiles", "-T", "--threads",
                "-b", "--builder", "-f", "--file", "-gs", "--global-settings", "-gt", "--global-toolchains",
                "-l", "--log-file", "-pl", "--projects", "-rf", "--resume-from", "-s", "--settings",
                "-t", "--toolchains");
        Set<String> optionalValues = Set.of("--color", "-emp", "--encrypt-master-password", "-ep", "--encrypt-password");
        Set<String> flags = Set.of("-B", "--batch-mode", "-C", "--strict-checksums", "-c", "--lax-checksums",
                "-N", "--non-recursive", "-U", "--update-snapshots", "-V", "--show-version", "-X", "--debug",
                "-am", "--also-make", "-amd", "--also-make-dependents", "-e", "--errors", "-fae", "--fail-at-end",
                "-ff", "--fail-fast", "-fn", "--fail-never", "-h", "--help", "-itr", "--ignore-transitive-repositories",
                "-nsu", "--no-snapshot-updates", "-ntp", "--no-transfer-progress", "-o", "--offline", "-q", "--quiet",
                "-v", "--version", "--raw-streams", "-r", "--resume", "-cpu", "--check-plugin-updates",
                "-llr", "--legacy-local-repository", "-npr", "--no-plugin-registry", "-npu", "--no-plugin-updates",
                "-up", "--update-plugins");
        List<String> goals = new ArrayList<>();
        List<String> options = new ArrayList<>();
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            if (argument.equals("--")) {
                goals.addAll(arguments.subList(index + 1, arguments.size()));
                break;
            }
            if (!argument.startsWith("-")) {
                goals.add(argument);
                continue;
            }
            String option = argument;
            String value = null;
            if (argument.startsWith("--") && argument.contains("=")) {
                int separator = argument.indexOf('=');
                option = argument.substring(0, separator);
                value = argument.substring(separator + 1);
            } else if (!values.contains(argument) && !optionalValues.contains(argument) && !flags.contains(argument)) {
                // Longest short option first: -gt is not -g, and -emp is not -e.
                for (String prefix : List.of("-emp", "-ep", "-gs", "-gt", "-pl", "-rf", "-D", "-P", "-T",
                        "-b", "-f", "-l", "-s", "-t")) {
                    if (argument.startsWith(prefix) && argument.length() > prefix.length()) {
                        option = prefix;
                        value = argument.substring(prefix.length());
                        if (value.startsWith("=")) value = value.substring(1);
                        break;
                    }
                }
            }
            if (values.contains(option) || optionalValues.contains(option)) {
                if (value == null && index + 1 < arguments.size() && !arguments.get(index + 1).startsWith("-")) {
                    value = arguments.get(++index);
                }
                if (value == null && values.contains(option) || value != null && value.isEmpty()) {
                    throw new IllegalArgumentException("Missing Maven option value");
                }
                if (option.equals("-D") || option.equals("--define")) {
                    options.add("-D" + (value.contains("=") ? value : value + "=true"));
                } else {
                    options.add(Set.of("-f", "--file", "-pl", "--projects", "-rf", "--resume-from").contains(option)
                            ? argument : option);
                    if ((argument.equals("-pl") || argument.equals("--projects")) && value != null) options.add(value);
                }
            } else if (flags.contains(option) && value == null) {
                options.add(option);
            } else {
                throw new IllegalArgumentException("Unrecognized Maven option");
            }
        }
        return new MavenArguments(List.copyOf(goals), List.copyOf(options));
    }

    private record MavenArguments(List<String> goals, List<String> options) {}

    private static boolean mavenDoesNotExecuteGoals(String argument) {
        return Set.of("-h", "--help", "-v", "--version", "-emp", "--encrypt-master-password", "-ep", "--encrypt-password")
            .contains(argument);
    }

    private static boolean mavenIgnoresBuildFailure(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        return normalized.equals("-fn") || normalized.equals("--fail-never");
    }

    private static boolean mavenUsesPartialReactor(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        return argument.equals("-N") || normalized.equals("--non-recursive") || normalized.equals("-r")
                || normalized.equals("--resume") || normalized.equals("-rf") || normalized.startsWith("-rf")
                || normalized.equals("--resume-from") || normalized.startsWith("--resume-from=");
    }

    private static boolean mavenCompilationLifecycleGoal(String argument) {
        if (argument.startsWith("-") || argument.contains(":")) {
            return false;
        }
        return Set
            .of("compile", "test-compile", "test", "verify", "package", "install")
            .contains(argument.toLowerCase(Locale.ROOT));
    }

    private static boolean mavenTestExecutionGoal(String argument) {
        // A directly invoked plugin goal does not run preceding lifecycle
        // phases and may test bytecode left by an earlier source revision.
        return Set.of("test", "verify", "package", "install").contains(argument);
    }

    private static MavenScope mavenScopes(Path root, Path cwd, List<String> arguments) {
        Set<String> scopes = new LinkedHashSet<>();
        boolean selectionSeen = false;
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            String normalized = argument.toLowerCase(Locale.ROOT);
            if (normalized.equals("-f") || normalized.equals("--file") || normalized.startsWith("--file=")
                    || (normalized.startsWith("-f") && !Set.of("-fae", "-ff", "-fn").contains(normalized))
                    || normalized.startsWith("--projects=")
                    || (normalized.startsWith("-pl") && !normalized.equals("-pl"))) {
                return MavenScope.invalid();
            }
            if (!normalized.equals("-pl") && !normalized.equals("--projects")) {
                continue;
            }
            if (selectionSeen) {
                return MavenScope.invalid();
            }
            selectionSeen = true;
            if (++index >= arguments.size()) {
                return MavenScope.invalid();
            }
            String selector = arguments.get(index);
            if (selector.isBlank() || selector.contains(",") || selector.startsWith(":") || selector.startsWith("!")
                    || selector.startsWith("?") || selector.startsWith("@")) {
                return MavenScope.invalid();
            }
            String scope = workspacePath(root, cwd, selector);
            if (scope.isEmpty() || scope.equals(".") || !regularFile(root.resolve(scope).resolve("pom.xml"))) {
                return MavenScope.invalid();
            }
            scopes.add(scope);
        }
        return new MavenScope(true,
                scopes.isEmpty() ? List.of(workspaceDirectory(root, cwd)) : scopes.stream().sorted().toList());
    }

    private static boolean mavenSkipsValidation(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        return mavenSkipsTestExecution(argument)
                || normalized.equals("-dmaven.test.failure.ignore=true")
                || normalized.equals("-dtestfailureignore=true")
                || normalized.equals("-dsurefire.failifnospecifiedtests=false")
                || normalized.equals("-dfailifnotests=false") || normalized.startsWith("-dtest=")
                || normalized.startsWith("-dit.test=");
    }

    private static boolean mavenNarrowsTestSelection(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("-dtest=") || normalized.startsWith("-dit.test=")) {
            return true;
        }
        if (mavenTrueProperty(argument, "-DskipITs=")) {
            return true;
        }
        // Plugin executions may be bound to a custom lifecycle phase. The command alone
        // cannot establish whole-suite coverage when a Surefire or Failsafe filter is set.
        int equals = argument.indexOf('=');
        return argument.startsWith("-D") && equals > 2 && equals < argument.length() - 1
                && MAVEN_TEST_FILTER_PROPERTIES.contains(argument.substring(2, equals));
    }

    private static boolean mavenSkipsTestExecution(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        return normalized.equals("-dskiptests") || normalized.equals("-dskiptests=true")
                || normalized.equals("-dmaven.test.skip") || normalized.equals("-dmaven.test.skip=true")
                || mavenTrueProperty(argument, "-Dmaven.test.skip.exec=");
    }

    private static boolean mavenTrueProperty(String argument, String prefix) {
        return argument.startsWith(prefix) && argument.substring(prefix.length()).equalsIgnoreCase("true");
    }

    private static boolean mavenSkipsValidationExceptTestExecution(String argument) {
        return mavenSkipsValidation(argument) && !mavenSkipsTestExecution(argument);
    }

    private static boolean mavenInvalidatesCompilationEvidence(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        return normalized.equals("-dmaven.main.skip") || normalized.equals("-dmaven.main.skip=true")
                || normalized.equals("-dmaven.compiler.skip") || normalized.equals("-dmaven.compiler.skip=true")
                || normalized.startsWith("-dtest=") || normalized.startsWith("-dit.test=")
                || normalized.equals("-dmaven.test.failure.ignore=true")
                || normalized.equals("-dtestfailureignore=true");
    }

    private static boolean gradleVerificationTask(String argument) {
        if (argument.startsWith("-")) {
            return false;
        }
        return gradleBehavioralTask(argument) || gradleCompilationTask(argument);
    }

    private static boolean gradleBehavioralTask(String argument) {
        return Set
            .of("test", "integrationtest", "functionaltest", "check", "build")
            .contains(gradleTaskName(argument));
    }

    private static boolean gradleCompilationTask(String argument) {
        return Set
            .of("compilejava", "compiletestjava", "compilekotlin", "compiletestkotlin", "compilegroovy",
                    "compiletestgroovy", "compilescala", "compiletestscala", "assemble")
            .contains(gradleTaskName(argument));
    }

    private static VerificationCandidate classifyGradleVerification(Path root, Path cwd, List<String> arguments) {
        List<String> requestedTasks = gradleRequestedTasks(arguments);
        List<String> requestedScopes = List.of(workspaceDirectory(root, cwd));
        // Gradle project paths are logical names: settings may remap projectDir.
        // Static command inspection cannot turn a selected or redirected build into file scope.
        if (arguments.stream().anyMatch(ProjectBaseline::gradleChangesBuildScope)
                || requestedTasks.stream().anyMatch(task -> task.contains(":"))) {
            return VerificationCandidate.notAccepted("GRADLE", "AMBIGUOUS_VALIDATION_SCOPE",
                    "Gradle build selection or project-qualified tasks do not establish an exact workspace scope",
                    List.of());
        }
        if (arguments.stream().anyMatch(ProjectBaseline::gradleDoesNotExecuteTasks)) {
            return requestedTasks.isEmpty()
                    ? VerificationCandidate.rejected("VALIDATION_NOT_EXECUTED",
                            "Gradle dry-run, help, version, status, or stop mode does not execute validation tasks")
                    : VerificationCandidate.notAccepted("GRADLE", "VALIDATION_NOT_EXECUTED",
                            "Gradle dry-run, help, version, status, or stop mode does not execute validation tasks",
                            requestedScopes);
        }
        if (arguments.stream().anyMatch(ProjectBaseline::gradleDoesNotExecuteTests)) {
            return VerificationCandidate.notAccepted("GRADLE", "VALIDATION_TESTS_NOT_EXECUTED",
                    "Gradle test dry-run mode selects tests without executing them", requestedScopes);
        }
        if (arguments.stream().anyMatch(ProjectBaseline::gradleNarrowsTestSelection)) {
            return VerificationCandidate.notAccepted("GRADLE", "VALIDATION_PARTIAL_TEST_SELECTION",
                    "Gradle command-line test filters do not establish full task-scope verification", requestedScopes);
        }
        GradleExclusions exclusions = gradleExclusions(arguments);
        if (!exclusions.valid()) {
            return requestedTasks.isEmpty()
                    ? VerificationCandidate.rejected("AMBIGUOUS_VALIDATION_OPTIONS",
                            "Gradle task exclusions could not be classified exactly")
                    : VerificationCandidate.notAccepted("GRADLE", "AMBIGUOUS_VALIDATION_OPTIONS",
                            "Gradle task exclusions could not be classified exactly", requestedScopes);
        }
        List<String> activeTasks =
                requestedTasks
            .stream()
            .filter(argument -> !exclusions.tasks().contains(gradleTaskName(argument)))
            .toList();
        if (activeTasks.isEmpty()) {
            return requestedTasks.isEmpty()
                    ? VerificationCandidate.rejected("COMMAND_NOT_VALIDATION",
                            "No recognized Gradle validation task remains after exclusions")
                    : VerificationCandidate.notAccepted("GRADLE", "VALIDATION_TESTS_NOT_EXECUTED",
                            "No recognized Gradle validation task remains after exclusions", requestedScopes);
        }
        if (exclusions.tasks().stream().anyMatch(ProjectBaseline::gradleExclusionInvalidatesCompilation)) {
            return VerificationCandidate.notAccepted("GRADLE", "VALIDATION_COMPILATION_EXCLUDED",
                    "Gradle excluded a task required to establish current compilation evidence", requestedScopes);
        }
        Set<String> activeNames = activeTasks
            .stream()
            .map(ProjectBaseline::gradleTaskName)
            .collect(Collectors.toUnmodifiableSet());
        boolean behavioral = activeNames
                    .stream()
                    .anyMatch(name -> name.equals("test") || name.equals("integrationtest")
                            || name.equals("functionaltest"))
                || (activeNames.stream().anyMatch(name -> name.equals("check") || name.equals("build"))
                && !exclusions.tasks().contains("test") && !exclusions.tasks().contains("check"));
        if (behavioral) {
            return VerificationCandidate.accepted("GRADLE", "Gradle executed a behavioral validation task",
                    requestedScopes);
        }
        boolean compilation = activeNames.stream().anyMatch(ProjectBaseline::gradleCompilationTask)
                || activeNames.contains("build") && !exclusions.tasks().contains("assemble");
        if (compilation) {
            return VerificationCandidate.accepted("GRADLE_COMPILE",
                    "Gradle completed compilation or assembly without complete behavioral checks", requestedScopes);
        }
        return VerificationCandidate.notAccepted("GRADLE", "VALIDATION_TESTS_NOT_EXECUTED",
                "The remaining Gradle tasks do not establish recognized validation evidence", requestedScopes);
    }

    private static boolean gradleDoesNotExecuteTasks(String argument) {
        return Set
            .of("-m", "--dry-run", "--task-graph", "-h", "--help", "-?", "-v", "--version", "--status", "--stop")
            .contains(argument.toLowerCase(Locale.ROOT));
    }

    private static boolean gradleDoesNotExecuteTests(String argument) {
        return argument.equalsIgnoreCase("--test-dry-run");
    }

    private static boolean gradleNarrowsTestSelection(String argument) {
        String normalized = argument.toLowerCase(Locale.ROOT);
        return normalized.equals("--tests") || normalized.startsWith("--tests=");
    }

    private static boolean gradleExclusionInvalidatesCompilation(String task) {
        return Set
            .of("compilejava", "compiletestjava", "compilekotlin", "compiletestkotlin", "compilegroovy",
                    "compiletestgroovy", "compilescala", "compiletestscala", "classes", "testclasses")
            .contains(task);
    }

    private static GradleExclusions gradleExclusions(List<String> arguments) {
        Set<String> excluded = new LinkedHashSet<>();
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            if (argument.equals("-x") || argument.equals("--exclude-task")) {
                if (++index >= arguments.size() || arguments.get(index).isBlank()
                        || arguments.get(index).startsWith("-")) {
                    return GradleExclusions.invalid();
                }
                excluded.add(gradleTaskName(arguments.get(index)));
            } else if (argument.startsWith("--exclude-task=")) {
                String task = argument.substring("--exclude-task=".length());
                if (task.isBlank()) {
                    return GradleExclusions.invalid();
                }
                excluded.add(gradleTaskName(task));
            } else if (argument.startsWith("-x") && argument.length() > 2) {
                excluded.add(gradleTaskName(argument.substring(2)));
            }
        }
        return new GradleExclusions(true, excluded);
    }

    private static boolean gradleChangesBuildScope(String argument) {
        return argument.startsWith("-p") || argument.startsWith("-b") || argument.startsWith("-c")
                || Set.of("--project-dir", "--build-file", "--settings-file").contains(argument)
                || argument.startsWith("--project-dir=") || argument.startsWith("--build-file=")
                || argument.startsWith("--settings-file=");
    }

    private static List<String> gradleRequestedTasks(List<String> arguments) {
        List<String> tasks = new ArrayList<>();
        Set<String> valueOptions = Set.of("-g", "--gradle-user-home", "--project-cache-dir", "--console",
                "--warning-mode", "--max-workers", "--priority", "-D", "--system-prop", "-P", "--project-prop", "-I",
                "--init-script", "-x", "--exclude-task", "--tests", "--include-build", "-F", "--dependency-verification",
                "-M", "--write-verification-metadata", "--update-locks");
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            if (valueOptions.contains(argument)) {
                index++;
            } else if (gradleVerificationTask(argument)) {
                tasks.add(argument);
            }
        }
        return List.copyOf(tasks);
    }

    private static String gradleTaskName(String argument) {
        String task = argument.toLowerCase(Locale.ROOT);
        int separator = task.lastIndexOf(':');
        return separator >= 0 ? task.substring(separator + 1) : task;
    }

    private static String workspacePath(Path root, Path cwd, String value) {
        try {
            Path canonicalRoot = Files.exists(root, LinkOption.NOFOLLOW_LINKS) ? root.toRealPath() : root.normalize();
            Path candidate = Path.of(value);
            Path resolved = candidate.isAbsolute() ? candidate.normalize() : cwd.resolve(candidate).normalize();
            if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
                resolved = resolved.toRealPath();
            }
            if (!resolved.startsWith(canonicalRoot)) {
                return "";
            }
            return canonicalRoot.relativize(resolved).toString().replace(canonicalRoot.getFileSystem().getSeparator(), "/");
        } catch (IOException | RuntimeException invalid) {
            return "";
        }
    }

    private static String workspaceDirectory(Path root, Path cwd) {
        String relative = root.relativize(cwd).toString().replace(root.getFileSystem().getSeparator(), "/");
        return relative.isEmpty() ? "." : relative;
    }

    private record MavenScope(boolean valid, List<String> scopePaths) {
        private MavenScope {
            scopePaths = List.copyOf(scopePaths);
        }

        private static MavenScope invalid() {
            return new MavenScope(false, List.of());
        }
    }

    private record GradleExclusions(boolean valid, Set<String> tasks) {
        private GradleExclusions {
            tasks = Set.copyOf(tasks);
        }

        private static GradleExclusions invalid() {
            return new GradleExclusions(false, Set.of());
        }
    }

    public record VerificationCandidate(boolean candidate, boolean qualified, String kind, String reasonCode,
            String explanation, List<String> scopePaths) {
        public VerificationCandidate {
            scopePaths = List.copyOf(scopePaths);
        }

        static VerificationCandidate accepted(String kind, String explanation, List<String> scopePaths) {
            return new VerificationCandidate(true, true, kind, "RECOGNIZED_VALIDATION_COMMAND", explanation, scopePaths);
        }

        static VerificationCandidate notAccepted(String kind, String reasonCode, String explanation,
                List<String> scopePaths) {
            return new VerificationCandidate(true, false, kind, reasonCode, explanation, scopePaths);
        }

        static VerificationCandidate rejected(String reasonCode, String explanation) {
            return new VerificationCandidate(false, false, "NONE", reasonCode, explanation, List.of());
        }

        public Map<String, Object> toMap(boolean accepted) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("candidate", candidate);
            result.put("accepted", accepted);
            result.put("kind", kind);
            result.put("scopePaths", scopePaths);
            result.put("reasonCode", accepted ? "VERIFICATION_ACCEPTED" : reasonCode);
            result.put("explanation", explanation);
            return Map.copyOf(result);
        }
    }

    private static boolean multiModule(Path root, boolean maven, boolean gradle) {
        if (maven && contains(root.resolve("pom.xml"), "<module>")) {
            return true;
        }
        return gradle
                && (contains(root.resolve("settings.gradle"), "include")
                || contains(root.resolve("settings.gradle.kts"), "include"));
    }

    private static List<String> validationCommand(Path root, String buildSystem) {
        if (buildSystem.equals("maven")) {
            return List.of(regularFile(root.resolve("mvnw")) ? "./mvnw" : "mvn", "-q", "test");
        }
        if (buildSystem.equals("gradle")) {
            return List.of(regularFile(root.resolve("gradlew")) ? "./gradlew" : "gradle", "test");
        }
        if (regularFile(root.resolve("verify.sh"))) {
            return List.of("./verify.sh");
        }
        for (String script : ROOT_NODE_TEST_FILES) {
            if (regularFile(root.resolve(script))) {
                return List.of("node", script);
            }
        }
        return List.of();
    }

    private static boolean regularFile(Path file) {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(file);
    }

    private static boolean contains(Path file, String token) {
        if (!regularFile(file)) {
            return false;
        }
        try {
            long size = Files.size(file);
            if (size > MAX_BUILD_FILE_BYTES) {
                return false;
            }
            byte[] content = Files.readAllBytes(file);
            return new String(content, StandardCharsets.UTF_8).contains(token);
        } catch (IOException ignored) {
            return false;
        }
    }
}
