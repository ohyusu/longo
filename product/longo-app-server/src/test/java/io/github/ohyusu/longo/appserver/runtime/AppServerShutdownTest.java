package io.github.ohyusu.longo.appserver.runtime;

import org.junit.jupiter.api.Test;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;

class AppServerShutdownTest {
    @Test
    void anAcceptedIdleShutdownPreventsAllLaterAdmission() throws Exception {
        AppServerShutdown shutdown = new AppServerShutdown();
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        InputStream input = new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public void close() {
                closes.incrementAndGet();
            }
        };
        assertThat(shutdown.ifIdle(() -> true, input)).isFalse();
        assertThat(closes).hasValue(0);
        shutdown.admit(requests::incrementAndGet);
        assertThat(shutdown.ifIdle(() -> false, input)).isTrue();
        shutdown.admit(requests::incrementAndGet);
        assertThat(shutdown.requested()).isTrue();
        assertThat(closes).hasValue(1);
        assertThat(requests).hasValue(1);
    }

    @Test
    void aBusyAdmissionIsRejectedImmediatelyAndNeverSchedulesALateShutdown() throws Exception {
        AppServerShutdown shutdown = new AppServerShutdown();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread request = new Thread(() -> shutdown.admit(() -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }));
        request.start();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(shutdown.ifIdle(() -> false, InputStream.nullInputStream())).isFalse();
            assertThat(shutdown.requested()).isFalse();
        } finally {
            release.countDown();
            request.join(5_000);
        }
        assertThat(request.isAlive()).isFalse();
        assertThat(shutdown.requested()).isFalse();
    }
}
