package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Bounded per-run replay, accessed under the projector lock. */
final class RunEventHistory {
    private static final int MAX_COMPACT_DELTA_CHARACTERS = 48 * 1_024;
    private static final int MAX_RETAINED_SNAPSHOT_EVENTS = 10_000;
    private static final long MAX_RETAINED_SNAPSHOT_BYTES = 16L * 1_024 * 1_024;
    private static final int MAX_SNAPSHOT_PAGE_BYTES = 512 * 1_024;
    private final List<AppProtocol.AppEvent> snapshotEvents = new ArrayList<>();
    private long snapshotBytes;
    private long frozenThroughSequence;
    private long pagedThroughSequence;
    private boolean snapshotComplete = true;
    private AppProtocol.AppEvent retainedTerminal;

    private long currentSequence;

    long nextSequence() {
        return currentSequence + 1;
    }

    SnapshotPage snapshot(long requestedSequence, int cursor, int maximum) {
        if (requestedSequence < 0 || requestedSequence > currentSequence) {
            throw new IllegalArgumentException("Runtime snapshot watermark is outside the current Run");
        }
        if (maximum < 1 || maximum > AppProtocolLimits.MAX_RUNTIME_SNAPSHOT_EVENTS) {
            throw new IllegalArgumentException("Runtime snapshot page exceeds its event bound");
        }
        long resolvedSequence = requestedSequence == 0 ? currentSequence : requestedSequence;
        frozenThroughSequence = Math.max(frozenThroughSequence, resolvedSequence);
        if (!snapshotComplete && resolvedSequence > pagedThroughSequence) {
            if (cursor != 0) {
                throw new IllegalArgumentException("Incomplete Runtime snapshots have no page cursor");
            }
            if (retainedTerminal != null && retainedTerminal.sequence() <= resolvedSequence) {
                return new SnapshotPage(resolvedSequence, 0, List.of(retainedTerminal), -1, 1, false, true);
            }
            return new SnapshotPage(resolvedSequence, 0, List.of(), -1, 0, false, false);
        }
        List<AppProtocol.AppEvent> stable =
                snapshotEvents
            .stream()
            .filter(event -> event.sequence() <= resolvedSequence)
            .toList();
        boolean terminal =
                stable
            .stream()
            .anyMatch(event -> event.type().equals("run/completed") || event.type().equals("run/failed"));
        if (cursor < 0 || cursor > stable.size()) {
            throw new IllegalArgumentException("Runtime snapshot cursor exceeds the stable watermark");
        }
        List<AppProtocol.AppEvent> page = new ArrayList<>();
        int bytes = 0;
        int index = cursor;
        while (index < stable.size() && page.size() < maximum) {
            AppProtocol.AppEvent event = stable.get(index);
            int eventBytes = encodedEventBytes(event);
            if (!page.isEmpty() && bytes + eventBytes > MAX_SNAPSHOT_PAGE_BYTES) {
                break;
            }
            page.add(event);
            bytes = Math.addExact(bytes, eventBytes);
            index++;
        }
        int next = index < stable.size() ? index : -1;
        if (next >= 0) {
            pagedThroughSequence = Math.max(pagedThroughSequence, resolvedSequence);
        }
        return new SnapshotPage(resolvedSequence, cursor, List.copyOf(page), next, stable.size(), true, terminal);
    }

    void retain(AppProtocol.AppEvent event) {
        if (event.sequence() != nextSequence()) {
            throw new IllegalArgumentException("Runtime event sequence is not contiguous");
        }
        currentSequence = event.sequence();
        if (event.type().equals("run/completed") || event.type().equals("run/failed")) {
            retainedTerminal = event;
        }
        if (!snapshotComplete) {
            return;
        }
        AppProtocol.AppEvent retained = compactVolatileProjection(event);
        if (retained != event) {
            AppProtocol.AppEvent previous = snapshotEvents.remove(snapshotEvents.size() - 1);
            snapshotBytes -= encodedEventBytes(previous);
        }
        long retainedBytes = encodedEventBytes(retained);
        if (snapshotEvents.size() >= MAX_RETAINED_SNAPSHOT_EVENTS
                || snapshotBytes + retainedBytes > MAX_RETAINED_SNAPSHOT_BYTES) {
            snapshotComplete = false;
            // A published nextCursor promises the same immutable cut on later pages.
            // Retain only that bounded prefix, shared by all outstanding watermarks.
            // New snapshots still see incomplete history and no partial event stream.
            snapshotEvents.removeIf(item -> item.sequence() > pagedThroughSequence);
            return;
        }
        snapshotEvents.add(retained);
        snapshotBytes += retainedBytes;
    }

    private AppProtocol.AppEvent compactAssistantDelta(AppProtocol.AppEvent event) {
        if (!event.type().equals("assistant/delta") || snapshotEvents.isEmpty()) {
            return event;
        }
        AppProtocol.AppEvent previous = snapshotEvents.get(snapshotEvents.size() - 1);
        if (!previous.type().equals("assistant/delta") || previous.sequence() <= frozenThroughSequence
                || !previous.turnId().equals(event.turnId()) || !previous.toolCallId().equals(event.toolCallId())
                || !previous.data().keySet().equals(Set.of("text")) || !event.data().keySet().equals(Set.of("text"))
                || !(previous.data().get("text") instanceof String before)
                || !(event.data().get("text") instanceof String delta)
                || before.length() + delta.length() > MAX_COMPACT_DELTA_CHARACTERS) {
            return event;
        }
        return new AppProtocol.AppEvent(event.schemaVersion(), event.eventId(), event.sessionId(), event.runId(),
                event.turnId(), event.toolCallId(), event.sequence(), event.occurredAt(), event.type(),
                event.authoritative(), Map.of("text", before + delta));
    }

    private AppProtocol.AppEvent compactVolatileProjection(AppProtocol.AppEvent event) {
        AppProtocol.AppEvent assistant = compactAssistantDelta(event);
        if (assistant != event || snapshotEvents.isEmpty()
                || !(event.type().equals("provider/progress") || event.type().equals("tool/progress"))) {
            return assistant;
        }
        AppProtocol.AppEvent previous = snapshotEvents.get(snapshotEvents.size() - 1);
        if (!previous.type().equals(event.type()) || previous.sequence() <= frozenThroughSequence
                || !previous.turnId().equals(event.turnId()) || !previous.toolCallId().equals(event.toolCallId())
                || previous.authoritative() || event.authoritative()) {
            return event;
        }
        return new AppProtocol.AppEvent(event.schemaVersion(), event.eventId(), event.sessionId(), event.runId(),
                event.turnId(), event.toolCallId(), event.sequence(), event.occurredAt(), event.type(), false,
                event.data());
    }

    private static int encodedEventBytes(AppProtocol.AppEvent event) {
        return ProtocolJson.notification("run/event", event).length;
    }

    record SnapshotPage(long snapshotSequence, int cursor, List<AppProtocol.AppEvent> events, int nextCursor,
            int totalEvents, boolean complete, boolean terminal) {
        SnapshotPage {
            events = List.copyOf(events);
        }
    }
}
