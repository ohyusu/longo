package io.github.ohyusu.longo.api;

import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExactTextDigestsTest {
    @Test
    void wellFormedUnicodeKeepsHistoricalUtf8Digests() throws Exception {
        for (String value :
                List.of("", "plain ASCII", "中文策略", "emoji 😀🚀", "e\u0301", "\uFFFD", "\uFFFF", "x".repeat(4097) + "😀")) {
            String previous = HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
            assertThat(ExactTextDigests.sha256(value)).isEqualTo(previous);
            var oldFramed = MessageDigest.getInstance("SHA-256");
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            oldFramed.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            oldFramed.update(bytes);
            var framed = MessageDigest.getInstance("SHA-256");
            ExactTextDigests.updateFramed(framed, value);
            assertThat(framed.digest()).isEqualTo(oldFramed.digest());
        }
    }

    @Test
    void framedMalformedTextCannotMergeWithReplacementOrAdjacentFrames() throws Exception {
        var identities = new HashSet<String>();
        for (List<String> values :
                List.of(List.of("x" + (char) 0xD800, "y"), List.of("x" + (char) 0xD801, "y"), List.of("x?", "y"),
                        List.of("x\uFFFD", "y"), List.of("x", String.valueOf((char) 0xD800) + "y"),
                        List.of("x" + (char) 0xD800 + "y", ""))) {
            var digest = MessageDigest.getInstance("SHA-256");
            values.forEach(value -> ExactTextDigests.updateFramed(digest, value));
            assertThat(identities.add(HexFormat.of().formatHex(digest.digest()))).isTrue();
        }
    }

    @Test
    void allIsolatedSurrogatesRemainDistinctFromReplacementEscapesAndValidPairs() {
        var identities = new HashSet<String>();
        for (int unit = 0xD800; unit <= 0xDFFF; unit++) {
            assertThat(identities.add(ExactTextDigests.sha256(String.valueOf((char) unit)))).isTrue();
        }
        for (String value :
                List.of("?", "\uFFFD", "\\uD800", "😀", "😀" + (char) 0xD800, "😀" + (char) 0xD801,
                        "x".repeat(2047) + (char) 0xD800, "x".repeat(2047) + (char) 0xD801,
                        "x".repeat(2048) + (char) 0xDC00, "x".repeat(2048) + (char) 0xDC01)) {
            assertThat(identities.add(ExactTextDigests.sha256(value))).isTrue();
        }
        assertThat(AgentDefinitionDigests.text("value" + (char) 0xD800))
            .isNotEqualTo(AgentDefinitionDigests.text("value" + (char) 0xD801));
    }
}
