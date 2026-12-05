package io.github.ohyusu.longo.api.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ModelCallContextIdentityTest {
    private static final Instant DEADLINE = Instant.parse("2026-10-22T00:00:00Z");

    @Test
    void physicalAttemptsSeparateAcceptedUtf16TurnIdentities() {
        var values = List.of("turn-\ud800", "turn-\ud801", "turn-\udc00", "turn-?", "turn-\ufffd", "turn-\\ud800",
                "turn-\ud83d\ude00\ud800");
        var ids = new HashSet<TurnId>();
        for (String value : values) {
            var context = context(value);
            ids.add(context.physicalAttempt(1, DEADLINE).turnId());
        }
        assertEquals(values.size(), ids.size());
    }

    @Test
    void ordinaryUnicodeRetainsHistoricalAttemptIdentityAndCallAuthority() throws Exception {
        for (String value : List.of("turn", "调用", "turn-\ud83d\ude00")) {
            var original = context(value);
            var physical = original.physicalAttempt(2, DEADLINE.minusSeconds(1));
            var expected = "model-attempt-"
                    + HexFormat
                        .of()
                        .formatHex(MessageDigest
                            .getInstance("SHA-256")
                            .digest((value + "\n2").getBytes(StandardCharsets.UTF_8)));
            assertEquals(expected, physical.turnId().value());
            assertEquals(original.runId(), physical.runId());
            assertEquals(original.promptCacheScope(), physical.promptCacheScope());
            assertSame(original.runLimits(), physical.runLimits());
            assertSame(original.cancellationToken(), physical.cancellationToken());
            assertEquals(DEADLINE.minusSeconds(1), physical.deadline());
            assertTrue(physical.singlePhysicalAttempt());
        }
    }

    private static ModelCallContext context(String turn) {
        CancellationToken cancellation = () -> false;
        return new ModelCallContext(RunId.of("run"), TurnId.of(turn), DEADLINE, cancellation, Optional.of("scope"));
    }
}
