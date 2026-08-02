package com.alibaba.compileflow.agent.session.file;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionJsonCodecRobustnessTest {

    private static final Instant NOW = Instant.parse("2026-08-01T00:00:00Z");
    private static final SessionId SESSION_ID = SessionId.of("codec-corpus");

    @Test
    void canonicalCodecRoundTripsEscapesAndUnicodeCorpus() {
        Random random = new Random(0xC0DEC0DEL);
        String[] tokens = {
                "a", "Z", "0", " ", "\n", "\r", "\t", "\"", "\\",
                "中", "🙂", "\u0000"
        };

        for (int sample = 0; sample < 200; sample++) {
            StringBuilder text = new StringBuilder("sample-").append(sample);
            for (int index = 0; index < 128; index++) {
                text.append(tokens[random.nextInt(tokens.length)]);
            }
            SessionEntry entry = new SessionEntry(
                    1,
                    RunId.of("run_" + sample),
                    AgentMessage.user(
                            MessageId.of("message_" + sample),
                            text.toString()),
                    NOW,
                    Map.of("sample", Integer.toString(sample)));

            String encoded = new String(
                    SessionJsonCodec.encode(SESSION_ID, entry),
                    StandardCharsets.UTF_8);

            assertThat(SessionJsonCodec.decode(encoded, SESSION_ID))
                    .isEqualTo(entry);
        }
    }

    @Test
    void everyTruncatedCanonicalPrefixFailsWithATypedCodecError() {
        SessionEntry entry = new SessionEntry(
                1,
                RunId.of("run_truncated"),
                AgentMessage.user(
                        MessageId.of("message_truncated"),
                        "canonical payload"),
                NOW,
                Map.of());
        byte[] encoded = SessionJsonCodec.encode(SESSION_ID, entry);

        for (int length = 1; length < encoded.length - 1; length++) {
            int prefixLength = length;
            String prefix = new String(
                    encoded, 0, prefixLength, StandardCharsets.UTF_8);
            assertThatThrownBy(() ->
                    SessionJsonCodec.decode(prefix, SESSION_ID))
                    .as("prefix length %s", prefixLength)
                    .isInstanceOf(FileSessionStoreException.class);
        }
    }
}
