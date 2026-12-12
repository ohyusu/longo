package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

class RequestLedgerCapacityTest {
    @Test
    @Timeout(15)
    void theLastIdentitySlotIsReservedBeforeEitherLaneCanDispatch() throws Exception {
        RequestLedger ledger = almostFull();
        var ready = new CyclicBarrier(2);
        var admitted = new AtomicInteger();
        var rejected = new AtomicInteger();
        var winner = new AtomicReference<String>();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> compete(ledger, ready, "ordinary", admitted, rejected, winner));
            var second = workers.submit(() -> compete(ledger, ready, "control", admitted, rejected, winner));
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertEquals(1, admitted.get(), "Only one request may reach a business dispatcher");
            assertEquals(1, rejected.get());
            String id = winner.get();
            assertArrayEquals(bytes(id), ledger.lookup(id, id).response());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void completedReadsRotateWithoutEvictingEffectsOrBlockingControls() {
        var ledger = new RequestLedger();
        ledger.lookup("write", "original", "run/start");
        ledger.remember("write", "original", bytes("receipt"));
        for (int i = 0; i < 8_192; i++) {
            String id = "read-" + i;
            ledger.lookup(id, id, "session/list");
            ledger.remember(id, id, bytes("reply"));
        }
        assertArrayEquals(bytes("receipt"), ledger.lookup("write", "original", "run/start").response());
        assertThrows(ProtocolJson.ProtocolFailure.class, () -> ledger.lookup("write", "changed", "session/list"));
        for (var method : java.util.List.of("run/cancel", "runtime/attach", "approval/respond", "runtime/shutdown")) {
            assertNull(ledger.lookup(method, method, method).response());
        }
    }

    @Test
    void aReservedRequestCanStoreItsReceiptAfterCapacityBecomesFull() {
        RequestLedger ledger = almostFull();
        RequestLedger.Lookup reserved = ledger.lookup("last", "last-intent");
        assertNull(reserved.response());
        assertFalse(reserved.knownWithoutResponse());
        assertThrows(ProtocolJson.ProtocolFailure.class, () -> ledger.lookup("overflow", "overflow"));
        assertDoesNotThrow(() -> ledger.remember("last", "last-intent", bytes("last-result")));
        assertArrayEquals(bytes("last-result"), ledger.lookup("last", "last-intent").response());
    }

    @Test
    void anInFlightIdentityCannotAdmitDifferentContentOrPublishAnotherIntent() {
        RequestLedger ledger = new RequestLedger();
        ledger.lookup("original", "first-intent");
        var conflict = assertThrows(ProtocolJson.ProtocolFailure.class,
                () -> ledger.lookup("original", "second-intent"));
        assertEquals(AppProtocol.AppErrorReason.REQUEST_ID_REUSED, conflict.reason());
        assertThrows(IllegalStateException.class,
                () -> ledger.remember("original", "second-intent", bytes("wrong")));
        assertTrue(ledger.lookup("original", "first-intent").knownWithoutResponse());
        ledger.remember("original", "first-intent", bytes("correct"));
        assertArrayEquals(bytes("correct"), ledger.lookup("original", "first-intent").response());
    }

    private static RequestLedger almostFull() {
        RequestLedger ledger = new RequestLedger();
        for (int i = 0; i < 4_095; i++) {
            String id = "settled-" + i;
            ledger.lookup(id, id);
            ledger.remember(id, id, bytes("done"));
        }
        return ledger;
    }

    private static void compete(RequestLedger ledger, CyclicBarrier ready, String id,
            AtomicInteger admitted, AtomicInteger rejected, AtomicReference<String> winner) {
        try {
            ready.await(5, TimeUnit.SECONDS);
            boolean accepted = true;
            try {
                ledger.lookup(id, id);
                admitted.incrementAndGet();
            } catch (ProtocolJson.ProtocolFailure full) {
                assertEquals(AppProtocol.AppErrorReason.REQUEST_CAPACITY, full.reason());
                rejected.incrementAndGet();
                accepted = false;
            }
            // Both lanes finish admission before either is allowed to publish a result.
            ready.await(5, TimeUnit.SECONDS);
            if (accepted) {
                winner.set(id);
                ledger.remember(id, id, bytes(id));
            }
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
