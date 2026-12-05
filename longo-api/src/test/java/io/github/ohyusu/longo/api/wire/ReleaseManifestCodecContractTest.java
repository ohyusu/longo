package io.github.ohyusu.longo.api.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReleaseManifestCodecContractTest {
    @Test
    void usesTheSharedCanonicalPrimitiveEncodingWithoutChangingArrayOrder() {
        Map<String, Object> declaration = new LinkedHashMap<>();
        declaration.put("schema", "compileflow-agent.release/v1");
        declaration.put("z", "中文\u0000/😀");
        declaration.put("a", List.of("second", "first", false));
        String expected =
                "{\"a\":[\"second\",\"first\",false]," + "\"schema\":\"compileflow-agent.release/v1\","
                + "\"z\":\"中文\\u0000/😀\"}";
        assertThat(new String(ReleaseManifestCodec.encode(declaration).bytes(), StandardCharsets.UTF_8)).isEqualTo(
                expected);
    }

    @Test
    void rejectsUnsupportedPrimitiveAndCyclicDeclarationsUnderFiniteBounds() {
        assertThatThrownBy(() -> ReleaseManifestCodec.encode(Map.of("schema", "compileflow-agent.release/v1", "n", 1)))
            .isInstanceOf(IllegalArgumentException.class);
        Map<String, Object> cyclic = new LinkedHashMap<>();
        cyclic.put("schema", "compileflow-agent.release/v1");
        cyclic.put("cycle", cyclic);
        assertThatThrownBy(() -> ReleaseManifestCodec.encode(cyclic)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test
    void permitsOnlyTheCurrentSchemaAndRejectsAlternateVersionTags() {
        String expected = "{\"a\":[\"second\",\"first\"],\"schema\":\"compileflow-agent.release/v1\"}";
        Map<String, Object> current = Map.of("schema", "compileflow-agent.release/v1",
                "a", List.of("second", "first"));
        assertThat(new String(ReleaseManifestCodec.encode(current).bytes(), StandardCharsets.UTF_8))
            .isEqualTo(expected);
        for (String schema : List.of("compileflow-agent.release/v2", "compileflow-agent.release/v3",
                "compileflow-agent.release/v4")) {
            var unsupported = new LinkedHashMap<>(current);
            unsupported.put("schema", schema);
            assertThatThrownBy(() -> ReleaseManifestCodec.encode(unsupported))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
