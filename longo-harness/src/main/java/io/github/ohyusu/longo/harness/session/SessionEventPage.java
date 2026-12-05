package io.github.ohyusu.longo.harness.session;

import java.util.List;

/**
 * Complete retained tail through one atomic watermark; no events are evicted.
 * @param after exclusive requested sequence
 * @param watermark inclusive returned sequence
 * @param events ordered lifecycle facts after the cursor
 */
public record SessionEventPage(long after, long watermark, List<SessionEvent> events) {
    /**
     * Freezes the event page.
     *
     * @param after exclusive requested sequence
     * @param watermark inclusive returned sequence
     * @param events ordered lifecycle facts after the cursor
     */
    public SessionEventPage {
        events = List.copyOf(events);
        if (after < 0 || after > watermark) {
            throw new IllegalArgumentException("Invalid event cursor");
        }
    }
}
