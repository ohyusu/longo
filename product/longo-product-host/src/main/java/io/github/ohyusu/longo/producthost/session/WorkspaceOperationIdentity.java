package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** A participant in the existing W authority, identified by the original native dispatch, never a scheduler. */
record WorkspaceOperationIdentity(SessionRef session, UUID storeId, UUID resourceOperationId,
        String planDigest, String executionDomainRef, String transactionDomainRef, String runId, String effectId,
        String preparedRef, Path catalog, Path artifactDirectory, List<Path> requiredWorkspaces) {
    static final String SCHEMA = "cfa.workspace-native-operation/1";
    private static final int MAX_BYTES = 32768;

    WorkspaceOperationIdentity {
        Objects.requireNonNull(session); Objects.requireNonNull(storeId); Objects.requireNonNull(resourceOperationId);
        planDigest = WireScalars.digest(planDigest, "planDigest");
        executionDomainRef = WireScalars.digest(executionDomainRef, "executionDomainRef");
        transactionDomainRef = WireScalars.opaqueRef(transactionDomainRef, "transactionDomainRef");
        runId = WireScalars.opaqueRef(runId, "runId"); effectId = WireScalars.opaqueRef(effectId, "effectId");
        preparedRef = WireScalars.digest(preparedRef, "preparedRef");
        catalog = WorkspaceResourcePlan.absolute(catalog);
        artifactDirectory = WorkspaceResourcePlan.absolute(artifactDirectory);
        requiredWorkspaces = requiredWorkspaces.stream().map(WorkspaceResourcePlan::absolute).distinct()
                .sorted(Comparator.comparing(Path::toString)).toList();
        if (requiredWorkspaces.isEmpty() || requiredWorkspaces.size() > 3) throw invalid();
    }

    static String occurrenceDigest(String domain, String run, String effect) {
        return "sha256:" + WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.encode(
                Map.of("transactionDomainRef", domain, "runId", run, "effectId", effect), MAX_BYTES));
    }

    String occurrenceDigest() { return occurrenceDigest(transactionDomainRef, runId, effectId); }
    UUID occurrence() { return UUID.nameUUIDFromBytes(occurrenceDigest().getBytes(StandardCharsets.US_ASCII)); }

    ProductWorkspaceOccupancy.Admission admission(Path path) {
        if (!requiredWorkspaces.contains(path)) throw invalid();
        return new ProductWorkspaceOccupancy.Admission(occurrence(), path, catalog, artifactDirectory, SCHEMA,
                new String(bytes(), StandardCharsets.UTF_8));
    }

    byte[] bytes() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("schema", SCHEMA); fields.put("scope", session.scope()); fields.put("sessionId", session.sessionId());
        fields.put("storeId", storeId.toString()); fields.put("resourceOperationId", resourceOperationId.toString());
        fields.put("planDigest", planDigest); fields.put("executionDomainRef", executionDomainRef);
        fields.put("transactionDomainRef", transactionDomainRef); fields.put("runId", runId); fields.put("effectId", effectId);
        fields.put("preparedRef", preparedRef); fields.put("catalog", catalog.toString());
        fields.put("artifactDirectory", artifactDirectory.toString());
        fields.put("requiredWorkspaces", requiredWorkspaces.stream().map(Path::toString).toList());
        return WorkspaceResourceDocuments.encode(fields, MAX_BYTES);
    }

    static WorkspaceOperationIdentity from(ProductWorkspaceOccupancy.Admission admission) {
        if (!SCHEMA.equals(admission.storageGeneration())) throw invalid();
        byte[] bytes = admission.document().getBytes(StandardCharsets.UTF_8);
        var n = WorkspaceResourceDocuments.read(bytes, MAX_BYTES);
        if (!SCHEMA.equals(WorkspaceResourceDocuments.string(n, "schema"))) throw invalid();
        var values = n.get("requiredWorkspaces");
        if (values == null || !values.isArray() || values.isEmpty() || values.size() > 3) throw invalid();
        var paths = new ArrayList<Path>();
        for (var value : values) { if (!value.isString()) throw invalid(); paths.add(Path.of(value.stringValue())); }
        var result = new WorkspaceOperationIdentity(SessionRef.of(text(n, "scope"), text(n, "sessionId")),
                UUID.fromString(text(n, "storeId")), UUID.fromString(text(n, "resourceOperationId")),
                text(n, "planDigest"), text(n, "executionDomainRef"), text(n, "transactionDomainRef"),
                text(n, "runId"), text(n, "effectId"), text(n, "preparedRef"), Path.of(text(n, "catalog")),
                Path.of(text(n, "artifactDirectory")), paths);
        if (!Arrays.equals(bytes, result.bytes()) || !result.admission(admission.workspace()).equals(admission)) throw invalid();
        return result;
    }

    private static String text(tools.jackson.databind.JsonNode n, String key) { return WorkspaceResourceDocuments.string(n, key); }
    private static IllegalStateException invalid() { return new IllegalStateException("workspace.original-operation-mismatch"); }
    @Override public String toString() { return "WorkspaceOperationIdentity[redacted]"; }
}
