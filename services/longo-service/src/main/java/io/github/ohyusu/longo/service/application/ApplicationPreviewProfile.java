package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * A declared preview input, never a production profile qualification or a RuntimeCompatibility approval.
 */
final class ApplicationPreviewProfile {
    private ApplicationPreviewProfile() {
    }

    @SuppressWarnings("unchecked")
    static EffectiveProfile create(String executionScope) throws Exception {
        Map<String, Object> value;
        try (var input =
                ApplicationPreviewProfile.class
            .getResourceAsStream("/managed-read/read-profile.value.json")) {
            if (input == null) {
                throw new IllegalStateException("Missing preview profile template");
            }
            value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
        }
        var declaration = InternalMaterialCodec.encode(Map.of("schema", "cfa.managed-read-preview-input/v1", "mode",
                        "PREVIEW", "productionQualification", "NOT_EVALUATED", "executionScope", executionScope,
                        "application", "bounded-read", "template", InternalMaterialCodec.encode(value, 65536).digest()),
                65536);
        Map<String, Object> execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", executionScope);
        execution.put("qualificationRef", declaration.digest());
        var canonical = InternalMaterialCodec.encode(value, 65536);
        return ProfileReaderV1.readEffective(InternalMaterialCodec
                    .encode(Map.of("value", value, "digest", canonical.digest()), 65536)
                    .bytes(), 65536);
    }
}
