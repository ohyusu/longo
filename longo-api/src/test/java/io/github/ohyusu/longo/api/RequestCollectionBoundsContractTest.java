package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicy;
import io.github.ohyusu.longo.api.session.ChildSettlementRequest;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.MemoryClaimRef;
import io.github.ohyusu.longo.api.session.MemoryClaimVersion;
import io.github.ohyusu.longo.api.session.MemoryScopeRef;
import io.github.ohyusu.longo.api.session.MemorySourceRef;
import io.github.ohyusu.longo.api.session.MemoryUse;
import io.github.ohyusu.longo.api.session.MemoryWriteRequest;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import java.time.Instant;
import java.util.AbstractList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestCollectionBoundsContractTest {
    private static final MemoryScopeRef MEMORY = new MemoryScopeRef("memory");
    private static final SessionRef SESSION = SessionRef.of("session-scope", "session");

    @Test
    void memoryUseRejectsOversizedClaimsBeforeCopying() {
        assertThatThrownBy(() -> new MemoryUse(MEMORY, unreadableList()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Memory use bound or duplicate claim");
    }

    @Test
    void memoryWriteRejectsOversizedSourcesBeforeCopying() {
        assertThatThrownBy(() -> write("assertion", unreadableList()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Memory contribution bound");
    }

    @Test
    void childSettlementRejectsOversizedMembershipBeforeCopying() {
        assertThatThrownBy(() -> new ChildSettlementRequest(1, unreadableList()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Invalid child settlement membership");
    }

    @Test
    @Timeout(15)
    void releasePolicyLimitsTheOwnedSetWhenInputGrowsAfterPrecheck() throws Exception {
        CountDownLatch iterationStarted = new CountDownLatch(1);
        CountDownLatch iterationAllowed = new CountDownLatch(1);
        List<String> releases = new CopyOnWriteArrayList<>() {
            @Override
            public Iterator<String> iterator() {
                iterationStarted.countDown();
                try {
                    if (!iterationAllowed.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Test did not release the policy snapshot");
                    }
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
                return super.iterator();
            }
        };
        releases.add(digest(0));
        FutureTask<ReleaseAdmissionPolicy> construction = new FutureTask<>(() -> policy(releases));
        Thread thread = new Thread(construction, "policy-snapshot-boundary");
        thread.start();
        try {
            assertThat(iterationStarted.await(5, TimeUnit.SECONDS)).isTrue();
            releases.addAll(IntStream.rangeClosed(1, 1_024).mapToObj(RequestCollectionBoundsContractTest::digest).toList());
            iterationAllowed.countDown();

            assertThatThrownBy(() -> construction.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("Admitted Release set must contain 1..1024 entries");
        } finally {
            iterationAllowed.countDown();
            thread.interrupt();
            thread.join(2_000);
            assertThat(thread.isAlive()).isFalse();
        }
    }

    @Test
    void acceptsExistingCollectionLimitsAndTheEmptyMemoryChoice() {
        var claims = IntStream.range(0, 64).mapToObj(index -> new MemoryClaimVersion(
                new MemoryClaimRef(MEMORY, CommandRef.of(SESSION.scope(), "claim-" + index)), 1, digest(index))).toList();
        assertThat(new MemoryUse(MEMORY, claims).claims()).hasSize(64);
        assertThat(SubmitRequest.text("input").withMemory(new MemoryUse(MEMORY, List.of())).memory()).isEmpty();

        var sources = IntStream.range(0, 8).mapToObj(index -> source(index)).toList();
        assertThat(write("assertion", sources).sources()).hasSize(8);

        var items = IntStream.range(0, 1_024).mapToObj(index -> new ChildSettlementRequest.Item(
                CommandRef.of(SESSION.scope(), "work-" + index), Optional.empty(),
                ChildSettlementRequest.Disposition.NOT_ADOPTED, "failed")).toList();
        assertThat(new ChildSettlementRequest(1, items).items()).hasSize(1_024);
        assertThat(policy(IntStream.range(0, 1_024).mapToObj(RequestCollectionBoundsContractTest::digest).toList())
                .admittedReleaseRefs()).hasSize(1_024);
    }

    @Test
    void memoryTextRetainsTheExistingUtf8ByteBoundary() {
        for (String exact : List.of("a".repeat(4_096), "\u4e2d".repeat(1_365) + "a",
                "\uD83D\uDE00".repeat(1_024))) {
            assertThat(write(exact, List.of(source(0))).text()).isSameAs(exact);
            assertThatThrownBy(() -> write(exact + "a", List.of(source(0))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Memory contribution bound");
        }
    }

    private static MemoryWriteRequest write(String text, List<MemorySourceRef> sources) {
        return new MemoryWriteRequest(MEMORY, Optional.empty(), MemoryWriteRequest.Kind.FACT_ASSERTION,
                text, Optional.empty(), Optional.empty(), sources);
    }

    private static MemorySourceRef source(int index) {
        return new MemorySourceRef.SubmissionSource(SESSION, CommandRef.of(SESSION.scope(), "source-" + index));
    }

    private static ReleaseAdmissionPolicy policy(List<String> releases) {
        return new ReleaseAdmissionPolicy("domain", 1, digest(0), releases, Instant.EPOCH,
                ReleaseAdmissionPolicy.Origin.BOOTSTRAP, Optional.empty());
    }

    private static String digest(int value) {
        String suffix = Integer.toHexString(value);
        return "sha256:" + "0".repeat(64 - suffix.length()) + suffix;
    }

    private static <T> List<T> unreadableList() {
        return new AbstractList<>() {
            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }

            @Override
            public T get(int index) {
                throw new AssertionError("Oversized input must be rejected before reading elements");
            }

            @Override
            public Object[] toArray() {
                throw new AssertionError("Oversized input must be rejected before allocating an array");
            }

            @Override
            public <A> A[] toArray(A[] target) {
                throw new AssertionError("Oversized input must be rejected before copying");
            }
        };
    }
}
