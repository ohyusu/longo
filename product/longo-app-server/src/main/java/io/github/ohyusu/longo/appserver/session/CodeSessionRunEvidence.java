package io.github.ohyusu.longo.appserver.session;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.LinkedHashMap;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Restart-safe, Product-Host-owned terminal facts for one Session run.
 */
public record CodeSessionRunEvidence(SessionId sessionId, long sessionVersion, RunId runId, Instant occurredAt,
        TerminalType terminalType, Map<String, Object> data, List<CodeWorkspaceDiffEntry> diffEntries) {
    /**
     * Closed Runtime terminal frame class; Product delivery status remains in {@link #data()}.
     */
    public enum TerminalType {
        /**
         * The Runtime reached its normal completed boundary. Product delivery
         * may still require verification and is carried separately in data.
         */
        COMPLETED,
        /**
         * The Runtime was cancelled, failed, or ended with an unresolved outcome.
         */
        FAILED
    }

    /**
     * Validates causal identity, bounded wire facts, and exact Diff agreement.
     */
    public CodeSessionRunEvidence {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if (sessionVersion < 1 || sessionVersion > 9_007_199_254_740_991L) {
            throw new IllegalArgumentException("sessionVersion must be a positive safe integer");
        }
        runId = Objects.requireNonNull(runId, "runId");
        occurredAt = Objects.requireNonNull(occurredAt, "occurredAt");
        terminalType = Objects.requireNonNull(terminalType, "terminalType");
        data = normalizeObject(AppProtocol.boundedJsonObject(data, "runEvidenceData"));
        diffEntries = Objects
            .requireNonNull(diffEntries, "diffEntries")
            .stream()
            .sorted(Comparator.comparing(CodeWorkspaceDiffEntry::path))
            .toList();
        if (diffEntries.size() > 4_096) {
            throw new IllegalArgumentException("diffEntries must contain at most 4096 paths");
        }
        Set<String> paths = new HashSet<>();
        for (CodeWorkspaceDiffEntry entry : diffEntries) {
            Objects.requireNonNull(entry, "diffEntries item");
            if (!paths.add(entry.path())) {
                throw new IllegalArgumentException("diffEntries must have unique paths");
            }
        }
        Object count = data.get("changeCount");
        Object truncated = data.get("changeEvidenceTruncated");
        if (exactLong(count, "changeCount") != diffEntries.size() || !(truncated instanceof Boolean)) {
            throw new IllegalArgumentException("run evidence Diff facts disagree with terminal data");
        }
    }

    @Override
    public String toString() {
        return "CodeSessionRunEvidence[sessionId=" + sessionId + ", sessionVersion=" + sessionVersion + ", runId="
                + runId + ", terminalType=" + terminalType + ", dataEntries=" + data.size() + ", diffEntries="
                + diffEntries.size() + ']';
    }

    private static Map<String, Object> normalizeObject(Map<String, Object> source) {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(key, normalizeValue(value)));
        return Map.copyOf(result);
    }

    private static Object normalizeValue(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> result.put((String) key, normalizeValue(item)));
            return Map.copyOf(result);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(CodeSessionRunEvidence::normalizeValue).toList();
        }
        return value;
    }

    private static long exactLong(Object value, String name) {
        if (!(value instanceof Number number) || number instanceof Float || number instanceof Double
                || number instanceof BigDecimal) {
            throw new IllegalArgumentException(name + " must be an exact integer");
        }
        try {
            return new BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException(name + " is outside the 64-bit integer range", invalid);
        }
    }
}
