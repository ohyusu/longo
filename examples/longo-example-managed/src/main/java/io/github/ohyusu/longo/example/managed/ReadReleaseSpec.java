package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.CredentialRef;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.*;

/**
 * Fixed reference application: all published documents are governed by current Session-owner READ.
 */
public record ReadReleaseSpec(String definitionVersion, String instructions, ScopeContext source, ManagedModelSpec model,
        Map<String, Document> documents, long modelResponseWindowMillis, long toolTimeoutMillis) {
    public static final String SCHEMA = "cfa.example.read-release-spec/v1";
    public static final int MAX_BYTES = 524_288;

    public record Document(String title, String text) {
        public Document {
            title = ReadReleaseSpec.text(title, 256);
            text = ReadReleaseSpec.text(text, 16_384);
        }

        @Override
        public String toString() {
            return "Document[redacted]";
        }
    }

    public ReadReleaseSpec {
        definitionVersion = WireScalars.opaqueRef(definitionVersion, "definitionVersion");
        instructions = text(instructions, 32_768);
        Objects.requireNonNull(source);
        Objects.requireNonNull(model);
        Map<String, Document> exact = new TreeMap<>();
        Objects
            .requireNonNull(documents)
            .forEach((id, document) -> {
                WireScalars.opaqueRef(id, "documentId");
                if (id.length() > 128 || !id.matches("[A-Za-z0-9._~-]+") || id.equals(".") || id.equals("..")) {
                    throw invalid();
                }
                exact.put(id, Objects.requireNonNull(document));
            });
        if (exact.isEmpty() || exact.size() > 64) {
            throw invalid();
        }
        documents = Collections.unmodifiableMap(exact);
        if (modelResponseWindowMillis < 1 || modelResponseWindowMillis > 600_000 || toolTimeoutMillis < 1
                || toolTimeoutMillis > 300_000) {
            throw invalid();
        }
    }

    public byte[] bytes() {
        Map<String, Object> docs = new TreeMap<>();
        documents.forEach((id, value) -> docs.put(id, Map.of("title", value.title(), "text", value.text())));
        return InternalMaterialCodec
            .encode(Map.of("schema", SCHEMA, "definitionVersion", definitionVersion, "instructions", instructions,
                            "source", ReleaseSpecJson.scope(source), "model",
                            Map.of("endpointUri", model.endpointUri(), "modelId", model.modelId(), "endpointAuthorityId",
                                    model.endpointAuthorityId(), "accountId", model.accountId(), "credential",
                                    ReleaseSpecJson.credential(model.credential())), "documents", docs,
                            "modelResponseWindowMillis", Long.toString(modelResponseWindowMillis), "toolTimeoutMillis",
                            Long.toString(toolTimeoutMillis)), MAX_BYTES)
            .bytes();
    }

    public static ReadReleaseSpec read(byte[] bytes) {
        var fields = ReleaseSpecJson.object(StrictJsonReader.read(bytes, MAX_BYTES).root(),
                Set.of("schema", "definitionVersion", "instructions", "source", "model", "documents",
                        "modelResponseWindowMillis", "toolTimeoutMillis"));
        if (!SCHEMA.equals(string(fields, "schema"))) {
            throw invalid();
        }
        var source = ReleaseSpecJson.object(fields.get("source"), Set.of("authorityId", "tenantId", "applicationId"));
        var model = ReleaseSpecJson.object(fields.get("model"),
                Set.of("endpointUri", "modelId", "endpointAuthorityId", "accountId", "credential"));
        var credential = ReleaseSpecJson.object(model.get("credential"), Set.of("authorityId", "logicalId"));
        if (!(fields.get("documents") instanceof RawJsonValue.ObjectValue docs)) {
            throw invalid();
        }
        Map<String, Document> documents = new TreeMap<>();
        docs.members().forEach((id, value) -> {
            var doc = ReleaseSpecJson.object(value, Set.of("title", "text"));
            documents.put(id, new Document(string(doc, "title"), string(doc, "text")));
        });
        ReadReleaseSpec result = new ReadReleaseSpec(string(fields, "definitionVersion"), string(fields, "instructions"),
                new ScopeContext(string(source, "authorityId"), string(source, "tenantId"),
                        string(source, "applicationId")),
                new ManagedModelSpec(string(model, "endpointUri"), string(model, "modelId"),
                        string(model, "endpointAuthorityId"), string(model, "accountId"),
                        new CredentialRef(string(credential, "authorityId"), string(credential, "logicalId"))),
                documents,
                WireScalars.parsePositiveCount(string(fields, "modelResponseWindowMillis"), "modelResponseWindowMillis"),
                WireScalars.parsePositiveCount(string(fields, "toolTimeoutMillis"), "toolTimeoutMillis"));
        if (!Arrays.equals(bytes, result.bytes())) {
            throw invalid();
        }
        return result;
    }

    private static String string(Map<String, RawJsonValue> value, String name) {
        return ReleaseSpecJson.string(value, name);
    }

    private static String text(String value, int maximum) {
        Objects.requireNonNull(value);
        if (value.isBlank() || value.length() > maximum || value.indexOf('\0') >= 0) {
            throw invalid();
        }
        return value;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid READ Release specification");
    }

    @Override
    public String toString() {
        return "ReadReleaseSpec[redacted]";
    }
}
