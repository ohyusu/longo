package io.github.ohyusu.longo.durable.postgres;

import org.assertj.core.api.ThrowableAssert;
import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

/** Waiting may end before the original source and its receipt. Does not substitute a PG receipt oracle. */
class PostgresContextLateCompletionTest {
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static Observation observation(Disposition disposition) {
        return new Observation(disposition, "a".repeat(64), null, NOW);
    }

    @Test void deadlineEndsWaitingButTheSameFutureStillRetainsItsLateObservation() {
        var source = new CompletableFuture<String>();
        var receipt = new AtomicReference<Observation>();
        var completions = new AtomicInteger();
        Observation expected = observation(Disposition.REJECTED);
        var retained = PostgresContextControllerRuntime.retainCompletion(source, (value, failure) -> {
            assertThat(value).isEqualTo("original-source-result");
            assertThat(failure).isNull();
            completions.incrementAndGet();
            receipt.set(expected);
            return expected;
        });
        assertUnknown(() -> PostgresContextControllerRuntime.awaitOriginal(retained, NOW, CLOCK));
        assertThat(source).isNotDone();
        assertThat(receipt).hasNullValue();
        source.complete("original-source-result");
        assertThat(retained.toCompletableFuture().join()).isSameAs(expected);
        assertThat(receipt).hasValue(expected);
        assertThat(completions).hasValue(1);
        assertThat(source.complete("replacement")).isFalse();
        assertThat(completions).hasValue(1);
    }

    @Test void interruptedWaiterDoesNotCancelTheOriginalFailureReceipt() {
        var source = new CompletableFuture<String>();
        var originalFailure = new IllegalStateException("source-failed-after-waiter-left");
        var receipt = new AtomicReference<Observation>();
        var retained = PostgresContextControllerRuntime.retainCompletion(source, (value, failure) -> {
            assertThat(failure).isSameAs(originalFailure);
            var result = observation(Disposition.FAILED);
            receipt.set(result);
            return result;
        });
        Thread.currentThread().interrupt();
        try {
            assertUnknown(() -> PostgresContextControllerRuntime.awaitOriginal(retained, NOW.plusSeconds(10), CLOCK));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally { Thread.interrupted(); }
        assertThat(source).isNotDone();
        source.completeExceptionally(originalFailure);
        assertThat(retained.toCompletableFuture().join().disposition()).isEqualTo(Disposition.FAILED);
        assertThat(receipt).doesNotHaveNullValue();
    }

    @Test void receiptStorageFailureRemainsUnknownAndCannotFabricateAConfirmedResult() {
        var source = CompletableFuture.completedFuture("original-source-result");
        var attempts = new AtomicInteger();
        var retained = PostgresContextControllerRuntime.retainCompletion(source, (value, failure) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("receipt-commit-unconfirmed");
        });
        assertUnknown(() -> PostgresContextControllerRuntime.awaitOriginal(retained, NOW.plusSeconds(10), CLOCK));
        assertThat(attempts).hasValue(1);
        assertThat(retained.toCompletableFuture()).isCompletedExceptionally();
    }

    private static void assertUnknown(ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOfSatisfying(SessionAuthorityException.class,
                failure -> assertThat(failure.reason()).isEqualTo(SessionAuthorityException.Reason.OUTCOME_UNKNOWN));
    }
}
