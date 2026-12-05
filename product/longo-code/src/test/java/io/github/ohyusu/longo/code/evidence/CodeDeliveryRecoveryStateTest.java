package io.github.ohyusu.longo.code.evidence;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class CodeDeliveryRecoveryStateTest {
    @Test
    void mergeKeepsOnlyTextThatMatchesTheOriginalTaskState() {
        String original = "original\n";
        String recoveryOpening = "partial delivery\n";
        Map<String, String> originals = Map.of("created.js", "absent", "edited.js", CodeDigests.sha256(original));

        Map<String, String> merged = CodeDeliveryRecoveryState.mergeDisplayTexts(Map.of(),
                Map.of("created.js", recoveryOpening, "edited.js", original), originals);

        assertThat(merged).containsExactly(Map.entry("edited.js", original));
    }

    @Test
    void mergeRejectsARecoveryOpeningTextWithTheWrongOriginalDigest() {
        String original = "original\n";
        String recoveryOpening = "partial delivery\n";

        assertThat(CodeDeliveryRecoveryState.mergeDisplayTexts(Map.of(), Map.of("edited.js", recoveryOpening),
                Map.of("edited.js", CodeDigests.sha256(original))))
            .isEmpty();
    }
}
