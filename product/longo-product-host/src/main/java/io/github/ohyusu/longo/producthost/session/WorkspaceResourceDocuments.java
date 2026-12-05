package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.ExactTextEncoding;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.statefile.RetainedStateJson;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Canonical resource owner and preparation plan encoding. No filesystem inspection or capability activation. */
final class WorkspaceResourceDocuments {
    private static final JsonMapper JSON = RetainedStateJson.mapper();
    private WorkspaceResourceDocuments() { }

    static byte[] plan(WorkspaceResourcePlan p) {
        Map<String, Object> value = ownerValue(p);
        value.put("formatVersion", 2);
        value.put("component", "catalog");
        value.put("snapshotScope", WorkspaceResourcePlan.SNAPSHOT_SCOPE);
        value.put("sourceCapabilityDigest", p.sourceCapabilityDigest());
        var policy = p.checkoutPolicySnapshot();
        value.put("checkoutPolicySnapshot", Map.of("fileMode", policy.fileMode(), "symlinks", policy.symlinks(),
                "autoCrlf", policy.autoCrlf().name(), "eol", policy.eol().name()));
        var b = p.materializationBudget();
        Map<String,Object> budget = new LinkedHashMap<>();
        budget.put("maxPeakBytesPerResource", b.maxPeakBytesPerResource());
        budget.put("maxReservedBytesPerStore", b.maxReservedBytesPerStore());
        budget.put("maxObjects", b.maxObjects());
        budget.put("maxInflatedObjectBytes", b.maxInflatedObjectBytes());
        budget.put("maxWorkerHeapBytes", b.maxWorkerHeapBytes());
        budget.put("maxTreeDepth", b.maxTreeDepth());
        budget.put("maxPaths", b.maxPaths());
        budget.put("attemptDeadlineMillis", b.attemptDeadlineMillis());
        budget.put("minFreeBytes", b.minFreeBytes());
        budget.put("minFreeRatio", b.minFreeRatio().toPlainString());
        budget.put("maxConcurrentMaterializations", b.maxConcurrentMaterializations());
        value.put("materializationBudget", budget);
        value.put("ownerRecordDigest", digest(owner(p)));
        value.put("createdAt", p.createdAt().toString());
        return encode(value, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
    }

    static byte[] owner(WorkspaceResourcePlan p) { return encode(ownerValue(p), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES); }

    private static Map<String, Object> ownerValue(WorkspaceResourcePlan p) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("formatVersion", 3);
        value.put("storeId", p.storeId().toString());
        value.put("layoutVersion", p.layoutVersion());
        value.put("component", "resources");
        value.put("workspaceKey", digest(p.sourceRepositoryRoot().resolve(p.sourceWorkspaceRelative()).normalize().toString().getBytes(StandardCharsets.UTF_8)));
        value.put("sessionId", text(p.ownerSessionId().value()));
        value.put("storageKey", p.ownerKey());
        value.put("ownerSessionId", text(p.ownerSessionId().value()));
        value.put("ownerKey", p.ownerKey());
        value.put("resourceOperationId", p.resourceOperationId().toString());
        value.put("resourceLayout", WorkspaceResourcePlan.LAYOUT);
        value.put("sourceRepositoryRoot", p.sourceRepositoryRoot().toString());
        value.put("sourceGitCommonDirectory", p.sourceGitCommonDirectory().toString());
        value.put("sourceWorkspaceRelative", p.sourceWorkspaceRelative());
        p.sourceBaseBranch().ifPresent(branch -> value.put("sourceBaseBranch", branch));
        value.put("sourceBaseCommit", p.sourceBaseCommit());
        value.put("sourceDirty", p.sourceDirty());
        value.put("targetRepositoryRoot", p.targetRepositoryRoot().toString());
        value.put("targetGitDirectory", p.targetGitDirectory().toString());
        value.put("executionWorkspace", p.executionWorkspace().toString());
        value.put("taskRef", p.taskRef());
        return value;
    }

