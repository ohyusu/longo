package io.github.ohyusu.longo.web;

import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LongoWebServerLifecycleTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentCloseLeavesNoListenerBeforeOrAfterSocketBinding(boolean socketAlreadyBound) throws Exception {
        LongoWebServer server = new LongoWebServer();
        Javalin application = application(server);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        var pause = (io.javalin.event.LifecycleEventListener) () -> {
            starting.countDown();
            if (!releaseStart.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test did not release the original server startup");
            }
        };
        if (socketAlreadyBound) {
            application.unsafe.events.serverStarted(pause);
        } else {
            application.unsafe.events.serverStarting(pause);
        }
        CompletableFuture<URI> started = new CompletableFuture<>();
        CompletableFuture<Void> closed = new CompletableFuture<>();
        Thread starter = new Thread(() -> {
            try {
                started.complete(server.start());
            } catch (Throwable failure) {
                started.completeExceptionally(failure);
            }
        }, "web-lifecycle-start");
        Thread closer = new Thread(() -> {
            try {
                server.close();
                closed.complete(null);
            } catch (Throwable failure) {
                closed.completeExceptionally(failure);
            }
        }, "web-lifecycle-close");
        try {
            starter.start();
            assertThat(starting.await(5, TimeUnit.SECONDS)).isTrue();
            closer.start();
            awaitCloseAttempt(closer, closed);
            releaseStart.countDown();
            URI uri = started.get(5, TimeUnit.SECONDS);
            closed.get(5, TimeUnit.SECONDS);

            boolean listenerAcceptsConnections;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 500);
                listenerAcceptsConnections = true;
            } catch (IOException stopped) {
                listenerAcceptsConnections = false;
            }
            assertThat(listenerAcceptsConnections)
                .as("The original listener must be gone when close returns")
                .isFalse();
            assertThat(application.jettyServer().server().isStopped()).isTrue();
            assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class);
        } finally {
            releaseStart.countDown();
            starter.join(5_000);
            if (closer.getState() != Thread.State.NEW) {
                closer.join(5_000);
            }
            application.stop();
            server.close();
        }
    }

    @Test
    void closingBeforeStartupPreventsOpeningAListener() throws Exception {
        LongoWebServer server = new LongoWebServer();
        try (server) {
            server.close();
            assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
            assertThat(application(server).jettyServer().server().isStopped()).isTrue();
        }
    }

    private static Javalin application(LongoWebServer server) throws Exception {
        Field field = LongoWebServer.class.getDeclaredField("application");
        field.setAccessible(true);
        return (Javalin) field.get(server);
    }

    private static void awaitCloseAttempt(Thread closer, CompletableFuture<Void> closed) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            if (closed.isDone()) {
                closed.get(1, TimeUnit.SECONDS);
                return;
            }
            ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(closer.getId(), 32);
            if (info != null && (info.getThreadState() == Thread.State.BLOCKED
                    || info.getThreadState() == Thread.State.WAITING)) {
                for (StackTraceElement frame : info.getStackTrace()) {
                    if (frame.getClassName().equals(LongoWebServer.class.getName())
                            && frame.getMethodName().equals("close")) {
                        return;
                    }
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        throw new AssertionError("Close did not enter the original owner's lifecycle");
    }
}
