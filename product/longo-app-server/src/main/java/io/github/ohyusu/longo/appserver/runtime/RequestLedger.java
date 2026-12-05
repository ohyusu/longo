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
        Entry entry = entries.get(id);
        if (entry == null) {
            if (entries.size() >= MAX_REQUEST_IDENTITIES) {
                throw new ProtocolJson.ProtocolFailure(-32004, AppProtocol.AppErrorReason.REQUEST_CAPACITY,
                        "Request identity capacity is exhausted", id);
            }
            // Reserve before either invocation lane can execute an external operation.
            entries.put(id, new Entry(fingerprint, null));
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
        entries.put(id, new Entry(fingerprint, owned));
        retainedBytes += owned.length;
        if (retainedBytes > MAX_CACHED_RESPONSE_BYTES) {
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                Entry value = item.getValue();
                if (value.response() != null && !item.getKey().equals(id)) {
                    retainedBytes -= value.response().length;
                    item.setValue(new Entry(value.fingerprint(), null));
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

    private record Entry(String fingerprint, byte[] response) {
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
