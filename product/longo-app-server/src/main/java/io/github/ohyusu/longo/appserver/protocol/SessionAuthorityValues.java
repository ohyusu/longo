package io.github.ohyusu.longo.appserver.protocol;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/** Transport snapshots only. Command-specific semantics remain in the selected original S1 reader. */
final class SessionAuthorityValues {
    private SessionAuthorityValues() {}
    static void scope(String scope) { WireScalars.opaqueRef(scope, "scope"); }
    static void key(String key) { CommandKey.of(key); }
    static void session(String scope, String id) { SessionRef.of(scope, id); }
    static void turn(String scope, String session, String turn) { TurnRef.of(SessionRef.of(scope, session), turn); }
    static void interaction(String scope, String session, String turn, String interaction) {
        InteractionRef.of(TurnRef.of(SessionRef.of(scope, session), turn), interaction);
    }
    static void version(String version) {
        if (!"cfa.command-intent/1".equals(version)) throw new IllegalArgumentException("Unsupported original intent version");
    }
    static Map<String, Object> object(Map<String, Object> value) {
        Objects.requireNonNull(value);
        int[] budget = {0};
        @SuppressWarnings("unchecked") var copy = (Map<String, Object>) copy(value, 0, budget);
        return copy;
    }
    private static Object copy(Object value, int depth, int[] budget) {
        if (depth > 32 || ++budget[0] > 100_000) throw new IllegalArgumentException("Session declaration exceeds frame structure bound");
        if (value == null || value instanceof Boolean || value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger
                || value instanceof java.math.BigDecimal) return value;
        if (value instanceof Double d && Double.isFinite(d) || value instanceof Float f && Float.isFinite(f)) return value;
        if (value instanceof String s) {
            if (s.length() > AppProtocolLimits.MAX_FRAME_BYTES) throw new IllegalArgumentException("Session text exceeds frame bound");
            return s;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (var e : map.entrySet()) {
                if (!(e.getKey() instanceof String key) || key.length() > 256) throw new IllegalArgumentException("Session JSON key");
                result.put(key, copy(e.getValue(), depth + 1, budget));
            }
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            for (Object item : list) result.add(copy(item, depth + 1, budget));
            return Collections.unmodifiableList(result);
        }
        throw new IllegalArgumentException("Non-JSON Session declaration");
    }
}
