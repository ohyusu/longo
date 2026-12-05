package io.github.ohyusu.longo.web;

import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebSocketEnvelopeCodecTest {
    @Test
    void envelopeBudgetCoversEscapingOfALegalInnerJsonFrame() {
        var mapper = JsonMapper.builder().build();
        String payload = mapper.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "req_quote",
                "method", "runtime/list", "params", Map.of("text", "\\\"".repeat(250_000))));
        String envelope = mapper.writeValueAsString(Map.of("type", "app_frame", "clientFrameId", "req_quote",
                "payload", payload));
        assertThat(payload.getBytes(StandardCharsets.UTF_8).length).isLessThan(1_048_576);
        assertThat(envelope.length()).isGreaterThan(1_048_576 + 4_096);
        assertThat(WebSocketEnvelopeCodec.decode(envelope))
            .isEqualTo(new WebSocketEnvelopeCodec.AppFrame("req_quote", payload));
    }

    @Test
    void acceptsExactHelloAndAppFrameShapesOnly() {
        assertThat(WebSocketEnvelopeCodec.decode(
                """
                {"type":"client_hello","protocolVersion":1,
                 "epoch":"","cursor":null,"capability":""}
                """))
            .isEqualTo(new WebSocketEnvelopeCodec.ClientHello("", null, ""));
        String request = "{\"jsonrpc\":\"2.0\",\"id\":\"req_1\",\"method\":\"runtime/list\",\"params\":{}}";
        String envelope = JsonMapper.builder().build().writeValueAsString(Map.of(
                "type", "app_frame", "clientFrameId", "req_1", "payload", request));
        assertThat(WebSocketEnvelopeCodec.decode(envelope))
            .isEqualTo(new WebSocketEnvelopeCodec.AppFrame("req_1", request));

        assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(
                """
                {"type":"client_hello","type":"client_hello",
                 "protocolVersion":1,"epoch":"","cursor":null,
                 "capability":""}
                """))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(
                """
                {"type":"client_hello","protocolVersion":1,
                 "epoch":"","cursor":null,"capability":"","extra":true}
                """))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(
                """
                {"type":"app_frame","clientFrameId":"req_1",
                 "payload":"{}\\n{}"}
                """))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(
                """
                {"type":"client_hello","protocolVersion":1,
                 "epoch":"","cursor":1.5,"capability":""}
                """))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(
                """
                {"type":"client_hello","protocolVersion":1,
                 "epoch":"","cursor":9223372036854775808,"capability":""}
                """))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsPayloadCodeUnitsThatUtf8WouldReplaceBeforeAdmission() {
        for (String escaped : List.of("\\ud800", "\\ud801", "\\udc00", "\\udc01", "\\ud800x", "x\\udc00")) {
            String envelope = "{\"type\":\"app_frame\",\"clientFrameId\":\"req_exact\",\"payload\":\""
                    + "{\\\"text\\\":\\\"" + escaped + "\\\"}\"}";
            assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(envelope))
                .as("escaped outer payload code units: %s", escaped)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid Unicode");
        }
    }

    @Test
    void preservesValidUnicodeAndInnerJsonEscapesExactly() {
        var mapper = JsonMapper.builder().build();
        for (String text : List.of("中文😀?", "\\ud800")) {
            String payload = "{\"jsonrpc\":\"2.0\",\"id\":\"req_exact\",\"method\":\"runtime/list\","
                    + "\"params\":{\"text\":\"" + text + "\"}}";
            String envelope = mapper.writeValueAsString(Map.of("type", "app_frame", "clientFrameId",
                    "req_exact", "payload", payload));
            assertThat(WebSocketEnvelopeCodec.decode(envelope))
                .isEqualTo(new WebSocketEnvelopeCodec.AppFrame("req_exact", payload));
        }
    }

    @Test
    void requiresTheTransportReceiptToNameTheOriginalAppProtocolRequest() {
        var mapper = JsonMapper.builder().build();
        String different = "{\"jsonrpc\":\"2.0\",\"id\":\"req_other\",\"method\":\"runtime/list\",\"params\":{}}";
        assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(mapper.writeValueAsString(Map.of(
                "type", "app_frame", "clientFrameId", "req_exact", "payload", different))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("clientFrameId must match");
        for (String invalid : List.of("{}", "[]",
                "{\"jsonrpc\":\"2.0\",\"id\":\"req_exact\",\"method\":\"runtime/list\",\"params\":null}")) {
            assertThatThrownBy(() -> WebSocketEnvelopeCodec.decode(mapper.writeValueAsString(Map.of(
                    "type", "app_frame", "clientFrameId", "req_exact", "payload", invalid))))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void batchesOnlyNonAuthoritativeVolatileProgress() {
        String delta =
                """
                {"jsonrpc":"2.0","method":"run/event","params":{
                 "type":"assistant/delta","authoritative":false}}
                """;
        String finalFrame =
                """
                {"jsonrpc":"2.0","method":"run/event","params":{
                 "type":"assistant/end","authoritative":true}}
                """;
        String toolProgress =
                """
                {"jsonrpc":"2.0","method":"run/event","params":{
                 "type":"tool/progress","authoritative":false}}
                """;
        assertThat(WebSocketEnvelopeCodec.volatileAppFrame(delta)).isTrue();
        assertThat(WebSocketEnvelopeCodec.volatileAppFrame(toolProgress)).isTrue();
        assertThat(WebSocketEnvelopeCodec.volatileAppFrame(finalFrame)).isFalse();
        assertThat(WebSocketEnvelopeCodec.appFrames("A".repeat(22), 7, List.of(delta)))
            .contains("\"type\":\"app_frames\"")
            .contains("\"seq\":7")
            .contains("assistant/delta");
    }

    @Test
    void assignsResponsesToTheirOriginatingRendererRequestOnly() {
        String response = """
                {"jsonrpc":"2.0","id":"req_42","result":{}}
                """;
        String notification = """
                {"jsonrpc":"2.0","method":"run/event","params":{}}
                """;

        assertThat(WebSocketEnvelopeCodec.responseTarget(response)).isEqualTo("req_42");
        assertThat(WebSocketEnvelopeCodec.responseTarget(notification)).isNull();
        assertThat(WebSocketEnvelopeCodec.appFrame("A".repeat(22), 9, response, "req_42"))
            .contains("\"targetClientFrameId\":\"req_42\"")
            .contains("\"seq\":9");
    }
}
