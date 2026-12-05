package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.harness.step.ContextOperationEvidence;
import io.github.ohyusu.longo.harness.step.MessageSourceLineage;
import io.github.ohyusu.longo.harness.step.OmittedSourceMessage;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import io.github.ohyusu.longo.protocol.decode.MemoryReader;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Full portable source facts; canonical digest fields alone omit historical owner flags. */
final class DurableStepSources {
    private static final String SCHEMA = "cfa.durable-step-sources/1";
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private DurableStepSources() {}

    static Map<String, Object> encode(StepSourceEvidence value) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("schema", SCHEMA);
        fields.put("claims", value.claims().stream().map(MemoryCodec::version).toList());
        fields.put("sources", value.sources().stream().map(MemoryCodec::binding).toList());
        fields.put("history", value.history().stream().map(v -> Map.of("messageId", v.messageId().value(),
                "messageDigest", v.messageDigest(), "materialRef", v.materialRef(),
                "claims", v.claims().stream().map(MemoryCodec::version).toList(),
                "current", v.current(), "safeToOmit", v.safeToOmit())).toList());
        fields.put("omitted", value.omitted().stream().map(v -> Map.of("messageId", v.messageId().value(),
                "messageDigest", v.messageDigest(), "materialRef", v.materialRef(), "reasonCode", v.reasonCode())).toList());
        fields.put("operations", value.operations().stream().map(ContextOperationEvidence::fields).toList());
        // Keep the same aggregate byte bound on write and read, before retaining a frame.
        InternalMaterialCodec.encode(fields, MAX_BYTES);
        return Map.copyOf(fields);
    }

    static StepSourceEvidence decode(Object value) {
        Map<String, Object> fields = AgentObservationCodec.map(value, "sourceEvidence");
        var root = StrictJsonReader.read(InternalMaterialCodec.encode(fields, MAX_BYTES).bytes(), MAX_BYTES).root();
        exact(root, Set.of("schema", "claims", "sources", "history", "omitted", "operations"));
        if (!SCHEMA.equals(text(root, "schema"))) throw invalid();
        var claims = array(root, "claims", 128).stream().map(v -> MemoryReader.version(object(v))).toList();
        var sources = array(root, "sources", 256).stream().map(v -> MemoryReader.binding(object(v))).toList();
        var history = array(root, "history", 65536).stream().map(v -> {
            var item = object(v);
            exact(item, Set.of("messageId", "messageDigest", "materialRef", "claims", "current", "safeToOmit"));
            return new MessageSourceLineage(MessageId.of(text(item, "messageId")), text(item, "messageDigest"),
                    text(item, "materialRef"), array(item, "claims", 128).stream()
                            .map(c -> MemoryReader.version(object(c))).toList(),
                    bool(item, "current"), bool(item, "safeToOmit"));
        }).toList();
        var omitted = array(root, "omitted", 65536).stream().map(v -> {
            var item = object(v);
            exact(item, Set.of("messageId", "messageDigest", "materialRef", "reasonCode"));
            return new OmittedSourceMessage(MessageId.of(text(item, "messageId")), text(item, "messageDigest"),
                    text(item, "materialRef"), text(item, "reasonCode"));
        }).toList();
        var operations = array(root, "operations", 16).stream().map(v -> {
            var item = object(v);
            exact(item, Set.of("kind", "operation", "candidateMaterialRef", "sourceManifestRef", "contextRevision",
                    "projectedMessageId", "projectedMessageDigest", "sourceMessageDigests"));
            var operation = object(required(item, "operation"));
            exact(operation, Set.of("scope", "commandId"));
            return new ContextOperationEvidence(ContextOperationEvidence.Kind.valueOf(text(item, "kind")),
                    CommandRef.of(text(operation, "scope"), text(operation, "commandId")),
                    text(item, "candidateMaterialRef"), text(item, "sourceManifestRef"),
                    WireScalars.parseWideUInt(text(item, "contextRevision"), "contextRevision"),
                    MessageId.of(text(item, "projectedMessageId")), text(item, "projectedMessageDigest"),
                    array(item, "sourceMessageDigests", 65536).stream().map(DurableStepSources::text).toList());
        }).toList();
        return new StepSourceEvidence(claims, sources, history, omitted, operations);
    }

    private static RawJsonValue required(RawJsonValue.ObjectValue parent, String key) {
        var value = parent.members().get(key);
        if (value == null) throw invalid();
        return value;
    }
    private static RawJsonValue.ObjectValue object(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.ObjectValue object)) throw invalid();
        return object;
    }
    private static void exact(RawJsonValue.ObjectValue value, Set<String> fields) {
        if (!value.members().keySet().equals(fields)) throw invalid();
    }
    private static List<RawJsonValue> array(RawJsonValue.ObjectValue value, String name, int maximum) {
        if (!(required(value, name) instanceof RawJsonValue.ArrayValue array) || array.elements().size() > maximum)
            throw invalid();
        return array.elements();
    }
    private static String text(RawJsonValue.ObjectValue value, String name) { return text(required(value, name)); }
    private static String text(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.StringValue text)) throw invalid();
        return text.value();
    }
    private static boolean bool(RawJsonValue.ObjectValue value, String name) {
        if (!(required(value, name) instanceof RawJsonValue.BooleanValue flag)) throw invalid();
        return flag.value();
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid portable Step sources"); }
}
