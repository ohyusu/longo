package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.EffectEvidence;
import io.github.ohyusu.longo.api.session.EffectObservation;
import io.github.ohyusu.longo.api.session.OperationRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Set;

/**
 * Closed public view reader; source digests do not authorize source retrieval.
 */
final class EffectEvidenceReaderV1 {
    private EffectEvidenceReaderV1() {
    }

    static EffectEvidence read(RawJsonValue.ObjectValue root) {
        try {
            JsonFields.exact(root,
                    Set.of("schema", "operationRef", "effectKind", "effectKnowledge", "dispatchKnowledge", "basis",
                            "sourceRefs", "observedAt"), Set.of());
            var operation = JsonFields.object(JsonFields.required(root, "operationRef"));
            JsonFields.exact(operation, Set.of("scope", "operationId"), Set.of());
            var sources = JsonFields.array(JsonFields.required(root, "sourceRefs"));
            return EffectEvidence.of(OperationRef.of(opaque(operation, "scope"), opaque(operation, "operationId")),
                    EffectObservation.EffectKind.valueOf(text(root, "effectKind")),
                    EffectObservation.EffectKnowledge.valueOf(text(root, "effectKnowledge")),
                    EffectObservation.DispatchKnowledge.valueOf(text(root, "dispatchKnowledge")),
                    EffectEvidence.Basis.valueOf(text(root, "basis")),
                    sources.elements().stream().map(JsonFields::string).toList(),
                    JsonFields.microInstant(JsonFields.required(root, "observedAt")));
        } catch (IllegalArgumentException invalid) {
            throw JsonFields.invalid();
        }
    }

    private static String text(RawJsonValue.ObjectValue root, String field) {
        return JsonFields.string(JsonFields.required(root, field));
    }

    private static String opaque(RawJsonValue.ObjectValue root, String field) {
        return JsonFields.scalar(JsonFields.required(root, field), value -> WireScalars.opaqueRef(value, field));
    }
}
