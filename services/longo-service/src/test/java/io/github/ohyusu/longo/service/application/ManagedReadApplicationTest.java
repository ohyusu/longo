package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import javax.sql.DataSource;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static io.github.ohyusu.longo.service.application.ManagedApplicationFactory.*;
import static org.junit.jupiter.api.Assertions.*;

class ManagedReadApplicationTest {
    private static final Duration WINDOW = Duration.ofSeconds(10);
    private static final String SCHEMA = "{\"type\":\"object\"}";
    private static final ToolSpec SPEC = ToolSpec.builder("read").description("Read exact published value")
            .inputSchema(SCHEMA).outputSchema(SCHEMA).build();
    private static final Credential CREDENTIAL = new Credential("host", "declared-model");
    private static final JsonOutputSchema OUTPUT = JsonOutputSchema.of("answer", SCHEMA);
    private static final class Model implements AgentModel {
        private final String id;
        private final ModelCapabilities capabilities;
        Model(String id, ModelCapabilities capabilities) { this.id = id; this.capabilities = capabilities; }
        @Override public String id() { return id; }
        @Override public ModelCapabilities capabilities() { return capabilities; }
        @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) { throw new AssertionError("No model dispatch during association validation"); }
    }
    private static Model model() { return new Model("actual-model", new ModelCapabilities(true, true)); }
    private static Tool tool(ToolSpec spec, EffectKind effect, Duration timeout) {
        return new Tool(spec, effect, timeout, (call, context) -> { throw new AssertionError("No tool dispatch during validation"); });
    }
    private static Agent.Builder agent() { return withoutTools().tools(List.of(tool(SPEC, EffectKind.READ_ONLY, WINDOW))); }
    private static Agent.Builder withoutTools() {
        return Agent.builder().id("application").version("v1").instructions("original instructions").model(model())
                .modelOptions(Map.of("temperature", 0.2)).metadata(Map.of("purpose", "research")).outputSchema(OUTPUT);
    }
    private static Description description() { return description("original instructions"); }
    private static Description description(String instructions) {
        return new Description("application", "v1", instructions,
                new ManagedApplicationFactory.Model("external-provider", "actual-model", "provider-model", Model.class,
                        URI.create("https://provider.example/v1"), "endpoint-authority", "account", CREDENTIAL, WINDOW,
                        new ModelCapabilities(true, true)),
                List.of(new ReadTool(SPEC, WINDOW, "published")), List.of(new Resource("published", "Original full definition")),
                Map.of("temperature", 0.2), Map.of("purpose", "research"), Optional.of(OUTPUT));
    }

    @Test void acceptsTheFullExactAgentWithoutExecutingModelOrTools() {
        assertDoesNotThrow(() -> ApplicationPublication.verifyAgent(description(), agent().build()));
    }

    @Test void preservesExactInstructionsThroughPublicationValidation() {
        String original = " \tOriginal instructions.\r\nKeep this line.\n ";
        Description declared = description(original);
        Agent actual = agent().instructions(original).build();
        assertDoesNotThrow(() -> ApplicationPublication.verifyAgent(declared, actual));
        assertEquals(original, declared.instructions());
        assertEquals(original, actual.instructions());
    }

    @Test void rejectsTrimmedInstructionsWhenOriginalWhitespaceWasDeclared() {
        String original = " \tOriginal instructions.\r\n ";
        assertThrows(IllegalArgumentException.class, () -> ApplicationPublication.verifyAgent(
                description(original), agent().instructions(original.trim()).build()));
    }

    @Test void descriptionAndAgentRejectTheSameBlankInstructions() {
        for (String blank : List.of("", " \t\r\n", "\u2003")) {
            assertThrows(IllegalArgumentException.class, () -> agent().instructions(blank).build());
            assertThrows(IllegalArgumentException.class, () -> description(blank));
        }
    }

    @Test void originalInstructionLengthIsBoundedBeforeWhitespaceCanBeRemoved() {
        String exact = " " + "x".repeat(1_048_574) + " ";
        String oversized = exact + " ";
        assertThrows(IllegalArgumentException.class, () -> agent().instructions(oversized).build());
        assertThrows(IllegalArgumentException.class, () -> description(oversized));
        Description declared = description(exact);
        assertEquals(exact, declared.instructions());
        assertDoesNotThrow(() -> ApplicationPublication.verifyAgent(
                declared, agent().instructions(exact).build()));
    }

    @Test void rejectsBehaviorChangesBeyondMatchingToolAndModelNames() {
        List<Agent> changed = List.of(agent().id("different").build(), agent().version("v2").build(),
                agent().instructions("different").build(), agent().metadata(Map.of()).build(),
                agent().modelOptions(Map.of("temperature", 0.3)).build(),
                agent().outputSchema("different", SCHEMA).build(),
                agent().model(new Model("different", new ModelCapabilities(true, true))).build(),
                withoutTools().tools(List.of(tool(SPEC, EffectKind.WRITE, WINDOW))).build(),
                withoutTools().tools(List.of(tool(SPEC, EffectKind.READ_ONLY, Duration.ofSeconds(11)))).build(),
                withoutTools().tools(List.of(tool(ToolSpec.builder("read").description("different")
                        .inputSchema(SCHEMA).outputSchema(SCHEMA).build(), EffectKind.READ_ONLY, WINDOW))).build(),
                withoutTools().tools(List.of(tool(ToolSpec.builder("read").description(SPEC.description())
                        .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}").outputSchema(SCHEMA).build(),
                        EffectKind.READ_ONLY, WINDOW))).build());
        for (Agent actual : changed) assertThrows(IllegalArgumentException.class,
                () -> ApplicationPublication.verifyAgent(description(), actual));
    }

    @Test void rejectsSameIdAndCapabilitiesFromAnotherImplementationClass() {
        AgentModel other = new AgentModel() {
            public String id() { return "actual-model"; }
            public ModelCapabilities capabilities() { return new ModelCapabilities(true, true); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                throw new AssertionError("No dispatch");
            }
        };
        assertThrows(IllegalArgumentException.class, () -> ApplicationPublication.verifyAgent(description(), agent().model(other).build()));
    }

    @Test void undeclaredCredentialNeverReachesHostAndDeclaredReferenceIsExact() {
        AtomicInteger calls = new AtomicInteger();
        Credentials resolver = ApplicationPublication.restrictCredentials(CREDENTIAL, ref -> { calls.incrementAndGet(); return "not-a-real-key"; });
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(new Credential("other-authority", CREDENTIAL.logicalId())));
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(new Credential(CREDENTIAL.authorityId(), "other-logical")));
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(null));
        assertEquals(0, calls.get());
        assertEquals("not-a-real-key", resolver.resolve(new Credential(CREDENTIAL.authorityId(), CREDENTIAL.logicalId())));
        assertEquals(1, calls.get());
    }

    @Test void failedCleanupRemainsUnconfirmedOnEveryClose() {
        for (Throwable failure : List.<Throwable>of(new Exception("cleanup failed"),
                new InterruptedException("cleanup interrupted"), new AssertionError("cleanup error"))) {
            AtomicInteger closes = new AtomicInteger();
            Instance instance = new Instance(agent().build(), () -> {
                closes.incrementAndGet();
                if (failure instanceof Exception checked) throw checked;
                throw (Error) failure;
            });
            assertSame(failure, assertThrows(failure.getClass(), instance::close));
            var repeated = assertThrows(IllegalStateException.class, instance::close);
            assertSame(failure, repeated.getCause());
            assertEquals(1, closes.get());
        }
    }

    @Test void concurrentCloseWaitsForTheSameCleanupCompletion() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        Instance instance = new Instance(agent().build(), () -> {
            closes.incrementAndGet(); entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
        });
        FutureTask<Void> first = new FutureTask<>(() -> { instance.close(); return null; });
        FutureTask<Void> second = new FutureTask<>(() -> {
            secondStarted.countDown(); instance.close(); return null;
        });
        Thread firstCloser = new Thread(first), secondCloser = new Thread(second);
        try {
            firstCloser.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            secondCloser.start();
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            firstCloser.join(5000); secondCloser.join(5000);
        }
        assertFalse(firstCloser.isAlive()); assertFalse(secondCloser.isAlive());
        first.get(1, TimeUnit.SECONDS); second.get(1, TimeUnit.SECONDS);
        instance.close();
        assertEquals(1, closes.get());
    }

    @Test void reentrantCloseCannotReportSuccessfulCompletion() {
        AtomicInteger closes = new AtomicInteger();
        AtomicReference<Instance> owner = new AtomicReference<>();
        Instance instance = new Instance(agent().build(), () -> {
            closes.incrementAndGet(); owner.get().close();
        });
        owner.set(instance);
        var first = assertThrows(IllegalStateException.class, instance::close);
        var repeated = assertThrows(IllegalStateException.class, instance::close);
        assertSame(first, repeated.getCause());
        assertEquals(1, closes.get());
    }

    @Test void explicitManagedPublicationRetainsOriginalExecutionBinding() throws Exception {
        var policy = new ModelAttemptPolicy("accounting-v1", ModelAttemptPolicy.CostMode.ESTIMATED,
                true, WINDOW, 2, Set.of("TEMPORARY"));
        var recovery = EffectRecoveryPlan.reconcile(
                1, 3, Duration.ofMillis(10), Duration.ofSeconds(30));
        var source = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> { throw new AssertionError("Publication must not access a database"); });
        var store = PostgresModelAttemptStore.managed(
                source, "author-test", 10);
        String artifact = "a".repeat(64);
        var binding = ManagedAccountedModels.bind(model(),
                ContributionIdentity.of("harness.agent-model:application", "v1"),
                artifact, policy, request -> new ModelAttemptCost(new BigDecimal("0.01"), false),
                store, Clock.systemUTC(), recovery);
        var actual = agent().model(binding.model().model()).build();
        var declaration = new ManagedModel(policy, recovery, "fixed-cost-policy");
        assertDoesNotThrow(() -> ApplicationPublication.verifyManagedAgent(description(), declaration, actual, binding, artifact));
        AtomicInteger closes = new AtomicInteger();
        var instance = new Instance(actual, closes::incrementAndGet, binding);
        assertSame(binding, instance.modelBinding().orElseThrow());
        instance.close(); instance.close();
        assertEquals(1, closes.get());
        assertTrue(new Instance(actual, () -> {}).modelBinding().isEmpty());
        var replaced = new DurableModelBinding(binding.model(), artifact,
                recovery, (request, context, effect) -> { throw new AssertionError("Bypass must never run"); }, binding.reconciler());
        assertThrows(IllegalArgumentException.class,
                () -> ApplicationPublication.verifyManagedAgent(description(), declaration, actual, replaced, artifact));
        assertThrows(IllegalArgumentException.class,
                () -> ApplicationPublication.verifyManagedAgent(description(), declaration, actual, binding, "b".repeat(64)));
    }

    @Test void managedDeclarationRejectsNativeRetryAndFreezesCompletePolicy() {
        var policy = new ModelAttemptPolicy("accounting-v1", ModelAttemptPolicy.CostMode.ESTIMATED,
                true, WINDOW, 2, Set.of("TEMPORARY", "RATE_LIMIT"));
        var recovery = EffectRecoveryPlan.reconcile(
                1, 3, Duration.ofMillis(10), Duration.ofSeconds(30));
        var declaration = new ManagedModel(policy, recovery, "fixed-cost-policy");
        var changed = new ManagedModel(policy, recovery, "different-cost-policy");
        assertNotEquals(ApplicationPublication.managedDeclaration(declaration), ApplicationPublication.managedDeclaration(changed));
        assertThrows(IllegalArgumentException.class, () -> new ManagedModel(policy,
                EffectRecoveryPlan.reconcile(2, 3,
                        Duration.ofMillis(10), Duration.ofSeconds(30)), "fixed-cost-policy"));
    }

}
