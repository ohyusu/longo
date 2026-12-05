package io.github.ohyusu.longo.harness.session;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** Immutable original-source attachment. Checks never acquire a Session or Memory lock. */
final class LocalMemorySourceFence {
    static final LocalMemorySourceFence NONE = new LocalMemorySourceFence();
    private final LocalContextLineage.Closure closure;
    private final List<Consumer<Instant>> checks;

    private LocalMemorySourceFence() {
        closure = new LocalContextLineage.Closure(List.of(), List.of(), List.of());
        checks = List.of();
    }

    LocalMemorySourceFence(LocalContextLineage.Closure closure, List<Consumer<Instant>> checks) {
        this.closure = Objects.requireNonNull(closure);
        this.checks = List.copyOf(checks);
        if (closure.operations().isEmpty() || checks.size() != closure.operations().size())
            throw new IllegalArgumentException("Every Context ancestor requires an original source fence");
    }

    boolean sameSource(LocalMemorySourceFence other) {
        return closure.equals(Objects.requireNonNull(other).closure);
    }

    void requireCurrent(Instant at) {
        Objects.requireNonNull(at);
        for (var check : checks) check.accept(at);
    }
}
