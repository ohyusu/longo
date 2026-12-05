import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.Trees;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.lang.model.element.Modifier;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/**
 * JDK-only regression for CampaignConsumer's complete, unchanged main method.
 * Usage: java --source 17 this-file.java source.java expected-sha256 new-evidence-directory
 * Constructor, business execution, state persistence and JSON encoding are controlled
 * boundaries. Report creation uses real java.nio.file.Files and CREATE_NEW.
 * No packaged application, database, Agent runtime or provider is executed.
 */
public final class CampaignFailureReportTest {
    private static final String OWNER = "CampaignConsumer";
    private static final List<String> CASES = List.of(
            "phase-only", "phase-and-report", "state-and-report", "report-only", "success");

    public static void main(String[] args) throws Exception {
        require(args.length == 3, "Expected source, exact source SHA-256 and new evidence directory");
        Path source = Path.of(args[0]).toAbsolutePath().normalize();
        byte[] original = Files.readAllBytes(source);
        String sourceSha = sha(original);
        require(sourceSha.equals(args[1]), "Actual source differs from its expected identity");
        Path work = Path.of(args[2]).toAbsolutePath().normalize();
        Files.createDirectory(work);
        JavaCompiler compiler = Objects.requireNonNull(ToolProvider.getSystemJavaCompiler(), "A full JDK is required");
        Selection selected = select(compiler, source, new String(original, StandardCharsets.UTF_8));
        Path generated = work.resolve("generated/example/campaign/" + OWNER + ".java");
        Files.createDirectories(generated.getParent());
        Files.writeString(generated, selected.source(), StandardCharsets.UTF_8);
        Files.writeString(work.resolve("selection.txt"),
                "source=" + source + "\nsourceSha256=" + sourceSha
                        + "\nactualMainRange=" + selected.range()
                        + "\nactualMainSha256=" + sha(selected.main().getBytes(StandardCharsets.UTF_8))
                        + "\ngeneratedSha256=" + sha(selected.source().getBytes(StandardCharsets.UTF_8))
                        + "\njavaHome=" + System.getProperty("java.home")
                        + "\nruntime=" + System.getProperty("java.runtime.version") + "\n",
                StandardCharsets.UTF_8);
        Path classes = work.resolve("classes");
        Files.createDirectory(classes);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean compiled;
        try (var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            compiled = compiler.getTask(null, manager, diagnostics,
                    List.of("--release", "17", "-proc:none", "-classpath", classes.toString(), "-d", classes.toString()),
                    null, manager.getJavaFileObjects(generated.toFile())).call();
        }
        require(compiled, "Actual-main fixture did not compile: " + diagnostics.getDiagnostics());
        int passed = 0, failed = 0;
        System.out.println("SOURCE " + sourceSha);
        System.out.println("ACTUAL_MAIN " + selected.range());
        System.out.println("RUNTIME " + System.getProperty("java.runtime.version"));
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[]{classes.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> entry = loader.loadClass("example.campaign." + OWNER);
            for (String name : CASES) {
                try {
                    exercise(entry, name, work.resolve(name));
                    passed++;
                    System.out.println("PASS " + name);
                } catch (Throwable failure) {
                    failed++;
                    System.err.println("FAIL " + name);
                    failure.printStackTrace(System.err);
                }
            }
        }
        require(Arrays.equals(original, Files.readAllBytes(source)), "Source changed during the controlled execution");
        System.out.println("RESULT passed=" + passed + " failed=" + failed + " total=" + CASES.size());
        require(passed == CASES.size() && failed == 0, "Actual main failure-reporting regression failed");
    }

    private static void exercise(Class<?> entry, String name, Path root) throws Exception {
        Files.createDirectory(root);
        entry.getMethod("configure").invoke(null);
        Path output = root.resolve("phase-report.json");
        Throwable thrown = null;
        try {
            entry.getMethod("main", String[].class).invoke(null, (Object) new String[]{
                    name, root.resolve("case.json").toString(), root.resolve("state.json").toString(), output.toString()});
        } catch (InvocationTargetException failure) {
            thrown = failure.getCause();
        }
        Throwable phase = (Throwable) entry.getMethod("sentinel", String.class).invoke(null, "phase");
        Throwable state = (Throwable) entry.getMethod("sentinel", String.class).invoke(null, "state");
        @SuppressWarnings("unchecked")
        Map<String, Object> facts = (Map<String, Object>) entry.getMethod("facts").invoke(null);
        int stateCalls = (Integer) entry.getMethod("stateCalls").invoke(null);
        int reportAttempts = (Integer) entry.getMethod("reportAttempts").invoke(null);
        boolean conflict = name.endsWith("-report") || name.equals("report-only");
        String outputText = Files.isRegularFile(output) ? Files.readString(output) : "";
        Throwable[] suppressed = thrown == null ? new Throwable[0] : thrown.getSuppressed();
        String suppressedTypes = String.join(",", Arrays.stream(suppressed).map(t -> t.getClass().getName()).toList());
        Files.writeString(root.resolve("observation.txt"),
                "case=" + name + "\nthrownType=" + (thrown == null ? "none" : thrown.getClass().getName())
                        + "\nprimaryIsPhase=" + (thrown == phase) + "\nprimaryIsState=" + (thrown == state)
                        + "\nsuppressedTypes=" + suppressedTypes + "\nsuppressedCount=" + suppressed.length
                        + "\nrecordedPassed=" + facts.get("passed") + "\nstateCalls=" + stateCalls
                        + "\nreportAttempts=" + reportAttempts
                        + "\noutputRegular=" + Files.isRegularFile(output)
                        + "\nconflictingOutputPreserved=" + outputText.equals("original report collision")
                        + "\n", StandardCharsets.UTF_8);
        require(reportAttempts == 1, "The real main must attempt report encoding and writing once");
        require(stateCalls == (name.startsWith("phase-") ? 0 : 1), "Actual main must retain state-save ordering");
        require(Files.isRegularFile(output), "The actual successful write or conflicting file must remain");
        if (conflict) require(outputText.equals("original report collision"), "CREATE_NEW must never overwrite an existing report");
        switch (name) {
            case "phase-only" -> {
                require(thrown == phase && suppressed.length == 0, "A phase failure alone must remain primary");
                require(Boolean.FALSE.equals(facts.get("passed")), "Phase failure must be recorded");
            }
            case "phase-and-report", "state-and-report" -> {
                Throwable expected = name.startsWith("phase-") ? phase : state;
                require(thrown == expected, "Report failure must not replace the original " + name + " failure");
                require(suppressed.length == 1 && suppressed[0] instanceof FileAlreadyExistsException,
                        "The real CREATE_NEW failure must be attached to the original failure");
                require(Boolean.FALSE.equals(facts.get("passed"))
                                && expected.getClass().getName().equals(facts.get("failureType")),
                        "The report facts must identify the original failure");
            }
            case "report-only" -> {
                require(thrown instanceof FileAlreadyExistsException && suppressed.length == 0,
                        "A report failure without an earlier failure must still propagate");
                require(Boolean.TRUE.equals(facts.get("passed")), "The controlled phase and state save completed");
            }
            case "success" -> require(thrown == null && Boolean.TRUE.equals(facts.get("passed"))
                            && outputText.contains("passed=true"),
                    "Successful actual main must complete and write its report");
            default -> throw new AssertionError("Unknown case");
        }
    }

