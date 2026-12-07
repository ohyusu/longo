package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.task.ProductHostStartupDiagnostic;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class LongoAppServerMainOwnershipTest {
    @TempDir
    Path directory;

    @BeforeEach
    void resetHosts() {
        FirstHost.constructions.set(0);
        FirstHost.constructionFailure = null;
        FirstHost.closes.set(0);
        FirstHost.declarationFailure = null;
        FirstHost.closeFailure = null;
        SecondHost.constructions.set(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void constructorsPublishOnlyRecognizedStartupDiagnostics(boolean explicit) throws IOException {
        ClassLoader loader = serviceLoader(FirstHost.class.getName());
        withHostProperties("construction-test", () -> {
            if (!explicit) System.clearProperty(LongoAppServerMain.HOST_PROPERTY);
            var missing = ProductHostStartupDiagnostic.missingSetting("LONGO_PROVIDER");
            assertStartupMessage(loader, missing, "LONGO_PROVIDER is required");
            var unavailable = ProductHostStartupDiagnostic.missingProviderPack("anthropic");
            assertStartupMessage(loader, new IllegalArgumentException("constructor-private-detail", unavailable),
                    "Provider pack is not installed: anthropic");
            assertStartupMessage(loader, new IllegalStateException("constructor-private-detail", unavailable),
                    "Provider pack is not installed: anthropic");
            String generic = "Could not create CodeProductHost " + FirstHost.class.getName();
            assertStartupMessage(loader, new IllegalArgumentException("LONGO_PROVIDER is required"), generic);
            assertStartupMessage(loader, new IllegalStateException("constructor-private-detail",
                    new IllegalArgumentException("nested-private-detail")), generic);
        });
    }

    @Test
    void unknownStartupIdentifiersCannotBecomePublicDiagnostics() {
        assertThatThrownBy(() -> ProductHostStartupDiagnostic.missingSetting("private-value"))
            .hasMessage("Unknown product startup setting");
        assertThatThrownBy(() -> ProductHostStartupDiagnostic.missingProviderPack("private-value"))
            .hasMessage("Unknown product provider pack");
    }

    private static void assertStartupMessage(ClassLoader loader, RuntimeException failure, String expected) {
        FirstHost.constructionFailure = failure;
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        try (var diagnostics = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            assertThat(LongoAppServerMain.run(new String[0], new ByteArrayInputStream(new byte[0]),
                    stdout, diagnostics, loader)).isEqualTo(1);
        }
        assertThat(stdout.size()).isZero();
        assertThat(stderr.toString(StandardCharsets.UTF_8)).isEqualTo("longo-runtime: " + expected
                + System.lineSeparator());
    }

    @Test
    void ambiguousDiscoveryDoesNotConstructAnyHost() throws IOException {
        ClassLoader loader = serviceLoader(FirstHost.class.getName(), SecondHost.class.getName());

        assertThatThrownBy(() -> LongoAppServerMain.loadHost(null, loader))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected exactly one CodeProductHost service");
        assertThat(FirstHost.constructions).hasValue(0);
        assertThat(SecondHost.constructions).hasValue(0);
    }

    @Test
    void malformedProviderMetadataDoesNotConstructAnEarlierHost() throws IOException {
        ClassLoader loader = serviceLoader(FirstHost.class.getName(), "missing.UnknownProductHost");

        assertThatThrownBy(() -> LongoAppServerMain.loadHost(null, loader))
            .isInstanceOf(ServiceConfigurationError.class);
        assertThat(FirstHost.constructions).hasValue(0);
    }

    @Test
    void soleDiscoveredHostIsConstructedOnceAndReturnedToTheCaller() throws IOException {
        CodeProductHost host = LongoAppServerMain.loadHost(null, serviceLoader(FirstHost.class.getName()));
        try {
            assertThat(host).isInstanceOf(FirstHost.class);
            assertThat(FirstHost.constructions).hasValue(1);
            assertThat(FirstHost.closes).hasValue(0);
        } finally {
            host.close();
        }
        assertThat(FirstHost.closes).hasValue(1);
    }

    @Test
    void failedRuntimeConstructionClosesTheNewlyLoadedHost() {
        withHostProperties("v".repeat(129), () -> {
            assertThatThrownBy(() -> LongoAppServerMain.configuredServer(getClass().getClassLoader()))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(FirstHost.constructions).hasValue(1);
            assertThat(FirstHost.closes).hasValue(1);
        });
    }

    @Test
    void failedRuntimeConstructionPreservesItsFailureWhenCleanupAlsoFails() {
        withHostProperties("ownership-test", () -> {
            for (boolean sameFailure : new boolean[] {false, true}) {
                IllegalStateException primary = new IllegalStateException("Host declaration failed");
                RuntimeException cleanup = sameFailure ? primary : new IllegalStateException("Host close failed");
                FirstHost.declarationFailure = primary;
                FirstHost.closeFailure = cleanup;
                int before = FirstHost.closes.get();

                Throwable observed = catchThrowable(
                        () -> LongoAppServerMain.configuredServer(getClass().getClassLoader()));

                assertThat(observed).isSameAs(primary);
                assertThat(FirstHost.closes).hasValue(before + 1);
                if (sameFailure) {
                    assertThat(observed.getSuppressed()).isEmpty();
                } else {
                    assertThat(observed.getSuppressed()).containsExactly(cleanup);
                }
            }
        });
    }

    @Test
    void successfulServerHandoffClosesTheHostOnlyWhenServeEnds() {
        withHostProperties("ownership-test", () -> {
            LongoAppServer server =
                    LongoAppServerMain.configuredServer(getClass().getClassLoader());
            assertThat(FirstHost.constructions).hasValue(1);
            assertThat(FirstHost.closes).hasValue(0);

            assertThatCode(() -> server.serve(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream()))
                .doesNotThrowAnyException();

            assertThat(FirstHost.closes).hasValue(1);
        });
    }

    private ClassLoader serviceLoader(String... providers) throws IOException {
        Path descriptor = Files.createTempFile(directory, "providers-", ".txt");
        Files.writeString(descriptor, String.join("\n", providers) + "\n");
        URL resource = descriptor.toUri().toURL();
        String serviceName = "META-INF/services/" + CodeProductHost.class.getName();
        return new ClassLoader(getClass().getClassLoader()) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                return serviceName.equals(name) ? Collections.enumeration(List.of(resource)) : super.getResources(name);
            }
        };
    }

    private static void withHostProperties(String version, Runnable action) {
        String host = System.getProperty(LongoAppServerMain.HOST_PROPERTY);
        String previousVersion = System.getProperty(LongoAppServerMain.VERSION_PROPERTY);
        try {
            System.setProperty(LongoAppServerMain.HOST_PROPERTY, FirstHost.class.getName());
            System.setProperty(LongoAppServerMain.VERSION_PROPERTY, version);
            action.run();
        } finally {
            restore(LongoAppServerMain.HOST_PROPERTY, host);
            restore(LongoAppServerMain.VERSION_PROPERTY, previousVersion);
        }
    }

    private static void restore(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    public static final class FirstHost implements CodeProductHost {
        static final AtomicInteger constructions = new AtomicInteger();
        static RuntimeException constructionFailure;
        static final AtomicInteger closes = new AtomicInteger();
        static RuntimeException declarationFailure;
        static RuntimeException closeFailure;

        public FirstHost() {
            constructions.incrementAndGet();
            if (constructionFailure != null) throw constructionFailure;
        }

        @Override
        public Set<CodeProductCapability> capabilities() {
            if (declarationFailure != null) {
                throw declarationFailure;
            }
            return Set.of();
        }

        @Override
        public CodeTask open(CodeTaskRequest request) {
            throw new AssertionError("Host discovery must not open a task");
        }

        @Override
        public void close() {
            closes.incrementAndGet();
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }

    public static final class SecondHost implements CodeProductHost {
        static final AtomicInteger constructions = new AtomicInteger();

        public SecondHost() {
            constructions.incrementAndGet();
        }

        @Override
        public CodeTask open(CodeTaskRequest request) {
            throw new AssertionError("Host discovery must not open a task");
        }
    }
}
