package io.github.ohyusu.longo.cli;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class LongoCliDiscoveryTest {
    private static final String SERVICE_RESOURCE = "META-INF/services/" + AgentApplication.class.getName();
    private static final String MISSING_PROVIDER = "missing.cli.discovery.NoSuchAgentApplication";
    private static final ThreadLocal<FixtureState> ACTIVE_FIXTURE = new ThreadLocal<>();

    @TempDir
    Path tempDirectory;

    @Test
    void rejectsAmbiguousServicesBeforeConstructingEitherProvider() throws IOException {
        Invocation invocation = invocation(FirstApplication.class.getName(), SecondApplication.class.getName());

        int code = invocation.execute(List.of("explain"));

        assertThat(code).isEqualTo(2);
        assertThat(invocation.error())
            .startsWith("error:")
            .contains("Expected exactly one AgentApplication service; found 2")
            .contains("Use --app");
        assertThat(invocation.state().firstConstructions).isZero();
        assertThat(invocation.state().secondConstructions).isZero();
        assertThat(invocation.output()).isEmpty();
    }

    @Test
    void rejectsAnEmptyServiceConfigurationAsUsageError() throws IOException {
        Invocation invocation = invocation();

        int code = invocation.execute(List.of("explain"));

        assertThat(code).isEqualTo(2);
        assertThat(invocation.error())
            .startsWith("error:")
            .contains("Expected exactly one AgentApplication service; found 0")
            .contains("Use --app");
        assertThat(invocation.output()).isEmpty();
    }

    @Test
    void constructsTheUniqueProviderOnceWithoutGeneratingDuringExplain() throws IOException {
        Invocation invocation = invocation(FirstApplication.class.getName());

        int code = invocation.execute(List.of("explain"));

        assertThat(code).isZero();
        assertThat(invocation.state().firstConstructions).isEqualTo(1);
        assertThat(invocation.state().generationCalls).isZero();
        assertThat(invocation.output())
            .contains("agent=cli-discovery@1.0.0")
            .contains("model=cli-discovery-model");
        assertThat(invocation.error()).isEmpty();
    }

    @Test
    void reportsANonexistentDeclaredProviderAsFailure() throws IOException {
        Invocation invocation = invocation(MISSING_PROVIDER);

        int code = invocation.execute(List.of("explain"));

        assertServiceFailure(invocation, code);
    }

    @Test
    void reportsTheUniqueProviderConstructorFailure() throws IOException {
        Invocation invocation = invocation(FailingApplication.class.getName());
        invocation.state().constructionFailure = new IllegalStateException("expected constructor failure");

        int code = invocation.execute(List.of("explain"));

        assertServiceFailure(invocation, code);
        assertThat(invocation.state().failedConstructions).isEqualTo(1);
    }

    @Test
    void explicitlySelectedApplicationBypassesBrokenServiceConfiguration() throws IOException {
        Invocation invocation = invocation(MISSING_PROVIDER);

        int code = invocation.execute(List.of("explain", "--app", FirstApplication.class.getName()));

        assertThat(code).isZero();
        assertThat(invocation.state().serviceLookups).isZero();
        assertThat(invocation.state().firstConstructions).isEqualTo(1);
        assertThat(invocation.state().generationCalls).isZero();
        assertThat(invocation.output()).contains("agent=cli-discovery@1.0.0");
        assertThat(invocation.error()).isEmpty();
    }

    @Test
    void rejectsAnExplicitNonApplicationBeforeItsStaticInitializerRuns() throws IOException {
        Invocation invocation = invocation();

        int code = invocation.execute(List.of("explain", "--app", NonApplication.class.getName()));

        assertThat(code).isEqualTo(2);
        assertThat(invocation.error()).contains("does not implement AgentApplication");
        assertThat(invocation.state().nonApplicationInitializations).isZero();
    }

    @Test
    void reportsAnExplicitApplicationInitializationFailure() throws IOException {
        Invocation invocation = invocation();

        int code = invocation.execute(List.of("explain", "--app", InitializationFailureApplication.class.getName()));

        assertThat(code).isEqualTo(1);
        assertThat(invocation.error()).contains("Could not initialize AgentApplication");
        assertThat(invocation.output()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void propagatesTheOriginalVirtualMachineErrorFromTheProviderCauseChain(boolean explicit) throws IOException {
        Invocation invocation = invocation(FailingApplication.class.getName());
        VirtualMachineError fatal = new TestVirtualMachineError();
        invocation.state().constructionFailure = new IllegalStateException("wrapped fatal error", fatal);

        VirtualMachineError thrown = assertThrows(VirtualMachineError.class,
                () -> invocation.execute(explicit
                        ? List.of("explain", "--app", FailingApplication.class.getName())
                        : List.of("explain")));

        assertThat(thrown).isSameAs(fatal);
        assertThat(invocation.state().failedConstructions).isEqualTo(1);
        assertThat(invocation.error()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void propagatesTheOriginalThreadDeathFromTheProviderCauseChain(boolean explicit) throws IOException {
        Invocation invocation = invocation(FailingApplication.class.getName());
        ThreadDeath fatal = new ThreadDeath();
        invocation.state().constructionFailure = new IllegalStateException("wrapped thread death", fatal);

        ThreadDeath thrown = assertThrows(ThreadDeath.class,
                () -> invocation.execute(explicit
                        ? List.of("explain", "--app", FailingApplication.class.getName())
                        : List.of("explain")));

        assertThat(thrown).isSameAs(fatal);
        assertThat(invocation.state().failedConstructions).isEqualTo(1);
        assertThat(invocation.error()).isEmpty();
    }

    @Test
    void reportsAProviderFailureWithACyclicCauseChainWithoutHanging() throws IOException {
        Invocation invocation = invocation(FailingApplication.class.getName());
        IllegalStateException first = new IllegalStateException("first cyclic cause");
        IllegalArgumentException second = new IllegalArgumentException("second cyclic cause");
        first.initCause(second);
        second.initCause(first);
        invocation.state().constructionFailure = first;

        int code = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            return invocation.execute(List.of("explain"));
        });

        assertServiceFailure(invocation, code);
        assertThat(invocation.state().failedConstructions).isEqualTo(1);
    }

    private Invocation invocation(String... providers) throws IOException {
        Path serviceFile = tempDirectory.resolve(SERVICE_RESOURCE);
        Files.createDirectories(serviceFile.getParent());
        Files.writeString(serviceFile, String.join("\n", providers) + "\n", StandardCharsets.UTF_8);
        URL serviceUrl = serviceFile.toUri().toURL();
        FixtureState state = new FixtureState();
        ClassLoader loader = new ClassLoader(LongoCliDiscoveryTest.class.getClassLoader()) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (name.equals(SERVICE_RESOURCE)) {
                    state.serviceLookups++;
                    return Collections.enumeration(List.of(serviceUrl));
                }
                return super.getResources(name);
            }
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        LongoCli cli = new LongoCli(
                new PrintStream(output, true, StandardCharsets.UTF_8),
                new PrintStream(error, true, StandardCharsets.UTF_8), loader);
        return new Invocation(cli, output, error, state);
    }

    private static void assertServiceFailure(Invocation invocation, int code) {
        assertThat(code).isEqualTo(1);
        assertThat(invocation.output()).isEmpty();
        assertThat(invocation.error()).startsWith("failure:").contains("AgentApplication service");
    }

    private static FixtureState activeFixture() {
        return Objects.requireNonNull(ACTIVE_FIXTURE.get(), "Discovery fixture must be bound");
    }

    private static Agent agentFor(FixtureState state) {
        return Agent.builder()
            .id("cli-discovery")
            .version("1.0.0")
            .instructions("Explain this agent without running the model")
            .model(new CountingModel(state))
            .build();
    }

    public static final class FirstApplication implements AgentApplication {
        private final FixtureState state;

        public FirstApplication() {
            state = activeFixture();
            state.firstConstructions++;
        }

        @Override
        public Agent agent() {
            return agentFor(state);
        }
    }

    public static final class SecondApplication implements AgentApplication {
        private final FixtureState state;

        public SecondApplication() {
            state = activeFixture();
            state.secondConstructions++;
        }

        @Override
        public Agent agent() {
            return agentFor(state);
        }
    }

    public static final class FailingApplication implements AgentApplication {
        public FailingApplication() {
            FixtureState state = activeFixture();
            state.failedConstructions++;
            throw Objects.requireNonNull(state.constructionFailure, "constructionFailure");
        }

        @Override
        public Agent agent() {
            throw new AssertionError("A failed provider cannot expose an agent");
        }
    }

    public static final class NonApplication {
        static {
            activeFixture().nonApplicationInitializations++;
        }
    }

    public static final class InitializationFailureApplication implements AgentApplication {
        static {
            failInitialization();
        }

        private static void failInitialization() {
            throw new IllegalStateException("fixture initialization failure");
        }

        @Override
        public Agent agent() {
            throw new AssertionError("Failed initialization cannot expose an Agent");
        }
    }

    private static final class CountingModel implements AgentModel {
        private final FixtureState state;

        private CountingModel(FixtureState state) {
            this.state = state;
        }

        @Override
        public String id() {
            return "cli-discovery-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            state.generationCalls++;
            return CompletableFuture.failedFuture(new AssertionError("explain must not call generate"));
        }
    }

    private static final class TestVirtualMachineError extends VirtualMachineError {
        private TestVirtualMachineError() {
            super("expected test VM error");
        }
    }

    private static final class FixtureState {
        private int firstConstructions;
        private int secondConstructions;
        private int failedConstructions;
        private int generationCalls;
        private int serviceLookups;
        private int nonApplicationInitializations;
        private RuntimeException constructionFailure;
    }

    private record Invocation(LongoCli cli, ByteArrayOutputStream outputBytes,
            ByteArrayOutputStream errorBytes, FixtureState state) {
        private int execute(List<String> arguments) {
            if (ACTIVE_FIXTURE.get() != null) {
                throw new AssertionError("A discovery fixture is already bound to this thread");
            }
            ACTIVE_FIXTURE.set(state);
            try {
                return cli.execute(arguments);
            } finally {
                ACTIVE_FIXTURE.remove();
            }
        }

        private String output() {
            return outputBytes.toString(StandardCharsets.UTF_8);
        }

        private String error() {
            return errorBytes.toString(StandardCharsets.UTF_8);
        }
    }
}
