package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.ChildWorkResponse;
import io.github.ohyusu.longo.api.wire.ChildWorkCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChildAdoptionPositionTest {
    private static final Instant AT = Instant.parse("2026-10-29T00:00:00Z");
    @Test void bothCoordinateDomainsUseOneExplicitCanonicalGrammar() {
        var local = new ChildWorkResponse.Adoption("run", "call", "message",
                new ChildWorkResponse.SessionEntry(7), "step", AT);
        var managed = new ChildWorkResponse.Adoption("run", "call", "message",
                new ChildWorkResponse.RunTranscript(7), "step", AT);
        String prefix = "{\"at\":\"2026-10-29T00:00:00.000000Z\",\"callId\":\"call\",\"historyPosition\":";
        String suffix = ",\"messageId\":\"message\",\"runId\":\"run\",\"schema\":\"cfa.child-adoption/1\",\"stepRef\":\"step\"}";
        assertEquals(prefix + "{\"kind\":\"SESSION_ENTRY\",\"sequence\":\"7\"}" + suffix, encode(local));
        assertEquals(prefix + "{\"kind\":\"RUN_TRANSCRIPT\",\"messageIndex\":\"7\"}" + suffix, encode(managed));
        assertEquals(local, read(encode(local)));
        assertEquals(managed, read(encode(managed)));
        assertNotEquals(local, managed);
    }

    @Test void missingUnknownMixedAndRetiredCoordinateShapesAreRejected() {
        String local = encode(new ChildWorkResponse.Adoption("run", "call", "message",
                new ChildWorkResponse.SessionEntry(7), "step", AT));
        String managed = encode(new ChildWorkResponse.Adoption("run", "call", "message",
                new ChildWorkResponse.RunTranscript(7), "step", AT));
        for (String bad : List.of(
                local.replace("SESSION_ENTRY", "RUN_TRANSCRIPT"),
                managed.replace("RUN_TRANSCRIPT", "SESSION_ENTRY"),
                managed.replace("RUN_TRANSCRIPT", "UNKNOWN"),
                managed.replace("cfa.child-adoption/1", "cfa.child-adoption/2"),
                managed.replace("cfa.child-adoption/1", "cfa.child-adoption/99"),
                managed.replace("\"schema\":\"cfa.child-adoption/1\",", ""),
                managed.replace("\"messageIndex\":\"7\"", "\"messageIndex\":\"0\""),
                managed.replace("\"messageIndex\":\"7\"", "\"messageIndex\":7"),
                local.replace("\"sequence\":\"7\"", "\"sequence\":\"0\""),
                local.replace("\"sequence\":\"7\"", "\"sequence\":\"7\",\"messageIndex\":\"7\""),
                "{\"at\":\"2026-10-29T00:00:00.000000Z\",\"callId\":\"call\",\"historySequence\":\"7\",\"messageId\":\"message\",\"runId\":\"run\",\"stepRef\":\"step\"}")) {
            assertThrows(IllegalArgumentException.class, () -> read(bad), bad);
        }
    }
    private static String encode(ChildWorkResponse.Adoption value) {
        return new String(InternalMaterialCodec.encode(ChildWorkCodec.adoption(value), 8192).bytes(), StandardCharsets.UTF_8);
    }
    private static ChildWorkResponse.Adoption read(String value) {
        return ChildWorkReader.adoption(StrictJsonReader.read(value.getBytes(StandardCharsets.UTF_8), 8192).root());
    }
}