    static WorkspaceResourcePlan readPlan(byte[] bytes) {
        JsonNode n = read(bytes, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        if (number(n, "formatVersion") != 2 || !string(n, "component").equals("catalog")
                || !string(n, "resourceLayout").equals(WorkspaceResourcePlan.LAYOUT)
                || !string(n, "snapshotScope").equals(WorkspaceResourcePlan.SNAPSHOT_SCOPE))
            throw invalid();
        JsonNode policy = object(n, "checkoutPolicySnapshot");
        JsonNode b = object(n, "materializationBudget");
        WorkspaceResourcePlan p = new WorkspaceResourcePlan(UUID.fromString(string(n, "storeId")),
                integer(n, "layoutVersion"), SessionId.of(exact(n.get("ownerSessionId"))), string(n, "ownerKey"),
                UUID.fromString(string(n, "resourceOperationId")), Path.of(string(n, "sourceRepositoryRoot")),
                Path.of(string(n, "sourceGitCommonDirectory")), string(n, "sourceWorkspaceRelative"),
                n.has("sourceBaseBranch") ? Optional.of(string(n, "sourceBaseBranch")) : Optional.empty(),
                string(n, "sourceBaseCommit"), bool(n, "sourceDirty"), string(n, "sourceCapabilityDigest"),
                new WorkspaceResourcePlan.CheckoutPolicy(bool(policy, "fileMode"), bool(policy, "symlinks"),
                        WorkspaceResourcePlan.AutoCrlf.valueOf(string(policy, "autoCrlf")),
                        WorkspaceResourcePlan.Eol.valueOf(string(policy, "eol"))),
                Path.of(string(n, "targetRepositoryRoot")), Path.of(string(n, "targetGitDirectory")),
                Path.of(string(n, "executionWorkspace")), string(n, "taskRef"),
                new WorkspaceResourcePlan.MaterializationBudget(number(b, "maxPeakBytesPerResource"),
                        number(b, "maxReservedBytesPerStore"), number(b, "maxObjects"),
                        number(b, "maxInflatedObjectBytes"), number(b, "maxWorkerHeapBytes"),
                        integer(b, "maxTreeDepth"), number(b, "maxPaths"), number(b, "attemptDeadlineMillis"),
                        number(b, "minFreeBytes"), new BigDecimal(string(b, "minFreeRatio")),
                        integer(b, "maxConcurrentMaterializations")), Instant.parse(string(n, "createdAt")));
        // Exact canonical comparison closes every envelope/nested field and rejects alternate spelling or unknown fields.
        if (!Arrays.equals(bytes, plan(p))) throw invalid();
        return p;
    }

    static byte[] encode(Object value, int bound) {
        byte[] bytes = JSON.writeValueAsBytes(value);
        if (bytes.length > bound) throw new IllegalArgumentException("Resource document exceeds its byte budget");
        return bytes;
    }

    static JsonNode read(byte[] bytes, int bound) {
        if (bytes == null || bytes.length == 0 || bytes.length > bound) throw invalid();
        JsonNode node = JSON.readTree(bytes);
        if (node == null || !node.isObject()) throw invalid();
        return node;
    }

    static Object text(String value) {
        return ExactTextEncoding.encodeMalformed(value, 4096, 10924)
                .<Object>map(data -> Map.of("encoding", "utf16be", "data", data)).orElse(value);
    }

    static String exact(JsonNode n) {
        if (n != null && n.isString()) return ExactTextEncoding.decodePlain(n.stringValue(), 4096);
        if (n == null || !n.isObject() || n.size() != 2) throw invalid();
        return ExactTextEncoding.decodeMalformed(string(n, "encoding"), string(n, "data"), 4096, 10924);
    }
    static String string(JsonNode n, String name) {
        JsonNode v = n.get(name);
        if (v == null || !v.isString()) throw invalid();
        return v.stringValue();
    }
    static long number(JsonNode n, String name) {
        JsonNode v = n.get(name);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong()) throw invalid();
        return v.longValue();
    }
    static int integer(JsonNode n, String name) {
        long v = number(n, name);
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) throw invalid();
        return (int) v;
    }
    static boolean bool(JsonNode n, String name) {
        JsonNode v = n.get(name);
        if (v == null || !v.isBoolean()) throw invalid();
        return v.booleanValue();
    }
    static JsonNode object(JsonNode n, String name) {
        JsonNode v = n.get(name);
        if (v == null || !v.isObject()) throw invalid();
        return v;
    }
    static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid resource document"); }
}