    private record Selection(String source, String main, String range) {}

    private static Selection select(JavaCompiler compiler, Path path, String source) throws Exception {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            JavacTask parser = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none"), null,
                    List.of(new javax.tools.SimpleJavaFileObject(path.toUri(), JavaFileObject.Kind.SOURCE) {
                        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
                    }));
            var iterator = parser.parse().iterator();
            require(iterator.hasNext(), "Actual source must contain a compilation unit");
            CompilationUnitTree unit = iterator.next();
            require(!iterator.hasNext() && diagnostics.getDiagnostics().stream()
                    .noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR), "Actual source must parse unambiguously");
            var owners = unit.getTypeDecls().stream().filter(ClassTree.class::isInstance).map(ClassTree.class::cast)
                    .filter(c -> c.getSimpleName().contentEquals(OWNER)).toList();
            require(owners.size() == 1, "Exactly one actual owner is required");
            var methods = owners.get(0).getMembers().stream().filter(MethodTree.class::isInstance)
                    .map(MethodTree.class::cast).filter(m -> m.getName().contentEquals("main")).toList();
            require(methods.size() == 1 && methods.get(0).getBody() != null
                            && methods.get(0).getModifiers().getFlags().containsAll(List.of(Modifier.PUBLIC, Modifier.STATIC)),
                    "Exactly one public static actual main is required");
            var positions = Trees.instance(parser).getSourcePositions();
            int start = Math.toIntExact(positions.getStartPosition(unit, methods.get(0)));
            int end = Math.toIntExact(positions.getEndPosition(unit, methods.get(0)));
            String actualMain = source.substring(start, end);
            String generated = "package example.campaign;\nimport java.nio.file.*;\nimport java.time.Instant;\n"
                    + "import java.util.*;\npublic final class " + OWNER + " {\n"
                    + actualMain + "\n" + BOUNDARIES + "\n}\n";
            return new Selection(generated, actualMain,
                    unit.getLineMap().getLineNumber(start) + "-" + unit.getLineMap().getLineNumber(end - 1));
        }
    }

    private static String sha(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final String BOUNDARIES = """
        private final Path outputPath;
        private final String scenario;
        private final Map<String,Object> facts = new LinkedHashMap<>();
        private static CampaignConsumer current;
        private static RuntimeException phaseFailure;
        private static java.io.IOException stateFailure;
        private static int saves, reports;
        private static final ControlledJson JSON = new ControlledJson();
        private CampaignConsumer(String phase, Path config, Path state, Path output) {
            if (Files.exists(output)) throw new AssertionError("Output must initially be absent");
            scenario = phase; outputPath = output.toAbsolutePath().normalize(); current = this;
        }
        void execute() throws Exception {
            if (scenario.endsWith("-report") || scenario.equals("report-only")) {
                Files.writeString(outputPath, "original report collision", StandardOpenOption.CREATE_NEW);
            }
            if (scenario.startsWith("phase-")) throw phaseFailure;
        }
        void saveState() throws Exception {
            saves++;
            if (scenario.equals("state-and-report")) throw stateFailure;
        }
        public static void configure() {
            current = null; saves = 0; reports = 0;
            phaseFailure = new IllegalStateException("original controlled phase failure");
            stateFailure = new java.io.IOException("original controlled state-save failure");
        }
        public static Throwable sentinel(String kind) { return kind.equals("phase") ? phaseFailure : stateFailure; }
        public static Map<String,Object> facts() { return Map.copyOf(current.facts); }
        public static int stateCalls() { return saves; }
        public static int reportAttempts() { return reports; }
        private static final class ControlledJson {
            byte[] writeValueAsBytes(Object value) {
                reports++;
                return String.valueOf(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        """;
}
