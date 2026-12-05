package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.durable.session.MemoryAuthorization;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.session.ContextOptions.RetrievalPolicy;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Component checks of original-Run requirements; no database or external adapter is invoked. */
final class PostgresNewInvocationCapabilitiesTest {
    @Test void missingContextCannotBeHiddenByCoResidentMemory() throws Exception {
        var original = context(five());
        var current = EffectiveProfile.withManagedMemory(five());
        var runtime = runtime(null, MemoryAuthorization.DENY, unexpectedEligibility());
        refused(runtime, original, current, "Context");
    }

    @Test void missingMemoryCannotBeHiddenByCoResidentContext() throws Exception {
        var original = EffectiveProfile.withManagedMemory(five());
        var current = context(five());
        var runtime = runtime(bindings(), null, unexpectedEligibility());
        refused(runtime, original, current, "Memory");
    }

    @Test void retrievalAuthorityDoesNotReplaceOriginalSummaryAuthority() throws Exception {
        var current = context(five());
        var original = EffectiveProfile.withManagedSummaries(current, List.of("summary-policy"));
        refused(runtime(bindings(), null, unexpectedEligibility()), original, current, "Summary");
    }

    @Test void sourceAuthoritiesDoNotReplaceOriginalChildAuthority() throws Exception {
        var original = EffectiveProfile.withManagedChildSessions(five(), 2, 5);
        var current = EffectiveProfile.withManagedMemory(context(five()));
        refused(runtime(bindings(), MemoryAuthorization.DENY, unexpectedEligibility()),
                original, current, "Child");
    }

    @Test void currentProfileCannotRemoveOriginalReviewedExecution() throws Exception {
        var current = five();
        var original = EffectiveProfile.withTurnPublication(EffectiveProfile.withReviewedSkills(three()));
        refused(runtime(null, null, unexpectedEligibility()), original, current, "execution eligibility");
    }

    @Test void lossOfHostQualificationRefusesTheNextNewInvocation() throws Exception {
        var original = EffectiveProfile.withTurnPublication(EffectiveProfile.withReviewedSkills(three()));
        var qualified = new AtomicBoolean(true);
        var runtime = runtime(null, null, qualified::get);
        assertDoesNotThrow(() -> require(runtime, original, original));
        qualified.set(false);
        refused(runtime, original, original, "execution eligibility");
    }

    @Test void sourceFreeOriginalDoesNotAcquireCoResidentRequirements() throws Exception {
        var original = five();
        var configured = EffectiveProfile.withManagedMemory(context(
                EffectiveProfile.withTurnPublication(EffectiveProfile.withReviewedSkills(three()))));
        var calls = new AtomicInteger();
        var runtime = runtime(bindings(), MemoryAuthorization.DENY, () -> {
            calls.incrementAndGet();
            return false;
        });
        assertDoesNotThrow(() -> require(runtime, original, configured));
        assertDoesNotThrow(() -> require(runtime,
                EffectiveProfile.withSessionForks(original, EffectiveProfile.ForkLimits.standard()), configured));
        assertEquals(0, calls.get(), "An unreviewed original does not request current reviewed authority");
    }

    @Test void exactSourceParticipantsSufficeWithoutChildOrReviewedExecution() throws Exception {
        var retrieval = context(five());
        var memory = EffectiveProfile.withManagedMemory(five());
        var both = EffectiveProfile.withManagedMemory(retrieval);
        var runtime = runtime(bindings(), MemoryAuthorization.DENY, unexpectedEligibility());
        for (var original : List.of(retrieval, memory, both,
                EffectiveProfile.withSessionForks(both, EffectiveProfile.ForkLimits.standard()))) {
            assertDoesNotThrow(() -> require(runtime, original, both));
        }
    }

    private static void refused(PostgresManagedRuntime runtime, EffectiveProfile original,
            EffectiveProfile configured, String authority) {
        var failure = assertThrows(IllegalStateException.class, () -> require(runtime, original, configured));
        assertTrue(failure.getMessage().contains("Original Run requires"), failure.getMessage());
        assertTrue(failure.getMessage().contains(authority), failure.getMessage());
    }

    private static void require(PostgresManagedRuntime runtime, EffectiveProfile original,
            EffectiveProfile configured) throws Exception {
        var method = PostgresManagedRuntime.class.getDeclaredMethod("requireNewInvocationCapabilities",
                EffectiveProfile.class, EffectiveProfile.class);
        method.setAccessible(true);
        try {
            method.invoke(runtime, original, configured);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw failure;
        }
    }

    private static PostgresManagedRuntime runtime(PostgresContextRetrievalBindings bindings,
            MemoryAuthorization memory, BooleanSupplier qualification) {
        var host = (ManagedExecutionHost) Proxy.newProxyInstance(ManagedExecutionHost.class.getClassLoader(),
                new Class<?>[]{ManagedExecutionHost.class}, (proxy, method, args) -> {
                    if (method.getName().equals("supportsExecutionEligibility")) return qualification.getAsBoolean();
                    throw new AssertionError("Unexpected external Host call: " + method.getName());
                });
        return new PostgresManagedRuntime(host, bindings, null, null, memory);
    }

    private static BooleanSupplier unexpectedEligibility() {
        return () -> { throw new AssertionError("This original profile does not require Host qualification"); };
    }

    private static PostgresContextRetrievalBindings bindings() {
        var source = new ContextRetrievalBinding("source", "generation",
                query -> true, query -> CompletableFuture.completedFuture(List.of()),
                (query, document) -> true, (query, document) -> 1);
        return new PostgresContextRetrievalBindings(List.of(
                new RetrievalPolicy("retrieval-policy", "generation", List.of(source), context -> true)),
                request -> true, Duration.ofMinutes(5));
    }

    private static EffectiveProfile context(EffectiveProfile base) {
        return EffectiveProfile.withManagedRetrieval(base, EffectiveProfile.ContextLimits.standard(),
                List.of("retrieval-policy"));
    }

    private static EffectiveProfile five() throws Exception {
        return EffectiveProfile.withTurnPublication(three());
    }

    private static EffectiveProfile three() throws Exception {
        try (var in = PostgresNewInvocationCapabilitiesTest.class.getResourceAsStream(
                "/profile-contract/effective-pg-session.json")) {
            assertNotNull(in);
            return EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(
                    ProfileReaderV1.readEffective(in.readAllBytes(), 1_048_576), 1), 1);
        }
    }
}
