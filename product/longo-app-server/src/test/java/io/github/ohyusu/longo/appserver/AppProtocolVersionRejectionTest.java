package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

class AppProtocolVersionRejectionTest {
    @Test
    void oldClientIsRejectedBeforeAnySessionAdmission() throws Exception {
        CodeProductHost host = request -> { throw new AssertionError("Version mismatch cannot start execution"); };
        var input = """
                {"jsonrpc":"2.0","id":"old","method":"initialize","params":{"protocolVersion":"1","clientVersion":"old-v1","capabilities":{"assistantDeltas":false,"approvalRequests":false,"questionRequests":false,"artifactRanges":false,"workspaceDiffPages":false}}}
                {"jsonrpc":"2.0","id":"read","method":"session/authority","params":{}}
                """;
        var output = new ByteArrayOutputStream();
        new LongoAppServer("v2-fixture", host).serve(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), output);
        var frames = output.toString(StandardCharsets.UTF_8).lines().toList();
        assertThat(frames).hasSize(2);
        var json = JsonMapper.builder().build();
        assertThat(json.readTree(frames.get(0)).get("error").get("data").get("reasonCode").stringValue())
                .isEqualTo("protocol.version-mismatch");
        assertThat(json.readTree(frames.get(1)).get("error").get("data").get("reasonCode").stringValue())
                .isEqualTo("protocol.not-initialized");
    }
}
