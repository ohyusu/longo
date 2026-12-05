package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolProgress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Per-occurrence admission gate for disposable Tool progress.
 */
final class ToolProgressGate implements Consumer<ToolProgress>, AutoCloseable {
    static final int MAX_EVENTS = 128;
    static final int MAX_ATTRIBUTES = 16;
    static final int MAX_CHARACTERS = 4_096;
    private static final int MAX_KIND_CHARACTERS = 64;
    private static final int MAX_KEY_CHARACTERS = 64;
    private static final int MAX_VALUE_CHARACTERS = 2_048;
    private static final Pattern KIND = Pattern.compile("[a-z0-9][a-z0-9._-]*");
    private static final Pattern ATTRIBUTE = Pattern.compile("[A-Za-z][A-Za-z0-9._-]*");
    private final RunEventEmitter events;
    private final TurnId turnId;
    private final ToolCallId callId;
    private final AtomicBoolean open = new AtomicBoolean(true);
    private int emitted;

    ToolProgressGate(RunEventEmitter events, TurnId turnId, ToolCallId callId) {
        this.events = Objects.requireNonNull(events, "events");
        this.turnId = Objects.requireNonNull(turnId, "turnId");
        this.callId = Objects.requireNonNull(callId, "callId");
    }

    @Override
    public synchronized void accept(ToolProgress progress) {
        if (!open.get() || emitted >= MAX_EVENTS || progress == null) {
            return;
        }
        Map<String, String> attributes = admitted(progress);
        if (attributes == null) {
            return;
        }
        emitted++;
        events.emitVolatile(AgentEventCodes.TOOL_PROGRESS, turnId, callId, attributes);
    }

    private static Map<String, String> admitted(ToolProgress progress) {
        String kind = progress.kind();
        if (kind.length() > MAX_KIND_CHARACTERS || !KIND.matcher(kind).matches()
                || progress.attributes().size() > MAX_ATTRIBUTES || progress.attributes().containsKey("progressKind")) {
            return null;
        }
        Map<String, String> admitted = new LinkedHashMap<>();
        admitted.put("progressKind", kind);
        int characters = "progressKind".length() + kind.length();
        for (Map.Entry<String, String> entry : progress.attributes().entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null || key.length() > MAX_KEY_CHARACTERS
                    || value.length() > MAX_VALUE_CHARACTERS || !ATTRIBUTE.matcher(key).matches()) {
                return null;
            }
            characters += key.length() + value.length();
            if (characters > MAX_CHARACTERS) {
                return null;
            }
            admitted.put(key, value);
        }
        return Map.copyOf(admitted);
    }

    @Override
    public synchronized void close() {
        open.set(false);
    }
}
