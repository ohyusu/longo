import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import javax.lang.model.element.Modifier;
import javax.tools.*;

/**
 * Standalone JDK-only regression for the actual ManagedCampaignConsumer entry and owner cleanup.
 * Usage: java --source 17 this-file.java source.java expected-sha256 new-evidence-directory
 *
 * Parses the current source, keeps its complete main and the real owner try/catch/finally,
 * and binds every production lexical variable from that source. Only costly phase work,
 * application construction, SQL observation and report I/O are controlled boundaries.
 * This does not execute PostgreSQL, the Agent runtime, a model or a production deployment.
 */
public final class ManagedCampaignFailureEvidenceTest {
    private static final String OWNER = "ManagedCampaignConsumer";
    private static final String QUALIFIED = "example.campaign." + OWNER;

    public static void main(String[] args) throws Exception {
        require(args.length == 3, "Expected source, exact source SHA-256 and new evidence directory");
        Path source = Path.of(args[0]).toAbsolutePath().normalize();
        byte[] original = Files.readAllBytes(source);
        String sha = sha256(original);
        require(sha.equals(args[1]), "Source differs from the planned byte fence");
        Path work = Path.of(args[2]).toAbsolutePath().normalize();
        Files.createDirectory(work);
        JavaCompiler compiler = Objects.requireNonNull(ToolProvider.getSystemJavaCompiler(), "A full JDK is required");
        Selection selected = select(compiler, source, new String(original, StandardCharsets.UTF_8));
        Path candidate = work.resolve("generated/example/campaign/" + OWNER + ".java");
        Files.createDirectories(candidate.getParent());
        String generated = selected.fixture();
        Files.writeString(candidate, generated, StandardCharsets.UTF_8);
        Files.writeString(work.resolve("selection.txt"), "source=" + source + "\nsourceSha256=" + sha
                + "\nruntime=" + System.getProperty("java.runtime.version")
                + "\njavaHome=" + System.getProperty("java.home")
                + "\ngeneratedSha256=" + sha256(generated.getBytes(StandardCharsets.UTF_8))
                + "\n" + selected.coordinates(), StandardCharsets.UTF_8);
        Path classes = work.resolve("classes");
        Files.createDirectory(classes);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean compiled;
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            compiled = compiler.getTask(null, manager, diagnostics,
                    List.of("--release", "17", "-proc:none", "-classpath", classes.toString(), "-d", classes.toString()), null,
                    manager.getJavaFileObjects(candidate.toFile())).call();
        }
        if (!compiled) throw new AssertionError("Generated actual-source fixture did not compile: " + diagnostics.getDiagnostics());
        System.out.println("SOURCE " + sha);
        System.out.println("RUNTIME " + System.getProperty("java.runtime.version"));
        System.out.print(selected.coordinates());
        int passed = 0, failed = 0;
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[]{classes.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> entry = loader.loadClass(QUALIFIED);
            for (String name : List.of("phase-and-observations", "close-and-oracle", "phase-and-report", "success")) {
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
        require(Arrays.equals(original, Files.readAllBytes(source)), "Source changed while its selected code ran");
        System.out.println("RESULT passed=" + passed + " failed=" + failed + " total=4");
        require(failed == 0 && passed == 4, "Actual entry/cleanup regression failed");
    }

    private static void exercise(Class<?> entry, String name, Path root) throws Exception {
        Files.createDirectory(root);
        entry.getMethod("configure", String.class).invoke(null, name);
        Path output = root.resolve("phase-report.json");
        Throwable actual = null;
        try {
            entry.getMethod("main", String[].class).invoke(null, (Object) new String[]{
                    name, root.resolve("case.json").toString(), root.resolve("state.json").toString(), output.toString()});
        } catch (InvocationTargetException failure) {
            actual = failure.getCause();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> facts = (Map<String, Object>) entry.getMethod("facts").invoke(null);
        Throwable phase = (Throwable) entry.getMethod("sentinel", String.class).invoke(null, "phase");
        Throwable close = (Throwable) entry.getMethod("sentinel", String.class).invoke(null, "close");
        Throwable oracle = (Throwable) entry.getMethod("sentinel", String.class).invoke(null, "oracle");
        Throwable adoption = (Throwable) entry.getMethod("sentinel", String.class).invoke(null, "adoption");
        Throwable report = (Throwable) entry.getMethod("sentinel", String.class).invoke(null, "report");
        @SuppressWarnings("unchecked")
        Map<String, Object> recorded = (Map<String, Object>) facts.get("report");
        switch (name) {
            case "phase-and-observations" -> {
                require(actual == phase, "The original phase failure must remain the thrown primary");
                require(suppresses(actual, oracle) && suppresses(actual, adoption),
                        "Both independent observation failures must remain attached");
                require(facts.get("oracleCalls").equals(1) && facts.get("adoptionCalls").equals(1),
                        "A failed oracle must not skip independent approval evidence");
                require(Boolean.FALSE.equals(recorded.get("passed"))
                                && phase.getClass().getName().equals(recorded.get("failureType")),
                        "The actual entry report must identify the phase primary");
            }
            case "close-and-oracle" -> {
                require(actual == close, "Unconfirmed worker shutdown must remain the first failure");
                require(suppresses(actual, oracle), "The independent oracle failure must remain attached");
                require(facts.get("openedCloseCalls").equals(0),
                        "Borrowed opened resources must remain when service stop is unconfirmed");
                require(Boolean.FALSE.equals(recorded.get("passed")), "Unconfirmed cleanup cannot report success");
            }
            case "phase-and-report" -> {
                require(actual == phase, "A failed report write must not replace the phase primary");
                require(suppresses(actual, report), "The report write failure must remain attached");
                require(!Files.exists(output), "The controlled failed write must not fabricate a report");
                require(Boolean.FALSE.equals(recorded.get("passed")), "The actual entry recorded the primary failure");
            }
            case "success" -> {
                require(actual == null, "Successful phase/cleanup/report must complete");
                require(Boolean.TRUE.equals(recorded.get("passed")) && Files.isRegularFile(output),
                        "The actual success path must write its report");
            }
            default -> throw new AssertionError("Unknown controlled case");
        }
        require(facts.get("serviceCloseCalls").equals(1) && facts.get("reportWriteCalls").equals(1),
                "Actual owner shutdown and report write must each be attempted once");
        if (!name.equals("close-and-oracle")) {
            require(facts.get("openedCloseCalls").equals(1), "Confirmed service stop must release its opened application");
            @SuppressWarnings("unchecked") List<String> order = (List<String>) facts.get("order");
            require(order.indexOf("service-close") < order.indexOf("opened-close"), "Worker stop must precede application close");
        }
    }

    private static boolean suppresses(Throwable primary, Throwable expected) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Throwable> queue = new ArrayDeque<>();
        Collections.addAll(queue, primary.getSuppressed());
        while (!queue.isEmpty()) {
            Throwable item = queue.removeFirst();
            if (item == expected) return true;
            if (seen.add(item)) Collections.addAll(queue, item.getSuppressed());
        }
        return false;
    }

    private record Selection(String fixture, String coordinates) {}

    private static Selection select(JavaCompiler compiler, Path path, String source) throws IOException {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none"), null,
                    manager.getJavaFileObjects(path.toFile()));
            List<CompilationUnitTree> units = new ArrayList<>();
            task.parse().forEach(units::add);
            require(units.size() == 1, "Exactly one actual compilation unit is required");
            require(diagnostics.getDiagnostics().stream().noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR),
                    "Actual Java source must parse before selecting any fixture");
            CompilationUnitTree unit = units.get(0);
            List<ClassTree> owners = unit.getTypeDecls().stream().filter(ClassTree.class::isInstance)
                    .map(ClassTree.class::cast).filter(c -> c.getSimpleName().contentEquals(OWNER)).toList();
            require(owners.size() == 1, "Exactly one actual owner class is required");
            ClassTree owner = owners.get(0);
            SourcePositions positions = Trees.instance(task).getSourcePositions();
            MethodTree main = method(owner, "main"), run = method(owner, "run"), check = method(owner, "check");
            require(main.getModifiers().getFlags().contains(Modifier.STATIC), "Actual main must remain static");
            List<? extends StatementTree> statements = run.getBody().getStatements();
            List<TryTree> ownersWithFinally = statements.stream().filter(TryTree.class::isInstance)
                    .map(TryTree.class::cast).filter(t -> t.getFinallyBlock() != null).toList();
            require(ownersWithFinally.size() == 1, "Exactly one direct owner try/finally is required");
            TryTree owned = ownersWithFinally.get(0);
            VariableTree ownerState = variable(statements, "serviceOwner");
            int ownerIndex = statements.indexOf(ownerState), tryIndex = statements.indexOf(owned);
            require(ownerIndex < tryIndex, "The actual owner state must precede its owner try");
            require(statements.subList(ownerIndex, tryIndex).stream().allMatch(VariableTree.class::isInstance),
                    "Only actual adjacent state declarations may precede the selected owner try");
            List<? extends StatementTree> body = owned.getBlock().getStatements();
            require(body.size() >= 2 && body.get(0) instanceof VariableTree, "Actual service acquisition must remain first");
            VariableTree service = (VariableTree) body.get(0);
            require(service.getName().contentEquals("service"), "Actual acquired service variable must match");
            require(body.get(1) instanceof ExpressionStatementTree
                            && ((ExpressionStatementTree) body.get(1)).getExpression() instanceof AssignmentTree,
                    "Actual owner transfer must remain an assignment");
            AssignmentTree transfer = (AssignmentTree) ((ExpressionStatementTree) body.get(1)).getExpression();
            require(transfer.getVariable().toString().equals("serviceOwner")
                            && transfer.getExpression().toString().equals("service"),
                    "The selected service must transfer to its actual owner");
            List<VariableTree> fields = owner.getMembers().stream().filter(VariableTree.class::isInstance)
                    .map(VariableTree.class::cast).toList();
            VariableTree firstField = variable(fields, "phase"), lastField = variable(fields, "activePrincipal");
            String fieldsText = slice(source, unit, positions, firstField, lastField);
            StringBuilder bindings = new StringBuilder(), coordinates = new StringBuilder();
            coordinates.append(coordinate("actual-main", main, unit, positions));
            coordinates.append(coordinate("actual-owner-try", owned, unit, positions));
            coordinates.append(coordinate("actual-owner-state-start", ownerState, unit, positions));
            coordinates.append(coordinate("actual-fields-start", firstField, unit, positions));
            coordinates.append(coordinate("actual-fields-end", lastField, unit, positions));
            for (String name : List.of("target", "adapter", "factory", "opened")) {
                VariableTree declaration = variable(statements, name);
                bindings.append(replaceInitializer(source, unit, positions, declaration, "Boundary." + name + "()")).append('\n');
                coordinates.append(coordinate("external-initializer-" + name, declaration, unit, positions));
            }
            String replacementBody = "{\n"
                    + replaceInitializer(source, unit, positions, service, "Boundary.service()") + "\n"
                    + text(source, unit, positions, body.get(1)) + "\nBoundary.phase();\n}";
            int tryStart = start(unit, positions, owned), bodyStart = start(unit, positions, owned.getBlock());
            int bodyEnd = end(unit, positions, owned.getBlock()), tryEnd = end(unit, positions, owned);
            String actualOwner = source.substring(tryStart, bodyStart) + replacementBody + source.substring(bodyEnd, tryEnd);
            String state = source.substring(start(unit, positions, ownerState), tryStart);
            String runHeader = source.substring(start(unit, positions, run), start(unit, positions, run.getBody()));
            String runText = runHeader + "{\n" + bindings + state + actualOwner + "\n}\n";
            String fixture = "package example.campaign;\nimport java.nio.file.*;\nimport java.util.*;\n"
                    + "import java.util.concurrent.*;\nimport java.util.concurrent.atomic.*;\npublic final class " + OWNER + " {\n"
                    + fieldsText + "\n" + text(source, unit, positions, main) + "\n"
                    + runText + text(source, unit, positions, check) + "\n" + BOUNDARIES + "\n}\n";
            coordinates.append("replacement-policy=only-declared-external-initializers-and-costly-owner-try-body\n");
            coordinates.append("retained-policy=complete-main-and-owner-catch-finally-with-actual-adjacent-state\n");
            return new Selection(fixture, coordinates.toString());
        }
    }

    private static MethodTree method(ClassTree owner, String name) {
        List<MethodTree> found = owner.getMembers().stream().filter(MethodTree.class::isInstance)
                .map(MethodTree.class::cast).filter(m -> m.getName().contentEquals(name)).toList();
        require(found.size() == 1 && found.get(0).getBody() != null, "Exactly one actual method is required: " + name);
        return found.get(0);
    }
    private static VariableTree variable(List<? extends Tree> values, String name) {
        List<VariableTree> found = values.stream().filter(VariableTree.class::isInstance)
                .map(VariableTree.class::cast).filter(v -> v.getName().contentEquals(name)).toList();
        require(found.size() == 1, "Exactly one actual variable is required: " + name);
        return found.get(0);
    }
    private static int start(CompilationUnitTree unit, SourcePositions positions, Tree value) {
        return Math.toIntExact(positions.getStartPosition(unit, value));
    }
    private static int end(CompilationUnitTree unit, SourcePositions positions, Tree value) {
        return Math.toIntExact(positions.getEndPosition(unit, value));
    }
    private static String text(String source, CompilationUnitTree unit, SourcePositions positions, Tree value) {
        return source.substring(start(unit, positions, value), end(unit, positions, value));
    }
    private static String slice(String source, CompilationUnitTree unit, SourcePositions positions, Tree first, Tree last) {
        return source.substring(start(unit, positions, first), end(unit, positions, last));
    }
    private static String replaceInitializer(String source, CompilationUnitTree unit, SourcePositions positions,
                                             VariableTree variable, String replacement) {
        require(variable.getInitializer() != null, "Actual external declaration must have an initializer");
        return source.substring(start(unit, positions, variable), start(unit, positions, variable.getInitializer()))
                + replacement + source.substring(end(unit, positions, variable.getInitializer()), end(unit, positions, variable));
    }
    private static String coordinate(String name, Tree node, CompilationUnitTree unit, SourcePositions positions) {
        return name + "=" + unit.getLineMap().getLineNumber(start(unit, positions, node)) + "-"
                + unit.getLineMap().getLineNumber(end(unit, positions, node) - 1) + "\n";
    }
    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final String BOUNDARIES = """
        private ManagedCampaignConsumer(String phase, Path config, Path stateFile, Path output) {
            this.phase = phase; this.root = output.getParent(); this.stateFile = stateFile; this.outputFile = output;
            this.scope = "owned-fixture"; this.campaign = "owned-campaign"; this.businessKey = "original-key"; this.input = "{}";
            this.configuration = Map.of(); this.state = new LinkedHashMap<>();
            this.state.put("interactionId", "original-interaction");
            Boundary.current = this;
        }
        private Map<String,Object> oracle() throws java.sql.SQLException {
            Boundary.oracleCalls++; Boundary.order.add("oracle");
            if (Boundary.oracleFailure != null) throw Boundary.oracleFailure;
            return Map.of("independentControlledOracle", true);
        }
        private Map<String,Object> approvalAdoption() throws java.sql.SQLException {
            Boundary.adoptionCalls++; Boundary.order.add("adoption");
            if (Boundary.adoptionFailure != null) throw Boundary.adoptionFailure;
            return Map.of("originalControlledApproval", true);
        }
        public static void configure(String name) {
            Boundary.current = null; Boundary.serviceCloseCalls = 0; Boundary.openedCloseCalls = 0;
            Boundary.oracleCalls = 0; Boundary.adoptionCalls = 0; Boundary.reportWriteCalls = 0;
            Boundary.order.clear();
            Boundary.phaseFailure = name.startsWith("phase-") ? new java.util.concurrent.TimeoutException("original phase") : null;
            Boundary.closeFailure = name.equals("close-and-oracle") ? new IllegalStateException("CLOSE_UNCONFIRMED") : null;
            Boundary.oracleFailure = name.equals("phase-and-observations") || name.equals("close-and-oracle")
                    ? new java.sql.SQLException("independent oracle unavailable") : null;
            Boundary.adoptionFailure = name.equals("phase-and-observations")
                    ? new java.sql.SQLException("independent approval observation unavailable") : null;
            Boundary.reportFailure = name.equals("phase-and-report") ? new java.io.IOException("report write unavailable") : null;
        }
        public static Throwable sentinel(String name) {
            return switch(name) {
                case "phase" -> Boundary.phaseFailure; case "close" -> Boundary.closeFailure;
                case "oracle" -> Boundary.oracleFailure; case "adoption" -> Boundary.adoptionFailure;
                case "report" -> Boundary.reportFailure; default -> throw new AssertionError(name);
            };
        }
        public static Map<String,Object> facts() {
            return Map.of("serviceCloseCalls", Boundary.serviceCloseCalls, "openedCloseCalls", Boundary.openedCloseCalls,
                    "oracleCalls", Boundary.oracleCalls, "adoptionCalls", Boundary.adoptionCalls,
                    "reportWriteCalls", Boundary.reportWriteCalls, "order", List.copyOf(Boundary.order),
                    "report", Map.copyOf(Boundary.current.report));
        }
        private static final class Boundary {
            static ManagedCampaignConsumer current;
            static java.util.concurrent.TimeoutException phaseFailure;
            static IllegalStateException closeFailure;
            static java.sql.SQLException oracleFailure, adoptionFailure;
            static java.io.IOException reportFailure;
            static int serviceCloseCalls, openedCloseCalls, oracleCalls, adoptionCalls, reportWriteCalls;
            static final List<String> order = new ArrayList<>();
            static ManagedAgentService service() { return new ManagedAgentService(); }
            static CampaignTarget target() { return new CampaignTarget(); }
            static ManagedCampaignAdapter adapter() { return new ManagedCampaignAdapter(); }
            static ManagedCampaignFactory factory() { return new ManagedCampaignFactory(); }
            static Opened opened() { return new Opened(); }
            static void phase() throws Exception { order.add("phase"); if (phaseFailure != null) throw phaseFailure; }
        }
        private static final class ManagedAgentService {
            void close() {
                Boundary.serviceCloseCalls++; Boundary.order.add("service-close");
                if (Boundary.closeFailure != null) throw Boundary.closeFailure;
            }
        }
        private static final class Opened {
            void close() { Boundary.openedCloseCalls++; Boundary.order.add("opened-close"); }
        }
        private static final class CampaignTarget {
            final AtomicInteger executorEntries = new AtomicInteger(), mutationCallbacks = new AtomicInteger(),
                    publicationsCreated = new AtomicInteger(), lostCommitAcknowledgements = new AtomicInteger();
        }
        private static final class ManagedCampaignAdapter {
            final AtomicInteger dispatchCalls = new AtomicInteger(), receiptQueries = new AtomicInteger();
        }
        private static final class ManagedCampaignFactory {
            final AtomicInteger modelCalls = new AtomicInteger(), readCalls = new AtomicInteger();
        }
        private static final class PGSimpleDataSource {}
        private static final class SessionPrincipal {}
        private static final class Files {
            static Path createDirectories(Path path) throws java.io.IOException {
                return java.nio.file.Files.createDirectories(path);
            }
            static Path write(Path path, byte[] bytes, OpenOption... options) throws java.io.IOException {
                Boundary.reportWriteCalls++; Boundary.order.add("report-write");
                if (Boundary.reportFailure != null) throw Boundary.reportFailure;
                return java.nio.file.Files.write(path, bytes, options);
            }
        }
        private static final class CampaignConsumer {
            static final ControlledSerialization JSON = new ControlledSerialization();
            static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
        }
        private static final class ControlledSerialization {
            byte[] writeValueAsBytes(Object value) {
                return String.valueOf(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        """;
}
