package io.github.ohyusu.longo.service.operations;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.DurableAgentRecovery;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.timeline.ProcessTimelineCursor;
import com.alibaba.compileflow.durable.api.timeline.ProcessTimelinePage;
import com.alibaba.compileflow.durable.api.timeline.ProcessTimelineQuery;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.work.ActiveTimer;
import com.alibaba.compileflow.durable.api.work.ActiveWait;
import com.alibaba.compileflow.durable.api.work.ActiveWork;
import com.alibaba.compileflow.durable.api.work.ActiveWorkCursor;
import com.alibaba.compileflow.durable.api.work.ActiveWorkPage;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Closed operations wire: explicit projections, decimal-string counters and no authority payloads. */
final class DurableOperationsWire {
    static final int REQUEST_BYTES = 16_384;
    static final int RESPONSE_BYTES = 4 * 1024 * 1024;

    private DurableOperationsWire() { }

    static DurableAgentOperations.ReconcileCommand reconcile(RunId run, String effect,
            RawJsonValue.ObjectValue body) {
        requireFields(body, Set.of("expectedReviewRevision", "reason", "auditContextId"),
                Set.of("expectedReviewRevision", "reason"));
        return new DurableAgentOperations.ReconcileCommand(run, effect,
                decimal(body, "expectedReviewRevision", 0, Long.MAX_VALUE),
                reason(body), optionalText(body, "auditContextId", 128));
    }

    static ActiveWorkQuery work(ProcessRunId run, RawJsonValue.ObjectValue body) {
        pageFields(body);
        String cursor = optionalText(body, "cursor", 512);
        return new ActiveWorkQuery(run, cursor == null ? null : new ActiveWorkCursor(cursor), limit(body));
    }

    static ProcessTimelineQuery timeline(ProcessRunId run, RawJsonValue.ObjectValue body) {
        pageFields(body);
        String cursor = optionalText(body, "cursor", 1024);
        return new ProcessTimelineQuery(run, cursor == null ? null : new ProcessTimelineCursor(cursor), limit(body));
    }

    private static void pageFields(RawJsonValue.ObjectValue body) {
        requireFields(body, Set.of("cursor", "limit"), Set.of());
    }

    private static int limit(RawJsonValue.ObjectValue body) {
        return body.members().containsKey("limit") ? (int) decimal(body, "limit", 1, 200) : 50;
    }

    private static void requireFields(RawJsonValue.ObjectValue body, Set<String> allowed, Set<String> required) {
        if (!allowed.containsAll(body.members().keySet()) || !body.members().keySet().containsAll(required)) {
            throw invalid();
        }
    }

    private static String reason(RawJsonValue.ObjectValue body) {
        if (!(body.members().get("reason") instanceof RawJsonValue.StringValue value)) throw invalid();
        // The native command validates bounded Unicode human text without normalizing the operator reason.
        return value.value();
    }

    private static String optionalText(RawJsonValue.ObjectValue body, String name, int bound) {
        return body.members().containsKey(name) ? text(body, name, bound) : null;
    }

    private static String text(RawJsonValue.ObjectValue body, String name, int bound) {
        if (!(body.members().get(name) instanceof RawJsonValue.StringValue value)) throw invalid();
        String result = value.value();
        if (result.isBlank() || result.length() > bound || result.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw invalid();
        }
        return result;
    }

    private static long decimal(RawJsonValue.ObjectValue body, String name, long min, long max) {
        String token = text(body, name, 19);
        if (!token.matches("0|[1-9][0-9]{0,18}")) throw invalid();
        try {
            long result = Long.parseLong(token);
            if (result < min || result > max) throw invalid();
            return result;
        } catch (NumberFormatException invalid) { throw invalid(); }
    }

