package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.session.ContextOptions.RetrievalPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostgresContextRetrievalBindingsSnapshotTest {
    @Test
    void rejectsPoliciesThatGrowDuringSnapshotTraversal() {
        List<RetrievalPolicy> supplied = atIteration(policies(16), list -> list.add(policy(16)));
        assertThrows(IllegalArgumentException.class, () -> bindings(supplied));
    }

    @Test
    void emptyPolicySnapshotsDeclareNoRetrievalAndRemainOwned() {
        assertTrue(bindings(List.of()).policyIds().isEmpty());
        List<RetrievalPolicy> supplied = atIteration(policies(1), List::clear);
        var value = bindings(supplied);
        assertTrue(value.policyIds().isEmpty());
        supplied.add(policy(0));
        assertTrue(value.policyIds().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> value.policyIds().add("invented"));
    }

    @Test
    void maximumPolicySnapshotIsOwnedAndImmutable() {
        List<RetrievalPolicy> supplied = policies(16);
        Set<String> expected = supplied.stream().map(RetrievalPolicy::id).collect(Collectors.toSet());
        PostgresContextRetrievalBindings value = bindings(supplied);
        supplied.clear();
        assertEquals(expected, value.policyIds());
        assertThrows(UnsupportedOperationException.class, () -> value.policyIds().clear());
    }

    @Test
    void undeclaredRetrievalCannotReachCurrentAuthorityOrSourceCallbacks() {
        var request = request();
        var owner = new TrustedOwner(request.actor(), "sha256:" + request.ownerBindingRef(), action -> true);
        for (List<RetrievalPolicy> declared : List.of(List.<RetrievalPolicy>of(), List.of(policy(0)))) {
            var value = new PostgresContextRetrievalBindings(declared, ignored -> {
                throw new AssertionError("An undeclared policy cannot reach current authority");
            }, Duration.ofMinutes(5));
            assertEquals(declared.stream().map(RetrievalPolicy::id).collect(Collectors.toSet()), value.policyIds());
            var freeze = assertThrows(SessionAuthorityException.class, () -> value.freeze(request.origin(),
                    request.session(), request.request(), request.commandId(), owner, request.deadline(),
                    request.deadline().minusSeconds(1), request.limits()));
            assertEquals(SessionAuthorityException.Reason.UNSUPPORTED, freeze.reason());
            var current = assertThrows(SessionAuthorityException.class, () -> value.requireCurrent(request));
            assertEquals(SessionAuthorityException.Reason.RELEASE_UNAVAILABLE, current.reason());
        }
    }

    @Test
    void emptySupportDoesNotRelaxNullIdentitySourceOrLifetimeBounds() {
        assertThrows(NullPointerException.class, () -> bindings(null));
        assertThrows(NullPointerException.class, () -> bindings(Collections.singletonList(null)));
        assertThrows(NullPointerException.class,
                () -> new PostgresContextRetrievalBindings(List.of(), null, Duration.ofMinutes(5)));
        assertThrows(NullPointerException.class,
                () -> new PostgresContextRetrievalBindings(List.of(), request -> true, null));
        assertThrows(IllegalArgumentException.class, () -> bindings(List.of(policy(0), policy(0))));
        assertThrows(IllegalArgumentException.class, () -> bindings(policies(17)));
        for (Duration lifetime : List.of(Duration.ZERO, Duration.ofDays(8))) {
            assertThrows(IllegalArgumentException.class,
                    () -> new PostgresContextRetrievalBindings(List.of(), request -> true, lifetime));
        }
        var source = policy(0).sources().get(0);
        var other = new ContextRetrievalBinding("other", source.generation(), source.queryAllowed(),
                source.reader(), source.documentAllowed(), source.ranker());
        var multiple = new RetrievalPolicy("multiple", "generation", List.of(source, other), context -> true);
        assertThrows(IllegalArgumentException.class, () -> bindings(List.of(multiple)));
    }

    private static PostgresContextRequest request() {
        var deadline = Instant.parse("2030-01-01T00:00:00Z");
        var origin = new Origin(1, "00000000-0000-0000-0000-000000000001", "a".repeat(64), deadline);
        return new PostgresContextRequest(1, origin, "scope", "session", "turn", "command", "b".repeat(64),
                new IntentActor("issuer", "reader", ActorKind.SERVICE), "undeclared", "generation",
                List.of(new PostgresContextRequest.Source("source", "generation")), "query", 1, 0, 0, null,
                deadline, deadline.plusSeconds(300), ContextLimits.standard());
    }

    private static PostgresContextRetrievalBindings bindings(List<RetrievalPolicy> policies) {
        return new PostgresContextRetrievalBindings(policies, request -> true, Duration.ofMinutes(5));
    }

    private static List<RetrievalPolicy> policies(int count) {
        List<RetrievalPolicy> result = new ArrayList<>();
        for (int i = 0; i < count; i++) result.add(policy(i));
        return result;
    }

    private static RetrievalPolicy policy(int index) {
        ContextRetrievalBinding source = new ContextRetrievalBinding("source", "generation",
                query -> true, query -> {
                    throw new AssertionError("Registry validation cannot invoke a source reader");
                },
                (query, document) -> true, (query, document) -> 1);
        return new RetrievalPolicy("policy" + index, "generation", List.of(source), context -> true);
    }

    // Real size throughout; this hook deterministically simulates the mutation window at traversal.
    private static <T> List<T> atIteration(List<T> initial, Consumer<List<T>> mutation) {
        return new CopyOnWriteArrayList<T>(initial) {
            private boolean changed;
            @Override public Iterator<T> iterator() {
                if (!changed) {
                    changed = true;
                    mutation.accept(this);
                }
                return super.iterator();
            }
        };
    }
}
