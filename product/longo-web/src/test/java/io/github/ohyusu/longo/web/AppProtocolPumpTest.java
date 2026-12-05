package io.github.ohyusu.longo.web;

import java.io.InputStream;
import java.io.OutputStream;
import io.github.ohyusu.longo.appserver.LongoAppServer;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;

class AppProtocolPumpTest {
    @Test
    void closesAdmissionBeforeReportingFailure() throws Exception {
        LongoAppServer server = new LongoAppServer("pump-test", ignored -> {
            throw new UnsupportedOperationException("No coding task is needed");
        });
        server.serve(InputStream.nullInputStream(), OutputStream.nullOutputStream());
        CountDownLatch reported = new CountDownLatch(1);
        CountDownLatch releaseReporter = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger acknowledgements = new AtomicInteger();
        AtomicInteger completions = new AtomicInteger();
        try (AppProtocolPump pump =
                new AppProtocolPump(server, ignored -> {}, cause -> {
            failure.set(cause);
            reported.countDown();
            try {
                releaseReporter.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, completions::incrementAndGet)) {
            try {
                assertThat(reported.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pump.submit("{}", acknowledgements::incrementAndGet)).isFalse();
                assertThat(acknowledgements).hasValue(0);
                assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
                assertThat(completions).hasValue(0);
            } finally {
                releaseReporter.countDown();
            }
        }
    }

    @Test
    void closesAdmissionBeforePublishingCompletion() throws Exception {
        CountDownLatch initialized = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<AppProtocolPump> owned = new AtomicReference<>();
        AtomicReference<Boolean> lateAccepted = new AtomicReference<>();
        AtomicInteger acknowledgements = new AtomicInteger();
        AtomicReference<String> finalResponse = new AtomicReference<>();
        LongoAppServer server = new LongoAppServer("pump-test", ignored -> {
            throw new UnsupportedOperationException("No coding task is needed");
        });
        try (AppProtocolPump pump = new AppProtocolPump(server, frame -> {
            if (frame.contains("\"type\":\"initialized\"")) {
                initialized.countDown();
            }
            if (frame.contains("\"id\":\"shutdown\"")) {
                finalResponse.set(frame);
            }
        }, failure::set, () -> {
            lateAccepted.set(owned.get().submit("{}", acknowledgements::incrementAndGet));
            completed.countDown();
        })) {
            owned.set(pump);
            assertThat(pump.submit("""
                    {"jsonrpc":"2.0","id":"init","method":"initialize",
                    "params":{"protocolVersion":"2","clientVersion":"pump-test",
                    "capabilities":{"assistantDeltas":true,"approvalRequests":true,"questionRequests":false,
                    "artifactRanges":true,"workspaceDiffPages":true}}}
                    """
                        .replace("\n", ""), acknowledgements::incrementAndGet))
                .isTrue();
            assertThat(initialized.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(pump.submit("""
                    {"jsonrpc":"2.0","id":"shutdown","method":"runtime/shutdown","params":{}}
                    """
                        .strip(), acknowledgements::incrementAndGet))
                .isTrue();
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(finalResponse.get()).contains("\"accepted\":true");
            assertThat(lateAccepted.get()).isFalse();
            assertThat(acknowledgements).hasValue(2);
            assertThat(failure.get()).isNull();
        }
    }
}
