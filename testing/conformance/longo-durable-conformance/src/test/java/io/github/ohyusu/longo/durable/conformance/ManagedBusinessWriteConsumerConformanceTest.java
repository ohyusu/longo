package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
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
import java.util.zip.ZipOutputStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

/** Actual JAR-only third-party WRITE author and registered Host; no production qualification claim. */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
class ManagedBusinessWriteConsumerConformanceTest {
    private static final String MAIN = "example.managedbusiness.ManagedBusinessWriteConsumerProbe";

    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"INTERPRETED", "COMPILED"})
    void publicBusinessAuthorPreservesApprovalReceiptAndOriginalRecovery(String mode) throws Exception {
        Path logs = Path.of("target", "managed-business-write-consumer-conformance",
                mode.toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID()).toAbsolutePath();
        Files.createDirectories(logs);
        String classpath = compileConsumer(logs);
        try (OwnedDatabase database = createOwnedDatabase()) {
            Path log = logs.resolve("consumer.log");
            List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx768m", "-cp", classpath, MAIN, mode, logs.resolve("work").toString());
            var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
            builder.environment().put("LONGO_DURABLE_TEST_URL", database.url());
            builder.environment().put("LC_ALL", "C");
            builder.environment().put("LANG", "C");
            Process process = builder.start();
            Throwable primary = null;
            try {
                assertThat(process.waitFor(300, TimeUnit.SECONDS))
                        .withFailMessage("Business consumer timed out; log=%s%n%s", log, tail(log)).isTrue();
                assertThat(process.exitValue()).withFailMessage("Business consumer failed; log=%s%n%s", log, tail(log)).isZero();
            } catch (Exception | Error failure) {
                primary = failure;
                throw failure;
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    try {
                        if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Owned business consumer did not stop");
                    } catch (Exception cleanup) {
                        if (primary != null) primary.addSuppressed(cleanup); else throw cleanup;
                    }
                }
            }
            List<String> passes = Files.readAllLines(log).stream().filter(line -> line.startsWith("PASS ")).toList();
            assertThat(passes).hasSize(5);
            assertThat(passes).anyMatch(line -> line.equals("PASS approval-and-cross-request-idempotency " + mode
                    + " targetRows=1 mutations=1 adapterDispatches=2 preparations=2"));
            assertThat(passes).anyMatch(line -> line.startsWith("PASS original-version-receipt-after-ack-loss " + mode + " run="));
            assertThat(passes).anyMatch(line -> line.equals("PASS cancelled-before-approval-no-dispatch " + mode
                    + " targetRows=0 adapterDispatches=0"));
            assertThat(passes).anyMatch(line -> line.equals("PASS current-write-revocation-no-dispatch " + mode
                    + " targetRows=0 adapterDispatches=0"));
            assertThat(passes).contains("PASS managed-business-consumer " + mode
                    + " scenarios=4 qualification=INTEGRATION_TEST_ONLY");
            assertThat(Files.readString(log)).contains(
                    "QUALIFICATION integration-only; production reader refused the same registry");
            System.out.println("MANAGED_BUSINESS_WRITE_CONSUMER_" + mode + "_PASSED log=" + log);
        }
    }

    private String compileConsumer(Path logs) throws Exception {
        assertThat(Runtime.version().feature()).as("Actual Managed publication requires JDK 21 or later")
                .isGreaterThanOrEqualTo(21);
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).isNotNull();
        Path fixture = Path.of("src", "test", "fixtures", "managed-business-write-consumer", "src", "main", "java",
                "example", "managedbusiness");
        List<Path> sources = List.of(fixture.resolve("ManagedBusinessWriteConsumerFactory.java"),
                fixture.resolve("ManagedBusinessWriteConsumerProbe.java"));
        for (Path source : sources) assertThat(source).isRegularFile();
        List<Path> dependencies = productionJars(logs);
        Path classes = Files.createDirectory(temporary.resolve("consumer-classes"));
        var diagnostics = new ByteArrayOutputStream();
        List<String> arguments = new ArrayList<>(List.of("--release", "21", "-proc:none", "-encoding", "UTF-8",
                "-classpath", classpath(dependencies), "-d", classes.toString()));
        sources.forEach(source -> arguments.add(source.toString()));
        int exit = compiler.run(null, diagnostics, diagnostics, arguments.toArray(String[]::new));
        String output = diagnostics.toString(StandardCharsets.UTF_8);
        Files.writeString(logs.resolve("compile.log"), output);
        assertThat(exit).withFailMessage("Independent business consumer compilation failed: %s", output).isZero();
        Path consumer = logs.resolve("managed-business-write-consumer.jar");
        archive(classes, consumer);
        List<Path> runtime = new ArrayList<>();
        runtime.add(consumer); runtime.addAll(dependencies);
        OrderedRuntimeArtifacts.inspect(runtime);
        List<String> manifest = new ArrayList<>();
        for (Path source : sources) manifest.add(hash(source) + " source " + source.toAbsolutePath());
        for (Path artifact : runtime) manifest.add(hash(artifact) + " jar " + artifact.toAbsolutePath());
        Files.write(logs.resolve("source-and-runtime.sha256"), manifest, StandardCharsets.UTF_8);
        return classpath(runtime);
    }

    private List<Path> productionJars(Path logs) throws Exception {
        String configured = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        assertThat(configured).isNotBlank();
        Path directory = Files.createDirectory(logs.resolve("runtime-jars"));
        var unique = new LinkedHashSet<Path>();
        var result = new ArrayList<Path>();
        for (String entry : configured.split(Pattern.quote(File.pathSeparator), -1)) {
            if (entry.isBlank()) continue;
            assertThat(entry).doesNotContain("*");
            Path source = Path.of(entry).toAbsolutePath().normalize();
            if (testArtifact(source)) continue;
            source = source.toRealPath();
            if (testArtifact(source) || !unique.add(source)) continue;
            Path item = Files.createDirectory(directory.resolve(Integer.toString(result.size())));
            Path jar;
            if (Files.isDirectory(source)) {
                assertThat(source.getFileName().toString()).isEqualTo("classes");
                assertThat(source.getParent().getFileName().toString()).isEqualTo("target");
                jar = item.resolve(source.getParent().getParent().getFileName() + "-reactor.jar");
                archive(source, jar);
            } else {
                assertThat(source).isRegularFile();
                assertThat(source.getFileName().toString()).endsWith(".jar");
                jar = item.resolve(source.getFileName());
                Files.copy(source, jar);
            }
            result.add(jar);
        }
        assertThat(result).isNotEmpty();
        return List.copyOf(result);
    }

    private static boolean testArtifact(Path path) {
        String normalized = path.toString().replace(File.separatorChar, '/').toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (normalized.contains("/testing/") || normalized.endsWith("/test-classes") || normalized.contains("/test-classes/")
                || normalized.contains("/src/test/") || name.contains("conformance") || name.startsWith("longo-testkit")
                || name.endsWith("-tests.jar") || name.endsWith("-test-fixtures.jar")) return true;
        return List.of("junit-", "junit4-", "apiguardian-api-", "opentest4j-", "assertj-core-", "mockito-",
                "testcontainers-", "surefire-", "maven-surefire-", "hamcrest-").stream().anyMatch(name::startsWith);
    }

    private static void archive(Path source, Path destination) throws IOException {
        try (var archive = new ZipOutputStream(Files.newOutputStream(destination)); var paths = Files.walk(source)) {
            for (Path file : paths.filter(path -> !path.equals(source)).sorted().toList()) {
                boolean directory = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS);
                if (!directory && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unsupported production artifact entry");
                String name = source.relativize(file).toString().replace(File.separatorChar, '/');
                var entry = new ZipEntry(directory ? name + "/" : name);
                entry.setTime(315532800000L); archive.putNextEntry(entry);
                if (!directory) Files.copy(file, archive);
                archive.closeEntry();
            }
        }
    }

    private static OwnedDatabase createOwnedDatabase() throws SQLException {
        String configured = System.getenv("LONGO_DURABLE_TEST_URL");
        URI base = URI.create(configured.substring("jdbc:".length()));
        assertThat(base.getScheme()).isEqualTo("postgresql");
        assertThat(base.getHost()).isEqualTo("127.0.0.1");
        assertThat(base.getPort()).isPositive();
        assertThat(base.getRawUserInfo()).isNull();
        assertThat(base.getRawFragment()).isNull();
        String name = "cfa_business_consumer_" + UUID.randomUUID().toString().replace("-", "");
        assertThat(name).matches("[a-z0-9_]{1,63}");
        String url = "jdbc:postgresql://127.0.0.1:" + base.getPort() + "/" + name
                + (base.getRawQuery() == null ? "" : "?" + base.getRawQuery());
        PGSimpleDataSource administration = DurablePostgresFixture.fromEnvironment();
        try (var connection = administration.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE \"" + name + "\" TEMPLATE template0");
        }
        return new OwnedDatabase(administration, name, url);
    }

    private static String classpath(List<Path> files) {
        return String.join(File.pathSeparator, files.stream().map(Path::toString).toList());
    }
    private static String hash(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
    private static String tail(Path path) throws IOException {
        String text = Files.readString(path);
        return text.substring(Math.max(0, text.length() - 24_576));
    }
    private record OwnedDatabase(PGSimpleDataSource administration, String name, String url) implements AutoCloseable {
        @Override public void close() throws Exception {
            for (int attempt = 0; ; attempt++) {
                try (var connection = administration.getConnection(); var statement = connection.createStatement()) {
                    statement.execute("DROP DATABASE \"" + name + "\"");
                    return;
                } catch (SQLException failure) {
                    if (!"55006".equals(failure.getSQLState()) || attempt == 49) throw failure;
                    Thread.sleep(100);
                }
            }
        }
    }
}