    static Map<String, Object> run(ProcessRun value) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("runId", value.runId().value());
        fields.put("status", value.status().name());
        fields.put("control", value.control().state().name());
        fields.put("hasUnsettledWork", !value.activeWork().isEmpty());
        fields.put("createdAt", value.createdAt().toString());
        fields.put("updatedAt", value.updatedAt().toString());
        put(fields, "completedAt", value.completedAt());
        put(fields, "errorCode", value.errorCode());
        if (value.termination() != null) fields.put("termination", value.termination().kind().name());
        return fields;
    }

    static Map<String, Object> work(ActiveWorkPage page) {
        Map<String, Object> fields = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (ActiveWork value : page.items()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("elementId", value.elementId());
            item.put("occurrenceSequence", Long.toString(value.occurrenceSequence()));
            if (value instanceof ActiveEffect effect) {
                item.put("kind", "EFFECT");
                item.put("effectId", effect.effectId());
                item.put("effectRef", effectRef(effect.effectId()));
                item.put("status", effect.status().name());
                item.put("reviewRequired", effect.reviewRequired());
                item.put("reviewRevision", Long.toString(effect.reviewRevision()));
                item.put("dispatchAttempts", Integer.toString(effect.dispatchAttempts()));
                item.put("reconcileAttempts", Integer.toString(effect.reconcileAttempts()));
                put(item, "unknownSince", effect.unknownSince());
                put(item, "reviewRequiredAt", effect.reviewRequiredAt());
                put(item, "reviewReason", effect.reviewReason());
                put(item, "nextAttemptAt", effect.nextAttemptAt());
                put(item, "readinessCode", effect.readinessCode());
            } else if (value instanceof ActiveWait wait) {
                item.put("kind", "WAIT");
                put(item, "event", wait.event());
                put(item, "dueAt", wait.dueAt());
            } else if (value instanceof ActiveTimer timer) {
                item.put("kind", "TIMER");
                put(item, "dueAt", timer.dueAt());
            } else throw new IllegalStateException("Unsupported active-work projection");
            items.add(item);
        }
        fields.put("items", items);
        if (page.nextCursor() != null) fields.put("nextCursor", page.nextCursor().value());
        return fields;
    }

    static Map<String, Object> timeline(ProcessTimelinePage page) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("runId", page.runId().value());
        fields.put("snapshotSequence", Long.toString(page.snapshotSequence()));
        fields.put("items", page.items().stream().map(event -> Map.of(
                "sequence", Long.toString(event.sequence()), "code", event.code().value(),
                "recordedAt", event.recordedAt().toString())).toList());
        if (page.nextCursor() != null) fields.put("nextCursor", page.nextCursor().value());
        return fields;
    }

    static Map<String, Object> inspection(DurableAgentRecovery.ToolInspection value) {
        var invocation = value.invocation();
        return Map.of("bindingDigest", value.bindingDigest(), "runId", invocation.runId().value(),
                "turnId", invocation.turnId().value(), "callId", invocation.callId().value(),
                "toolName", invocation.toolName(), "input", invocation.input().raw());
    }

    static Map<String, Object> reconciliation(DurableAgentOperations.Reconciliation value) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("run", run(value.run()));
        fields.put("proofKind", value.proofKind().name());
        fields.put("resultSubmitted", value.resultSubmitted());
        value.toolOutcome().ifPresent(outcome -> fields.put("toolOutcome", outcome.name()));
        return fields;
    }

    static byte[] bytes(Map<String, ?> fields) {
        return InternalMaterialCodec.encode(fields, RESPONSE_BYTES).bytes();
    }

    static String effectRef(String effectId) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(effectId.getBytes(StandardCharsets.UTF_8));
    }

    static String effectId(String ref) {
        if (ref.length() > 512 || !ref.matches("[A-Za-z0-9_-]+")) throw invalid();
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(ref);
            String result = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (result.isBlank() || result.length() > 96 || !effectRef(result).equals(ref)) throw invalid();
            return result;
        } catch (java.nio.charset.CharacterCodingException | IllegalArgumentException failure) { throw invalid(); }
    }

    private static void put(Map<String, Object> fields, String key, Object value) {
        if (value != null) fields.put(key, value.toString());
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid operations request"); }
}
