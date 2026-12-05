package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;

class BoundedFrameInputStreamTest {
    @Test
    void rejectsTheNextFrameAtTheCountBoundaryWithoutAcknowledgingIt() throws Exception {
        BoundedFrameInputStream input = new BoundedFrameInputStream();
        AtomicInteger acknowledgements = new AtomicInteger();

        for (int index = 0; index < 128; index++) {
            assertThat(input.offer("{\"id\":" + index + "}", acknowledgements::incrementAndGet)).isTrue();
        }
        assertThat(input.offer("{\"id\":128}", acknowledgements::incrementAndGet)).isFalse();
        assertThat(acknowledgements).hasValue(128);

        byte[] first = input.readNBytes("{\"id\":0}\n".getBytes(StandardCharsets.UTF_8).length);
        assertThat(new String(first, StandardCharsets.UTF_8)).isEqualTo("{\"id\":0}\n");
        assertThat(input.offer("{\"id\":128}", acknowledgements::incrementAndGet)).isTrue();
        assertThat(acknowledgements).hasValue(129);
        input.close();
        assertThat(input.read()).isEqualTo(-1);
    }

    @Test
    void rejectsTheNextFrameAtTheByteBoundaryWithoutAcknowledgingIt() {
        BoundedFrameInputStream input = new BoundedFrameInputStream();
        AtomicInteger acknowledgements = new AtomicInteger();
        String maximumFrame = "x".repeat(AppProtocolLimits.MAX_FRAME_BYTES);

        assertThat(input.offer(maximumFrame, acknowledgements::incrementAndGet)).isTrue();
        assertThat(input.offer(maximumFrame, acknowledgements::incrementAndGet)).isTrue();
        assertThat(input.offer(maximumFrame, acknowledgements::incrementAndGet)).isTrue();
        assertThat(input.offer(maximumFrame, acknowledgements::incrementAndGet)).isFalse();
        assertThat(acknowledgements).hasValue(3);
        input.close();
    }
}
