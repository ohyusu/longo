package io.github.ohyusu.longo.durable.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class EvidenceDocumentsExactTextTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("exactTexts")
    void publicResponseTextSurvivesEvidenceRoundTrip(String label, String text) {
        var store = new TestEvidenceStore();
        var documents = new EvidenceDocuments(store);
        ModelResponse response = response(text);

        String digest = documents.save(AgentObservationCodec.encodeResponse(response));
        Map<String, Object> restored = documents.read(digest, Map.class);

        assertThat(AgentObservationCodec.decodeResponse(restored, "response")).isEqualTo(response);
        assertThat(documents.save(restored)).isEqualTo(digest);
        assertThat(store.content.values()).allSatisfy(bytes -> assertThat(bytes.length).isLessThanOrEqualTo(256 * 1024));
    }

    @ParameterizedTest
    @ValueSource(ints = {0xd800, 0xdc00})
    void distinctPublicResponseTextCannotShareItsEvidenceIdentity(int codeUnit) {
        var documents = new EvidenceDocuments(new TestEvidenceStore());
        String prefix = "x".repeat(9_000);

        String exact = documents.save(AgentObservationCodec.encodeResponse(response(prefix + (char) codeUnit + "end")));
        String substituted = documents.save(AgentObservationCodec.encodeResponse(response(prefix + "?end")));

        assertThat(exact).isNotEqualTo(substituted);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{}", "\"value\" 1"})
    void chunkedStringRequiresExactlyOneJsonString(String invalid) {
        var store = new TestEvidenceStore();
        String digest = storedString(store, "json-string", invalid);

        assertThatThrownBy(() -> new EvidenceDocuments(store).read(digest, Object.class))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void retiredRawTextEncodingIsNotReinterpreted() {
        var store = new TestEvidenceStore();
        String digest = storedString(store, "text", "original");

        assertThatThrownBy(() -> new EvidenceDocuments(store).read(digest, Object.class))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Unknown evidence block kind");
    }

    private static String storedString(TestEvidenceStore store, String kind, String encoded) {
        var mapper = JsonMapper.builder().build();
        byte[] chunk = mapper.writeValueAsBytes(Map.of("kind", "bytes", "value",
                Base64.getEncoder().encodeToString(encoded.getBytes(StandardCharsets.UTF_8))));
        String chunkDigest = EvidenceDigests.sha256(chunk);
        store.put(chunkDigest, chunk);
        byte[] root = mapper.writeValueAsBytes(Map.of("kind", kind, "chunks", chunkDigest));
        String rootDigest = EvidenceDigests.sha256(root);
        store.put(rootDigest, root);
        return rootDigest;
    }

    private static Stream<Arguments> exactTexts() {
        return Stream.of(
                Arguments.of("empty", ""),
                Arguments.of("short high surrogate", "before" + (char) 0xd800 + "after"),
                Arguments.of("short low surrogate", "before" + (char) 0xdc00 + "after"),
                Arguments.of("chunked high surrogate", "x".repeat(9_000) + (char) 0xd800 + "end"),
                Arguments.of("chunked low surrogate", "x".repeat(9_000) + (char) 0xdc00 + "end"),
                Arguments.of("pair across encoded byte boundary", "x".repeat(8_190) + (char) 0xd83d + (char) 0xde00 + "end"),
                Arguments.of("chunked JSON escapes", (String.valueOf((char) 0) + "\\\"\n").repeat(2_500)));
    }

    private static ModelResponse response(String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("exact-text"), text, List.of()));
    }
}
