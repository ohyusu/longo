package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Runs the standalone child-collect consumer with the production JAR-only publication boundary.
 * Each scenario owns a fresh physical database; only the two crash phases share their original data.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
class ChildCollectDeadlineConformanceTest {
    private static final String MAIN =
            "io.github.ohyusu.longo.durable.postgres.ChildCollectDeadlineProbe";
    private static final List<String> SCENARIOS = List.of(
            "late-wake", "observe-ack-loss", "parent-lock", "expired-receipt",
            "settled-work", "clock-regression", "deadline-equality");

    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"INTERPRETED", "COMPILED"})
    void originalChildDeliveryDeadlineScenariosPassInIndependentJvm(String mode) throws Exception {
        Path logs = logs(mode);
        String classpath = compileConsumer(logs);
        for (String scenario : SCENARIOS) {
            try (OwnedDatabase database = createOwnedDatabase()) {
                Path log = logs.resolve(scenario + ".log");
                run(classpath, database, log, 0, scenario, mode);
                assertPass(log, scenario, mode);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERPRETED", "COMPILED"})
    void committedChildDeliverySurvivesAbruptJvmDeathAfterDeadline(String mode) throws Exception {
        Path logs = logs(mode);
        // Both JVMs use these exact frozen JARs and the original checkpoint and database.
        String classpath = compileConsumer(logs);
        Path checkpoint = temporary.resolve("original-checkpoint.json");
        try (OwnedDatabase database = createOwnedDatabase()) {
            Path prepareLog = logs.resolve("crash-prepare.log");
            long originalPid = run(classpath, database, prepareLog, 71,
                    "crash-prepare", checkpoint.toString(), mode);
            assertThat(Files.isRegularFile(checkpoint, LinkOption.NOFOLLOW_LINKS)).isTrue();
            byte[] originalCheckpoint = Files.readAllBytes(checkpoint);
            assertThat(originalCheckpoint).isNotEmpty();
            assertThat(Files.readAllLines(prepareLog).stream()
                    .filter(line -> line.startsWith(
                            "CHECKPOINT original-delivery-committed collect-pending deadline="))
                    .toList()).hasSize(1);
            assertThat(Files.readAllLines(prepareLog).stream()
                    .filter(line -> line.startsWith("PASS ")).toList()).isEmpty();

            Path resumeLog = logs.resolve("crash-resume.log");
            long restartedPid = run(classpath, database, resumeLog, 0,
                    "crash-resume", checkpoint.toString(), mode);
            assertThat(restartedPid).isNotEqualTo(originalPid);
            assertPass(resumeLog, "crash-resume", mode);
            assertThat(Files.readAllBytes(checkpoint)).containsExactly(originalCheckpoint);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERPRETED", "COMPILED"})
    void multipleOriginalChildrenRetainIndependentFactsAndAdoptOnce(String mode) throws Exception {
        Path logs = logs(mode);
        String classpath = compileConsumer(logs);
        for (String scenario : List.of("both-pending", "dispatch-ack-loss", "mixed-unknown", "cancel-late")) {
            try (OwnedDatabase database = createOwnedDatabase()) {
                Path log = logs.resolve(scenario + ".log");
                run(classpath, database, log, 0, "multi:" + scenario, mode);
                assertPass(log, scenario, mode);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERPRETED", "COMPILED"})
    void multipleOriginalChildrenSurviveDispatchAndAdoptionCrashBoundaries(String mode) throws Exception {
        Path logs = logs(mode);
        String classpath = compileConsumer(logs);
        for (String boundary : List.of("dispatch", "adoption")) {
            try (OwnedDatabase database = createOwnedDatabase()) {
                Path checkpoint = temporary.resolve(boundary + "-multi-child-checkpoint.json");
                Path prepare = logs.resolve(boundary + "-crash-prepare.log");
                long originalPid = run(classpath, database, prepare, 71,
                        "multi:" + boundary + "-crash-prepare", mode, checkpoint.toString());
                byte[] original = Files.readAllBytes(checkpoint);
                assertThat(original).isNotEmpty();
                assertThat(Files.readAllLines(prepare).stream().filter(line -> line.startsWith("CHECKPOINT ")).toList())
                        .hasSize(1);
                assertThat(Files.readAllLines(prepare).stream().filter(line -> line.startsWith("PASS ")).toList()).isEmpty();
                Path resume = logs.resolve(boundary + "-crash-resume.log");
                long nextPid = run(classpath, database, resume, 0,
                        "multi:" + boundary + "-crash-resume", mode, checkpoint.toString());
                assertThat(nextPid).isNotEqualTo(originalPid);
                assertPass(resume, boundary + "-crash-resume", mode);
                assertThat(Files.readAllBytes(checkpoint)).containsExactly(original);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERPRETED", "COMPILED"})
    void originalRuntimeJarLossAndReplacementFailClosedThenOriginalRunResumes(String mode) throws Exception {
        Path logs = logs(mode);
        String classpath = compileConsumer(logs);
        List<Path> runtime = java.util.Arrays.stream(classpath.split(Pattern.quote(File.pathSeparator), -1))
                .map(Path::of).toList();
        Path consumer = runtime.get(0);
        // SnakeYAML belongs to the actual declared Skills closure; this JSON-only fixture never loads a skill.
        // Public load must still reject its missing complete-JAR entry before opening any bundle or worker.
        Path dependency = runtime.stream()
                .filter(path -> path.getFileName().toString().startsWith("snakeyaml-engine-"))
                .findFirst().orElseThrow(() -> new AssertionError("Expected actual SnakeYAML Engine runtime JAR"));
        byte[] originalApplication = Files.readAllBytes(consumer);
        byte[] originalDependency = Files.readAllBytes(dependency);
        Path heldDependency = dependency.resolveSibling(dependency.getFileName() + ".held");
        Path checkpoint = temporary.resolve("retained-artifact-checkpoint.json");
        Path bundle = temporary.resolve("original-release-bundles");

        try (OwnedDatabase database = createOwnedDatabase()) {
            Path prepare = logs.resolve("artifact-prepare.log");
            long originalPid = run(classpath, database, prepare, 71,
                    "artifact:prepare", mode, checkpoint.toString(), bundle.toString());
            byte[] originalCheckpoint = Files.readAllBytes(checkpoint);
            byte[] parentManifest = Files.readAllBytes(bundle.resolve("parent/release.json"));
            byte[] targetManifest = Files.readAllBytes(bundle.resolve("target/release.json"));
            assertThat(originalCheckpoint).isNotEmpty();
            assertThat(Files.readAllLines(prepare).stream().filter(line -> line.startsWith(
                    "CHECKPOINT two-child-results-committed adoption-pending")).toList()).hasSize(1);
            ArtifactDatabaseState committed = artifactState(database);
            assertThat(committed.runs()).as("Original parent and two child Runs").isEqualTo(3);
            assertThat(committed.adoptions()).isZero();

            Path missing = logs.resolve("artifact-missing.log");
            long missingPid;
            Files.move(dependency, heldDependency);
            try {
                assertThat(dependency).doesNotExist();
                missingPid = run(classpath, database, missing, 0,
                        "artifact:reject-missing", mode, checkpoint.toString(), bundle.toString());
                assertPass(missing, "artifact-missing", mode);
                assertThat(artifactState(database)).as("Rejected classpath must not advance original durable facts")
                        .isEqualTo(committed);
            } finally {
                Files.move(heldDependency, dependency);
            }
            assertThat(Files.readAllBytes(dependency)).containsExactly(originalDependency);

            Path changed = logs.resolve("artifact-changed.log");
            long changedPid;
            replaceWithDifferentApplicationJar(consumer, originalApplication);
            try {
                assertThat(Files.readAllBytes(consumer)).isNotEqualTo(originalApplication);
                // The entrypoint classes still exist: refusal must come from the production manifest guard.
                changedPid = run(classpath, database, changed, 0,
                        "artifact:reject-changed", mode, checkpoint.toString(), bundle.toString());
                assertPass(changed, "artifact-changed", mode);
                assertThat(artifactState(database)).as("Rejected application bytes must not create adoption or a new Run")
                        .isEqualTo(committed);
            } finally {
                Files.write(consumer, originalApplication);
            }
            assertThat(Files.readAllBytes(consumer)).containsExactly(originalApplication);

            Path resumed = logs.resolve("artifact-resume.log");
            long restoredPid = run(classpath, database, resumed, 0,
                    "artifact:resume", mode, checkpoint.toString(), bundle.toString());
            assertThat(List.of(originalPid, missingPid, changedPid, restoredPid)).doesNotHaveDuplicates();
            assertPass(resumed, "adoption-crash-resume", mode);
            assertThat(Files.readAllLines(resumed).stream().filter(line ->
                    line.startsWith("ARTIFACT_ORIGINAL_BUNDLES_LOADED originalRun=")).toList()).hasSize(1);
            ArtifactDatabaseState restored = artifactState(database);
            assertThat(restored.runs()).as("Restore must continue the three original Runs").isEqualTo(committed.runs());
            assertThat(restored.adoptions()).as("Both original child results must be adopted once").isEqualTo(2);
            assertThat(Files.readAllBytes(checkpoint)).containsExactly(originalCheckpoint);
            assertThat(Files.readAllBytes(bundle.resolve("parent/release.json"))).containsExactly(parentManifest);
            assertThat(Files.readAllBytes(bundle.resolve("target/release.json"))).containsExactly(targetManifest);
        }
    }

    private Path logs(String mode) throws IOException {
        Path logs = Files.createDirectories(Path.of("target", "surefire-reports", "child-collect-deadline",
                mode.toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID()));
        System.out.println("CHILD_COLLECT_DEADLINE_LOGS " + logs.toAbsolutePath());
        return logs;
    }

    private String compileConsumer(Path logs) throws Exception {
        // ApplicationPublication.platform requires Java 21 even though public source targets Java 17.
        assertThat(Runtime.version().feature()).as("Managed publication runtime requires JDK 21 or later")
                .isGreaterThanOrEqualTo(21);
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("Independent fixture requires a JDK compiler").isNotNull();
        Path fixture = Path.of("src", "test", "fixtures", "child-collect-deadline", "src", "main", "java",
                "com", "alibaba", "compileflow", "agent", "durable", "postgres");
        Path probe = fixture.resolve("ChildCollectDeadlineProbe.java");
        Path factory = fixture.resolve("ChildCollectProbeFactory.java");
        Path multiple = fixture.resolve("MultiChildRecoveryProbe.java");
        Path retained = fixture.resolve("RetainedArtifactRecoveryProbe.java");
        assertThat(probe).isRegularFile();
        assertThat(factory).isRegularFile();
        assertThat(multiple).isRegularFile();
        assertThat(retained).isRegularFile();

        List<Path> dependencies = productionJars();
        Path classes = Files.createDirectory(temporary.resolve("consumer-classes"));
        var diagnostics = new ByteArrayOutputStream();
        int exit = compiler.run(null, diagnostics, diagnostics,
                "--release", "21", "-proc:none", "-encoding", "UTF-8",
                "-classpath", classpath(dependencies), "-d", classes.toString(),
                probe.toString(), factory.toString(), multiple.toString(), retained.toString());
        String diagnosticText = diagnostics.toString(StandardCharsets.UTF_8);
        Files.writeString(logs.resolve("compile.log"), diagnosticText);
        assertThat(exit).withFailMessage("Standalone child-collect fixture compile failed: %s", diagnosticText)
                .isZero();

        Path consumer = temporary.resolve("child-collect-deadline-consumer.jar");
        archive(classes, consumer);
        var runtime = new ArrayList<Path>();
        runtime.add(consumer);
        runtime.addAll(dependencies);
        // Apply the same unmodified production guard before launching the external consumer.
        OrderedRuntimeArtifacts.inspect(runtime);
        return classpath(runtime);
    }

    private List<Path> productionJars() throws Exception {
        String configured = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        assertThat(configured).as("Explicit Surefire classpath").isNotBlank();
        Path runtime = Files.createDirectory(temporary.resolve("runtime-jars"));
        var sources = new LinkedHashSet<Path>();
        var result = new ArrayList<Path>();
        for (String entry : configured.split(Pattern.quote(File.pathSeparator), -1)) {
            // Surefire may append a separator. Never translate an empty source entry into the working directory.
            if (entry.isBlank()) {
                continue;
            }
            assertThat(entry).as("Only explicit source classpath entries").doesNotContain("*");
            Path source = Path.of(entry).toAbsolutePath().normalize();
            if (testArtifact(source)) {
                continue;
            }
            source = source.toRealPath();
            if (testArtifact(source) || !sources.add(source)) {
                continue;
            }
            Path directory = Files.createDirectory(runtime.resolve(Integer.toString(result.size())));
            Path jar;
            if (Files.isDirectory(source)) {
                assertThat(source.getFileName().toString()).as("Production reactor output").isEqualTo("classes");
                assertThat(source.getParent().getFileName().toString()).isEqualTo("target");
                jar = directory.resolve(source.getParent().getParent().getFileName() + "-reactor.jar");
                archive(source, jar);
            } else {
                assertThat(source).isRegularFile();
                assertThat(source.getFileName().toString()).endsWith(".jar");
                jar = directory.resolve(source.getFileName());
                Files.copy(source, jar);
            }
            result.add(jar);
        }
        assertThat(result).as("Production dependency JARs").isNotEmpty();
        return List.copyOf(result);
    }

    private static boolean testArtifact(Path path) {
        String normalized = path.toString().replace(File.separatorChar, '/').toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (normalized.contains("/testing/") || normalized.endsWith("/test-classes")
                || normalized.contains("/test-classes/") || normalized.contains("/src/test/")
                || name.contains("conformance") || name.startsWith("longo-testkit")
                || name.endsWith("-tests.jar") || name.endsWith("-test-fixtures.jar")) {
            return true;
        }
        return List.of("junit-", "junit4-", "apiguardian-api-", "opentest4j-", "assertj-core-",
                "mockito-", "testcontainers-", "surefire-", "maven-surefire-", "hamcrest-")
                .stream().anyMatch(name::startsWith);
    }

    private static void archive(Path root, Path target) throws IOException {
        try (var archive = new ZipOutputStream(Files.newOutputStream(target)); var paths = Files.walk(root)) {
            for (Path file : paths.filter(path -> !path.equals(root)).sorted().toList()) {
                boolean directory = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS);
                if (!directory && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Unsupported production artifact entry: " + file);
                }
                String name = root.relativize(file).toString().replace(File.separatorChar, '/');
                // Resource scanners such as Flyway discover locations through explicit directory entries.
                var entry = new ZipEntry(directory ? name + "/" : name);
                entry.setTime(315532800000L);
                archive.putNextEntry(entry);
                if (!directory) {
                    Files.copy(file, archive);
                }
                archive.closeEntry();
            }
        }
    }

    private static void replaceWithDifferentApplicationJar(Path target, byte[] original) throws IOException {
        try (var input = new ZipInputStream(new ByteArrayInputStream(original));
                var output = new ZipOutputStream(Files.newOutputStream(target))) {
            for (ZipEntry entry; (entry = input.getNextEntry()) != null; ) {
                var copy = new ZipEntry(entry.getName());
                copy.setTime(315532800000L);
                output.putNextEntry(copy);
                input.transferTo(output);
                output.closeEntry();
            }
            var marker = new ZipEntry("retained-artifact-mismatch.txt");
            marker.setTime(315532800000L);
            output.putNextEntry(marker);
            output.write("Different complete application bytes\n".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
    }

    private static ArtifactDatabaseState artifactState(OwnedDatabase database) throws Exception {
        var source = new PGSimpleDataSource();
        source.setURL(database.url());
        source.setUser(database.administration().getUser());
        source.setPassword(database.administration().getPassword());
        var digest = MessageDigest.getInstance("SHA-256");
        try (var connection = source.getConnection()) {
            connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            for (String table : List.of("cf_durable_run", "cf_durable_effect", "cfa_durable_child_work",
                    "cfa_durable_receipt", "cfa_durable_session_revision_fact")) {
                digest.update((table + "\n").getBytes(StandardCharsets.UTF_8));
                try (var statement = connection.createStatement();
                        var rows = statement.executeQuery(
                                "SELECT row_to_json(t)::text FROM " + table + " t ORDER BY row_to_json(t)::text")) {
                    while (rows.next()) {
                        digest.update(rows.getString(1).getBytes(StandardCharsets.UTF_8));
                        digest.update((byte) '\n');
                    }
                }
            }
            long runs;
            long adoptions;
            try (var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT count(*) FROM cf_durable_run")) {
                rows.next();
                runs = rows.getLong(1);
            }
            try (var statement = connection.createStatement();
                    var rows = statement.executeQuery(
                            "SELECT count(*) FROM cfa_durable_child_work WHERE adoption_ref IS NOT NULL")) {
                rows.next();
                adoptions = rows.getLong(1);
            }
            connection.commit();
            return new ArtifactDatabaseState(HexFormat.of().formatHex(digest.digest()), runs, adoptions);
        }
    }

    private record ArtifactDatabaseState(String fingerprint, long runs, long adoptions) { }

    private static String classpath(List<Path> paths) {
        return String.join(File.pathSeparator, paths.stream().map(Path::toString).toList());
    }

    private static OwnedDatabase createOwnedDatabase() throws SQLException {
        String configured = System.getenv("LONGO_DURABLE_TEST_URL");
        URI base = URI.create(configured.substring("jdbc:".length()));
        assertThat(base.getScheme()).isEqualTo("postgresql");
        assertThat(base.getHost()).as("Fixture requires an explicit loopback PostgreSQL server").isEqualTo("127.0.0.1");
        assertThat(base.getPort()).isPositive();
        assertThat(base.getRawUserInfo()).isNull();
        assertThat(base.getRawFragment()).isNull();
        String name = "cfa_child_collect_" + UUID.randomUUID().toString().replace("-", "");
        assertThat(name).matches("[a-z0-9_]{1,63}");
        String url = "jdbc:postgresql://127.0.0.1:" + base.getPort() + "/" + name
                + (base.getRawQuery() == null ? "" : "?" + base.getRawQuery());
        PGSimpleDataSource administration = DurablePostgresFixture.fromEnvironment();
        try (var connection = administration.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE \"" + name + "\" TEMPLATE template0");
        } catch (SQLException failure) {
            throw new SQLException("Child-collect conformance requires CREATEDB for fresh owned databases; "
                    + "the configured database is never cleaned", failure);
        }
        return new OwnedDatabase(administration, name, url);
    }

    private static long run(String classpath, OwnedDatabase database, Path log, int expectedExit,
            String... arguments) throws Exception {
        boolean multiple = arguments.length > 0 && arguments[0].startsWith("multi:");
        boolean retained = arguments.length > 0 && arguments[0].startsWith("artifact:");
        String main = retained
                ? "io.github.ohyusu.longo.durable.postgres.RetainedArtifactRecoveryProbe"
                : multiple ? "io.github.ohyusu.longo.durable.postgres.MultiChildRecoveryProbe" : MAIN;
        var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx768m", "-cp", classpath, main));
        var actualArguments = new ArrayList<>(List.of(arguments));
        if (multiple) actualArguments.set(0, arguments[0].substring("multi:".length()));
        if (retained) actualArguments.set(0, arguments[0].substring("artifact:".length()));
        command.addAll(actualArguments);
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("LONGO_DURABLE_TEST_URL", database.url());
        builder.environment().put("LC_ALL", "C");
        builder.environment().put("LANG", "C");
        Process process = builder.start();
        Throwable failure = null;
        try {
            assertThat(process.waitFor(180, TimeUnit.SECONDS))
                    .withFailMessage("Child-collect probe timed out; log=%s%n%s", log, logTail(log)).isTrue();
            assertThat(process.exitValue())
                    .withFailMessage("Child-collect probe expected exit %s; log=%s%n%s", expectedExit, log, logTail(log))
                    .isEqualTo(expectedExit);
            return process.pid();
        } catch (Exception | Error primary) {
            failure = primary;
            throw primary;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                try {
                    if (!process.waitFor(10, TimeUnit.SECONDS)) {
                        throw new IOException("Owned child-collect JVM did not stop: " + process.pid());
                    }
                } catch (Exception cleanup) {
                    if (failure != null) {
                        failure.addSuppressed(cleanup);
                    } else {
                        throw cleanup;
                    }
                }
            }
        }
    }

    private static void assertPass(Path log, String scenario, String mode) throws IOException {
        List<String> markers = Files.readAllLines(log).stream()
                .filter(line -> line.startsWith("PASS ")).toList();
        assertThat(markers).as("Exactly one success marker in %s", log).hasSize(1);
        String prefix = "PASS " + scenario + " " + mode + " originalRun=";
        assertThat(markers.get(0)).startsWith(prefix);
        assertThat(markers.get(0).substring(prefix.length())).isNotBlank();
        System.out.println("CHILD_COLLECT_DEADLINE_" + mode + "_" + scenario + "_PASSED");
    }

    private static String logTail(Path log) throws IOException {
        String text = Files.readString(log);
        return text.substring(Math.max(0, text.length() - 32_768));
    }

    private record OwnedDatabase(PGSimpleDataSource administration, String name, String url) implements AutoCloseable {
        @Override
        public void close() throws SQLException, InterruptedException {
            // Only this UUID-named database was created here. Never clean or drop the configured database.
            for (int attempt = 0; ; attempt++) {
                try (var connection = administration.getConnection(); var statement = connection.createStatement()) {
                    statement.execute("DROP DATABASE \"" + name + "\"");
                    return;
                } catch (SQLException failure) {
                    // Abruptly killed owned JVMs may need a moment for PostgreSQL to observe closed sockets.
                    if (!"55006".equals(failure.getSQLState()) || attempt == 49) {
                        throw failure;
                    }
                    Thread.sleep(100);
                }
            }
        }
    }
}
