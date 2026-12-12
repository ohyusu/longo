package io.github.ohyusu.longo.appserver.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RunEventHistoryTest {
    @Test
    void overflowRetainsOnlyTheTerminalEventWithoutAdvancingEarlierWatermarks() {
        RunEventHistory history = new RunEventHistory();
        for (int index = 0; index < 10_001; index++) {
            history.retain(event(history, "tool/completed"));
        }
        var before = history.snapshot(0, 0, 1);
        assertFalse(before.complete());
        assertFalse(before.terminal());
        assertTrue(before.events().isEmpty());
        var terminal = event(history, "run/failed");
        history.retain(terminal);
        assertEquals(before, history.snapshot(before.snapshotSequence(), 0, 1));
        var latest = history.snapshot(0, 0, 1);
        assertTrue(latest.terminal());
        assertFalse(latest.complete());
        assertEquals(List.of(terminal), latest.events());
        assertEquals(-1, latest.nextCursor());
        assertThrows(IllegalArgumentException.class, () -> history.snapshot(0, 1, 1));
    }

    @Test
    void aTerminalEventCanItselfCrossTheRetentionLimit() {
        RunEventHistory history = new RunEventHistory();
        for (int index = 0; index < 10_000; index++) {
            history.retain(event(history, "tool/completed"));
        }
        assertTrue(history.snapshot(0, 0, 1).complete());
        var terminal = event(history, "run/completed");
        history.retain(terminal);
        var latest = history.snapshot(0, 0, 1);
        assertFalse(latest.complete());
        assertTrue(latest.terminal());
        assertEquals(List.of(terminal), latest.events());
    }

    @Test
    void overflowBetweenPagesKeepsThePublishedCutForContinuationOnly() {
        RunEventHistory history = new RunEventHistory();
        for (int index = 0; index < 9_999; index++) {
            history.retain(event(history, "tool/completed"));
        }
        var first = history.snapshot(0, 0, 128);
        assertTrue(first.complete());
        assertEquals(128, first.nextCursor());
        var second = history.snapshot(first.snapshotSequence(), first.nextCursor(), 128);
        history.retain(event(history, "tool/completed"));
        var later = history.snapshot(0, 0, 128);
        var terminal = event(history, "run/completed");
        history.retain(terminal);

        var latest = history.snapshot(0, 0, 128);
        assertFalse(latest.complete());
        assertTrue(latest.terminal());
        assertEquals(List.of(terminal), latest.events());
        assertThrows(IllegalArgumentException.class, () -> history.snapshot(0, first.nextCursor(), 128));
        assertEquals(second, history.snapshot(first.snapshotSequence(), first.nextCursor(), 128));
        for (var page : List.of(first, later)) {
            var tail = history.snapshot(page.snapshotSequence(), page.totalEvents() - 1, 128);
            assertTrue(tail.complete());
            assertFalse(tail.terminal());
            assertEquals(page.totalEvents(), tail.totalEvents());
            assertEquals(page.snapshotSequence(), tail.events().get(0).sequence());
            assertEquals(-1, tail.nextCursor());
        }
    }

    private static AppProtocol.AppEvent event(RunEventHistory history, String type) {
        long sequence = history.nextSequence();
        return new AppProtocol.AppEvent(1, "appevt_" + sequence, "session", "run", "turn", "tool", sequence,
                "2026-01-01T00:00:00Z", type, true, Map.of());
    }
}
