package io.github.ohyusu.longo.appserver.protocol;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@Timeout(10)
class AppProtocolValueSnapshotContractTest {
    @Test
    void rejectsAttributesThatGrowBeyondTheirOwnedEntryBound() throws Exception {
        try (CopyMutation copy = new CopyMutation()) {
            Map<String, String> attributes = growingMap(copy, 24, "value");
            copy.start(() -> attributes.put("extra", "value"));
            Throwable rejected = catchThrowable(() -> reference(attributes));
            copy.finish();
            assertThat(rejected).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("too many entries");
        }
    }

    @Test
    void rejectsAJsonObjectThatGrowsBeyondItsOwnedEntryBound() throws Exception {
        try (CopyMutation copy = new CopyMutation()) {
            Map<String, Object> values = growingMap(copy, 128, Boolean.TRUE);
            copy.start(() -> values.put("extra", Boolean.TRUE));
            Throwable rejected = catchThrowable(() -> AppProtocol.boundedJsonObject(values, "facts"));
            copy.finish();
            assertThat(rejected).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("JSON object bound");
        }
    }

    @Test
    void rejectsAJsonListThatGrowsBeyondItsOwnedElementBound() throws Exception {
        try (CopyMutation copy = new CopyMutation()) {
            var values = new CopyOnWriteArrayList<Boolean>(Collections.nCopies(4_096, Boolean.TRUE)) {
                @Override
                public Boolean get(int index) {
                    if (index == 0) {
                        copy.beforeSnapshot();
                    }
                    return super.get(index);
                }
            };
            copy.start(() -> values.add(Boolean.TRUE));
            Throwable rejected = catchThrowable(() -> AppProtocol.boundedJsonObject(Map.of("values", values), "facts"));
            copy.finish();
            assertThat(rejected).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("JSON list bound");
        }
    }

    @Test
    void acceptsStableExactBoundsWithoutChangingTheScalarContract() {
        var attributes = new ConcurrentHashMap<String, String>();
        var facts = new ConcurrentHashMap<String, Object>();
        for (int index = 0; index < 128; index++) {
            facts.put("key-" + index, Boolean.TRUE);
            if (index < 24) {
                attributes.put("key-" + index, "value");
            }
        }
        assertThat(reference(attributes).attributes()).hasSize(24);
        assertThat(AppProtocol.boundedJsonObject(facts, "facts")).hasSize(128);
        Map<String, Object> copied = AppProtocol.boundedJsonObject(
                Map.of("values", Collections.nCopies(4_096, Boolean.TRUE)), "facts");
        assertThat((List<?>) copied.get("values")).hasSize(4_096);
    }

    private static AppProtocol.ProductPromptPart reference(Map<String, String> attributes) {
        return new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "",
                "file", "reference", "Label", attributes);
    }

    private static <T> Map<String, T> growingMap(CopyMutation copy, int count, T value) {
        var result = new ConcurrentHashMap<String, T>() {
            @Override
            public Set<Map.Entry<String, T>> entrySet() {
                copy.beforeSnapshot();
                return super.entrySet();
            }
        };
        for (int index = 0; index < count; index++) {
            result.put("key-" + index, value);
        }
        return result;
    }

    private static final class CopyMutation implements AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch changed = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private Thread writer;

        void start(Runnable mutation) {
            writer = new Thread(() -> {
                try {
                    await(entered);
                    mutation.run();
                } catch (Throwable current) {
                    failure.set(current);
                } finally {
                    changed.countDown();
                }
            }, "protocol-value-snapshot-writer");
            writer.start();
        }

        void beforeSnapshot() {
            entered.countDown();
            await(changed);
        }

        void finish() throws InterruptedException {
            writer.join(5_000);
            assertThat(writer.isAlive()).as("fixture writer exited").isFalse();
            assertThat(failure.get()).as("fixture mutation completed").isNull();
        }

        @Override
        public void close() throws InterruptedException {
            entered.countDown();
            changed.countDown();
            if (writer != null) {
                writer.join(5_000);
                if (writer.isAlive()) {
                    writer.interrupt();
                    writer.join(1_000);
                }
                assertThat(writer.isAlive()).as("fixture writer exited").isFalse();
            }
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Fixture barrier was not reached");
                }
            } catch (InterruptedException current) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Fixture barrier was interrupted", current);
            }
        }
    }
}
