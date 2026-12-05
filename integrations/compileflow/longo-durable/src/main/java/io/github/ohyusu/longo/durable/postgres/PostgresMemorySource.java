package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.step.ContextOperationEvidence;
import io.github.ohyusu.longo.protocol.decode.MemoryReader;
import io.github.ohyusu.longo.protocol.json.*;
import java.util.*;

/** Owned resolver output. Package-private: never accepted from a user or extension callback. */
record PostgresMemorySource(MemorySourceRef source, String materialRef, String schema,
        MemorySourceBinding.Origin origin, List<MemoryClaimVersion> inheritedClaims,
        List<ContextOperationEvidence> contextOperations, List<Material> retainedMaterials) {
    static final String SCHEMA = "cfa.memory-source-evidence/1";
    static final int MAX_BYTES = 4 * 1024 * 1024;
    record Material(String ref, String schema) {
        Material { ref = WireScalars.digest(ref, "materialRef"); schema = PostgresMemorySource.schema(schema); }
    }
    PostgresMemorySource {
        Objects.requireNonNull(source); materialRef = WireScalars.digest(materialRef, "sourceMaterial");
        schema = PostgresMemorySource.schema(schema); Objects.requireNonNull(origin);
        inheritedClaims = List.copyOf(inheritedClaims); contextOperations = List.copyOf(contextOperations);
        retainedMaterials = List.copyOf(retainedMaterials);
        if (inheritedClaims.size() > 128 || new HashSet<>(inheritedClaims).size() != inheritedClaims.size()
                || contextOperations.size() > 128
                || new HashSet<>(contextOperations.stream().map(ContextOperationEvidence::operation).toList()).size() != contextOperations.size()
                || retainedMaterials.isEmpty() || retainedMaterials.size() > 8192
                || new HashSet<>(retainedMaterials.stream().map(Material::ref).toList()).size() != retainedMaterials.size()
                || !retainedMaterials.contains(new Material(materialRef, schema))) throw invalid();
        if (source instanceof MemorySourceRef.SubmissionSource) {
            if (origin != MemorySourceBinding.Origin.USER_INPUT || !inheritedClaims.isEmpty() || !contextOperations.isEmpty()) throw invalid();
        } else {
            var output = (MemorySourceRef.OutputSource) source;
            if (!output.output().contentRef().equals(materialRef) || origin == MemorySourceBinding.Origin.USER_INPUT) throw invalid();
        }
    }
    MemorySourceBinding binding(long revision) { return new MemorySourceBinding(source, materialRef, revision, origin, inheritedClaims); }
    Map<String, Object> fields() {
        return Map.of("source", MemoryCodec.source(source), "materialRef", materialRef, "schema", schema,
                "origin", origin.name(), "inheritedClaims", inheritedClaims.stream().map(MemoryCodec::version).toList(),
                "contextOperations", contextOperations.stream().map(ContextOperationEvidence::fields).toList(),
                "retainedMaterials", retainedMaterials.stream().map(m -> Map.of("ref", m.ref(), "schema", m.schema())).toList());
    }
    static CanonicalMaterial encode(List<PostgresMemorySource> sources) {
        if (sources.size() > 8 || new HashSet<>(sources.stream().map(PostgresMemorySource::source).toList()).size() != sources.size()) throw invalid();
        return InternalMaterialCodec.encode(Map.of("schema", SCHEMA, "sources", sources.stream().map(PostgresMemorySource::fields).toList()), MAX_BYTES);
    }
    static List<PostgresMemorySource> decode(byte[] bytes) {
        var root = StrictJsonReader.read(bytes, MAX_BYTES).root(); exact(root, Set.of("schema", "sources"));
        if (!SCHEMA.equals(text(root, "schema"))) throw invalid();
        var result = array(root, "sources", 8).stream().map(v -> {
            var item = object(v); exact(item, Set.of("source", "materialRef", "schema", "origin", "inheritedClaims", "contextOperations", "retainedMaterials"));
            var operations = array(item, "contextOperations", 128).stream().map(x -> {
                var op = object(x); exact(op, Set.of("kind", "operation", "candidateMaterialRef", "sourceManifestRef", "contextRevision", "projectedMessageId", "projectedMessageDigest", "sourceMessageDigests"));
                var command = object(required(op, "operation")); exact(command, Set.of("scope", "commandId"));
                return new ContextOperationEvidence(ContextOperationEvidence.Kind.valueOf(text(op, "kind")),
                        CommandRef.of(text(command, "scope"), text(command, "commandId")), text(op, "candidateMaterialRef"),
                        text(op, "sourceManifestRef"), WireScalars.parseWideUInt(text(op, "contextRevision"), "contextRevision"),
                        MessageId.of(text(op, "projectedMessageId")), text(op, "projectedMessageDigest"),
                        array(op, "sourceMessageDigests", 65536).stream().map(PostgresMemorySource::text).toList());
            }).toList();
            var materials = array(item, "retainedMaterials", 8192).stream().map(x -> {
                var m = object(x); exact(m, Set.of("ref", "schema")); return new Material(text(m, "ref"), text(m, "schema"));
            }).toList();
            return new PostgresMemorySource(MemoryReader.source(object(required(item, "source"))), text(item, "materialRef"), text(item, "schema"),
                    MemorySourceBinding.Origin.valueOf(text(item, "origin")), array(item, "inheritedClaims", 128).stream().map(x -> MemoryReader.version(object(x))).toList(), operations, materials);
        }).toList();
        if (!Arrays.equals(bytes, encode(result).bytes())) throw invalid(); return result;
    }
    private static RawJsonValue required(RawJsonValue.ObjectValue p, String k) { var v = p.members().get(k); if (v == null) throw invalid(); return v; }
    private static RawJsonValue.ObjectValue object(RawJsonValue v) { if (v instanceof RawJsonValue.ObjectValue o) return o; throw invalid(); }
    private static void exact(RawJsonValue.ObjectValue v, Set<String> keys) { if (!v.members().keySet().equals(keys)) throw invalid(); }
    private static String text(RawJsonValue.ObjectValue v, String k) { return text(required(v, k)); }
    private static String text(RawJsonValue v) { if (v instanceof RawJsonValue.StringValue s) return s.value(); throw invalid(); }
    private static List<RawJsonValue> array(RawJsonValue.ObjectValue v, String k, int max) { if (required(v, k) instanceof RawJsonValue.ArrayValue a && a.elements().size() <= max) return a.elements(); throw invalid(); }
    private static String schema(String value) { if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}")) throw invalid(); return value; }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Original Memory source evidence mismatch"); }
}
