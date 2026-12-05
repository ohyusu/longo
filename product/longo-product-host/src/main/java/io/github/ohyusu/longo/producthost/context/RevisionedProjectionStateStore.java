package io.github.ohyusu.longo.producthost.context;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * Minimal compare-and-set boundary shared by revisioned Product projections.
 *
 * <p>The projection owns its state type and semantics. This boundary owns only
 * the identical load/CAS lifecycle, avoiding parallel one-off Store types.</p>
 */
public interface RevisionedProjectionStateStore<T> {
    Optional<T> load();

    boolean compareAndSet(long expectedRevision, T next);

    static <T> RevisionedProjectionStateStore<T> inMemory(ToLongFunction<T> revision) {
        Objects.requireNonNull(revision, "revision");
        AtomicReference<T> state = new AtomicReference<>();
        return new RevisionedProjectionStateStore<>() {
            @Override
            public Optional<T> load() {
                return Optional.ofNullable(state.get());
            }

            @Override
            public boolean compareAndSet(long expectedRevision, T next) {
                Objects.requireNonNull(next, "next");
                T current = state.get();
                long currentRevision = current == null ? 0 : revision.applyAsLong(current);
                if (currentRevision != expectedRevision || revision.applyAsLong(next) != expectedRevision + 1) {
                    return false;
                }
                return state.compareAndSet(current, next);
            }
        };
    }

    static <T> RevisionedProjectionStateStore<T> persistent(Supplier<Optional<T>> load,
            BiPredicate<Long, T> compareAndSet) {
        Objects.requireNonNull(load, "load");
        Objects.requireNonNull(compareAndSet, "compareAndSet");
        return new RevisionedProjectionStateStore<>() {
            @Override
            public Optional<T> load() {
                return Objects.requireNonNull(load.get(), "load returned null");
            }

            @Override
            public boolean compareAndSet(long expectedRevision, T next) {
                return compareAndSet.test(expectedRevision, Objects.requireNonNull(next, "next"));
            }
        };
    }
}
