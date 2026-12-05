package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.InteractiveTerminalService;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class LongoAppServerCleanupTest {
    @Test
    void endOfInputStillClosesHostWhenTerminalCleanupFails() {
        RuntimeException terminalFailure = new IllegalStateException("Terminal cleanup failed");
        CleanupHost host = new CleanupHost(terminalFailure, null);

        Throwable observed = catchThrowable(() -> serve(host, new ByteArrayInputStream(new byte[0])));

        assertThat(observed).isSameAs(terminalFailure);
        assertThat(host.closeOrder).containsExactly("terminal", "host");
        assertThat(observed.getSuppressed()).isEmpty();
    }

    @Test
    void inputFailureRemainsPrimaryWhenOwnedResourcesAlsoFailToClose() {
        IOException inputFailure = new IOException("Input failed");
        RuntimeException terminalFailure = new IllegalStateException("Terminal cleanup failed");
        RuntimeException hostFailure = new IllegalStateException("Host cleanup failed");
        CleanupHost host = new CleanupHost(terminalFailure, hostFailure);
        InputStream failedInput = new InputStream() {
            @Override
            public int read() throws IOException {
                throw inputFailure;
            }
        };

        Throwable observed = catchThrowable(() -> serve(host, failedInput));

        assertThat(observed).isSameAs(inputFailure);
        assertThat(host.closeOrder).containsExactly("terminal", "host");
        assertThat(observed.getSuppressed()).containsExactly(terminalFailure, hostFailure);
    }

    @Test
    void sharedCleanupFailureDoesNotPreventTheRemainingCloseAttempts() {
        RuntimeException sharedFailure = new IllegalStateException("Retained terminal cleanup failure");
        CleanupHost host = new CleanupHost(sharedFailure, sharedFailure);

        Throwable observed = catchThrowable(() -> serve(host, new ByteArrayInputStream(new byte[0])));

        assertThat(observed).isSameAs(sharedFailure);
        assertThat(host.closeOrder).containsExactly("terminal", "host");
        assertThat(observed.getSuppressed()).isEmpty();
    }

    @Test
    void normalEndOfInputClosesEachOwnerOnceInOrder() throws IOException {
        CleanupHost host = new CleanupHost(null, null);

        serve(host, new ByteArrayInputStream(new byte[0]));

        assertThat(host.closeOrder).containsExactly("terminal", "host");
    }

    private static void serve(CleanupHost host, InputStream input) throws IOException {
        new LongoAppServer("cleanup-test", host).serve(input, new ByteArrayOutputStream());
    }

    private static final class CleanupHost implements CodeProductHost {
        private final List<String> closeOrder = new ArrayList<>();
        private final RuntimeException terminalFailure;
        private final RuntimeException hostFailure;

        private CleanupHost(RuntimeException terminalFailure, RuntimeException hostFailure) {
            this.terminalFailure = terminalFailure;
            this.hostFailure = hostFailure;
        }

        @Override
        public Set<CodeProductCapability> capabilities() {
            return Set.of();
        }

        @Override
        public CodeTask open(CodeTaskRequest request) {
            throw new AssertionError("EOF must not open a task");
        }

        @Override
        public Optional<InteractiveTerminalService> interactiveTerminals() {
            return Optional.of(new InteractiveTerminalService() {
                @Override
                public boolean hasActive() {
                    return false;
                }

                @Override
                public AppProtocol.TerminalListResult list(AppProtocol.TerminalListParams params) {
                    throw new AssertionError("EOF must not list terminals");
                }

                @Override
                public AppProtocol.TerminalOpenResult open(AppProtocol.TerminalOpenParams params) {
                    throw new AssertionError("EOF must not open a terminal");
                }

                @Override
                public AppProtocol.TerminalReadResult read(AppProtocol.TerminalReadParams params) {
                    throw new AssertionError("EOF must not read a terminal");
                }

                @Override
                public AppProtocol.TerminalWriteResult write(AppProtocol.TerminalWriteParams params) {
                    throw new AssertionError("EOF must not write a terminal");
                }

                @Override
                public AppProtocol.TerminalResizeResult resize(AppProtocol.TerminalResizeParams params) {
                    throw new AssertionError("EOF must not resize a terminal");
                }

                @Override
                public AppProtocol.TerminalCloseResult close(AppProtocol.TerminalCloseParams params) {
                    throw new AssertionError("EOF must not dispatch a terminal request");
                }

                @Override
                public void close() {
                    closeOrder.add("terminal");
                    if (terminalFailure != null) {
                        throw terminalFailure;
                    }
                }
            });
        }

        @Override
        public void close() {
            closeOrder.add("host");
            if (hostFailure != null) {
                throw hostFailure;
            }
        }
    }
}
