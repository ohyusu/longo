package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.session.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SessionObservationCodecTest {
    @Test
    void writesWideCountsAsExactStringsInTheCompleteOutputEnvelope() {
        long revision = 9_007_199_254_740_993L;
        var cut = ReadCut.of("scope", revision, "view", Instant.parse("2026-10-25T12:00:00.123456Z"));
        var output = OutputRef.of("out", OutputRef.Kind.MESSAGE, "sha256:" + "a".repeat(64), 12, "application/json");
        var page = OutputPage.of("collection", cut, List.of(output), Optional.empty());
        // Preserve the independent exact JSON oracle across formatter versions.
        // spotless:off
        String expected = "{\"apiVersion\":\"1\",\"collectionRef\":\"collection\",\"items\":[{\"byteLength\":\"12\","
                + "\"contentRef\":\"sha256:" + "a".repeat(64) + "\",\"kind\":\"MESSAGE\",\"mediaType\":\"application/json\","
                + "\"outputId\":\"out\"}],\"readCut\":{\"observedAt\":\"2026-10-25T12:00:00.123456Z\","
                + "\"revision\":\"9007199254740993\",\"scope\":\"scope\",\"viewRef\":\"view\"}}";
        // spotless:on
        assertThat(SessionObservationCodec.encode(page).bytes()).isEqualTo(expected.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void measuresUtf8AndEscapingIncludingTheErrorEnvelope() {
        var error = ErrorInfo.of("FORBIDDEN", ErrorInfo.Phase.AUTHORIZE, ErrorInfo.AdmissionKnowledge.UNDISCLOSED,
                List.of(), Optional.of("é😀\n"), Optional.empty(), Optional.empty());
        // Preserve the independent exact JSON oracle across formatter versions.
        // spotless:off
        String expected = "{\"apiVersion\":\"1\",\"error\":{\"admissionKnowledge\":\"UNDISCLOSED\",\"code\":\"FORBIDDEN\","
                + "\"message\":\"é😀\\n\",\"phase\":\"AUTHORIZE\",\"recovery\":[]},\"reply\":\"error\"}";
        // spotless:on
        var encoded = SessionObservationCodec.encode(error);
        assertThat(encoded.bytes()).isEqualTo(expected.getBytes(StandardCharsets.UTF_8));
        assertThat(encoded.byteLength()).isEqualTo(expected.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(expected.length());
    }

    @Test
    void retainsTheExistingSnapshotPageShapeWithoutAddingAnEnvelopeField() {
        var cut = ReadCut.of("scope", 2, "view", Instant.parse("2026-10-25T12:00:00.000001Z"));
        var page = SnapshotPage.Turns.of("snapshot", cut, List.of(), Optional.of("next"));
        // Preserve the independent exact JSON oracle across formatter versions.
        // spotless:off
        String expected = "{\"collection\":\"turns\",\"items\":[],\"nextPageRef\":\"next\",\"readCut\":{"
                + "\"observedAt\":\"2026-10-25T12:00:00.000001Z\",\"revision\":\"2\",\"scope\":\"scope\","
                + "\"viewRef\":\"view\"},\"snapshotRef\":\"snapshot\"}";
        // spotless:on
        assertThat(SessionObservationCodec.encode(page).bytes()).isEqualTo(expected.getBytes(StandardCharsets.UTF_8));
    }
}
