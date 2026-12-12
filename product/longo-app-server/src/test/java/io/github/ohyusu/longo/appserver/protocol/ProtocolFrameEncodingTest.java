package io.github.ohyusu.longo.appserver.protocol;

import java.util.AbstractList;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolFrameEncodingTest {
    @Test
    void stopsEncodingAnOversizedCollectionBeforeVisitingItsTail() {
        AtomicInteger visited = new AtomicInteger();
        String value = "界".repeat(16_384);
        var values = new AbstractList<String>() {
            @Override public String get(int index) { visited.incrementAndGet(); return value; }
            @Override public int size() { return 1_024; }
        };
        assertThatThrownBy(() -> ProtocolJson.result("large", Map.of("values", values)))
                .isInstanceOfSatisfying(ProtocolJson.ProtocolFailure.class,
                        failure -> assertThat(failure.reason()).isEqualTo(AppProtocol.AppErrorReason.FRAME_TOO_LARGE));
        assertThat(visited.get()).isLessThan(64);
    }

    @Test
    void exactFrameBoundaryIncludesUtf8EscapesAndTheRequestEnvelope() {
        String id = "请求\\\"-" + "x".repeat(100);
        int available = AppProtocolLimits.MAX_FRAME_BYTES - ProtocolJson.result(id, Map.of("text", "")).length;
        for (String unit : new String[] {"界", "\\\""}) {
            int encodedUnit = ProtocolJson.result(id, Map.of("text", unit)).length
                    - ProtocolJson.result(id, Map.of("text", "")).length;
            String text = unit.repeat(available / encodedUnit) + "x".repeat(available % encodedUnit);
            assertThat(ProtocolJson.result(id, Map.of("text", text)).length)
                    .isEqualTo(AppProtocolLimits.MAX_FRAME_BYTES);
            assertThatThrownBy(() -> ProtocolJson.result(id, Map.of("text", text + "x")))
                    .isInstanceOfSatisfying(ProtocolJson.ProtocolFailure.class,
                            failure -> {
                                assertThat(failure.reason()).isEqualTo(AppProtocol.AppErrorReason.FRAME_TOO_LARGE);
                                assertThat(failure.requestId()).isEqualTo(id);
                            });
        }
    }
}
