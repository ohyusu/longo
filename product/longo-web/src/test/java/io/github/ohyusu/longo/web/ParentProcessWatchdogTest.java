package io.github.ohyusu.longo.web;

import org.junit.jupiter.api.Test;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParentProcessWatchdogTest {
    @Test
    void closesTheProductHostWhenTheExactDesktopOwnerExits() throws Exception {
        CompletableFuture<Object> exit = new CompletableFuture<>();
        CountDownLatch closed = new CountDownLatch(1);
        ParentProcessWatchdog.OwnerProcess owner = owner(true, exit);

        try (ParentProcessWatchdog watchdog = ParentProcessWatchdog.start(41329, closed::countDown, pid -> pid == 41329
                ? Optional.of(owner)
                : Optional.empty())) {
            assertThat(watchdog).isNotNull();
            assertThat(closed.getCount()).isOne();
            exit.complete(null);
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void normalHostClosureDisarmsTheOwnerExitCallback() throws Exception {
        CompletableFuture<Object> exit = new CompletableFuture<>();
        CountDownLatch closed = new CountDownLatch(1);
        ParentProcessWatchdog watchdog =
                ParentProcessWatchdog.start(41329, closed::countDown, ignored -> Optional.of(owner(true, exit)));

        watchdog.close();
        exit.complete(null);

        assertThat(closed.await(100, TimeUnit.MILLISECONDS)).isFalse();
    }

    @Test
    void rejectsMissingDeadCurrentAndInvalidOwners() {
        assertThatThrownBy(() -> ParentProcessWatchdog.start(0, () -> {}, ignored -> Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParentProcessWatchdog.start(ProcessHandle.current().pid(), () -> {},
                ignored -> Optional.of(owner(true, new CompletableFuture<>()))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParentProcessWatchdog.start(41329, () -> {}, ignored -> Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParentProcessWatchdog.start(41329, () -> {},
                ignored -> Optional.of(owner(false, new CompletableFuture<>()))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static ParentProcessWatchdog.OwnerProcess owner(boolean alive, CompletableFuture<?> exit) {
        return new ParentProcessWatchdog.OwnerProcess() {
            @Override
            public boolean alive() {
                return alive;
            }

            @Override
            public CompletableFuture<?> exit() {
                return exit;
            }
        };
    }
}
