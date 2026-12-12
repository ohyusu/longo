package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Owns bounded request identities and replay bytes for one protocol connection. */
final class RequestLedger {
    private static final int MAX_REQUEST_IDENTITIES = 4_096;
    private static final long MAX_CACHED_RESPONSE_BYTES = 4L * 1_024 * 1_024;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();
    private long retainedBytes;

    synchronized Lookup lookup(String id, String fingerprint) {
        return lookup(id, fingerprint, "");
    }

    synchronized Lookup lookup(String id, String fingerprint, String method) {
        boolean observation = switch (method) {
            case "runtime/attach", "runtime/list", "runtime/snapshot", "session/list", "session/search",
                    "session/input/list", "session/input/read", "session/transcript", "session/run/evidence",
                    "session/run/diff", "artifact/read", "approval/grant/list" -> true;
            default -> false;
        };
        boolean control = switch (method) {
            case "runtime/shutdown", "run/cancel", "approval/respond", "question/answer" -> true;
            default -> false;
        };
        Entry entry = entries.get(id);
        if (entry == null) {
            // Only completed, repeatable reads can be retired. Never drop an effect identity.
            int limit = MAX_REQUEST_IDENTITIES - (control || method.isEmpty() ? 0 : observation ? 128 : 256);
            if (entries.size() >= limit) {
                var iterator = entries.entrySet().iterator();
                while (iterator.hasNext() && entries.size() >= limit) {
                    var old = iterator.next().getValue();
                    if (old.observation() && old.complete()) {
                        if (old.response() != null) retainedBytes -= old.response().length;
                        iterator.remove();
                    }
                }
            }
            if (entries.size() >= limit) {
                throw new ProtocolJson.ProtocolFailure(-32004, AppProtocol.AppErrorReason.REQUEST_CAPACITY,
                        "Request identity capacity is exhausted", id);
            }
            // Reserve before either invocation lane can execute an external operation.
            entries.put(id, new Entry(fingerprint, null, observation, false));
            return new Lookup(null, false);
        }
        if (!entry.fingerprint().equals(fingerprint)) {
            throw new ProtocolJson.ProtocolFailure(-32600, AppProtocol.AppErrorReason.REQUEST_ID_REUSED,
                    "Request identity was already used for different content", id);
        }
        return new Lookup(entry.response(), entry.response() == null);
    }

    synchronized void remember(String id, String fingerprint, byte[] response) {
        Entry reserved = entries.get(id);
        if (reserved == null || !reserved.fingerprint().equals(fingerprint) || reserved.response() != null) {
            throw new IllegalStateException("A response must fill its original reserved request identity");
        }
        byte[] owned = response.clone();
        entries.put(id, new Entry(fingerprint, owned, reserved.observation(), true));
        retainedBytes += owned.length;
        if (retainedBytes > MAX_CACHED_RESPONSE_BYTES) {
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                Entry value = item.getValue();
                if (value.response() != null && !item.getKey().equals(id)) {
                    retainedBytes -= value.response().length;
                    item.setValue(new Entry(value.fingerprint(), null, value.observation(), true));
                    if (retainedBytes <= MAX_CACHED_RESPONSE_BYTES) {
                        break;
                    }
                }
            }
        }
    }

    record Lookup(byte[] response, boolean knownWithoutResponse) {
        Lookup {
            response = response == null ? null : response.clone();
        }

        @Override
        public byte[] response() {
            return response == null ? null : response.clone();
        }
    }

    private record Entry(String fingerprint, byte[] response, boolean observation, boolean complete) {
        private Entry {
            Objects.requireNonNull(fingerprint, "fingerprint");
            response = response == null ? null : response.clone();
        }

        @Override
        public byte[] response() {
            return response == null ? null : response.clone();
        }
    }
}
