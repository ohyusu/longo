package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class ProtocolRequestIdentityTest {
    @Test
    @Timeout(10)
    void questionMarkAndUnpairedSurrogateCannotReplayTheSameRequest() throws Exception {
        assertIdentityConflict("?", "\\ud800");
    }

    @Test
    @Timeout(10)
    void distinctUnpairedSurrogatesCannotReplayTheSameRequest() throws Exception {
        assertIdentityConflict("\\ud800", "\\ud801");
        assertIdentityConflict("\\udc00", "\\udc01");
    }

    @Test
    @Timeout(10)
    void invalidParameterValuesCannotReuseAnEarlierErrorReceipt() throws Exception {
        String first = "{\"unexpected\":\"?\"}";
        String second = "{\"unexpected\":\"\\ud800\"}";
        List<JsonNode> responses = serve(request(first), request(second));
        assertThat(responses.get(0).path("error").path("data").path("reasonCode").stringValue())
            .isEqualTo("protocol.invalid-params");
        assertConflict(responses.get(1));
    }

    @Test
    void objectKeyCodeUnitsRemainDistinctInTheFingerprint() {
        JsonMapper json = JsonMapper.builder().build();
        String ordinary = ProtocolJson.fingerprint(
                new ProtocolJson.Request("same-request", "initialize", json.createObjectNode().put("?", "value")));
        for (String key : List.of("\ud800", "\ud801", "\udc00", "\udc01")) {
            String malformed = ProtocolJson.fingerprint(
                    new ProtocolJson.Request("same-request", "initialize", json.createObjectNode().put(key, "value")));
            assertThat(malformed).isNotEqualTo(ordinary);
        }
    }

    @Test
    @Timeout(10)
    void equivalentUnicodeAndObjectOrderingStillReplayTheExactResponse() throws Exception {
        String first = request(initialize("中文😀"));
        String second = request(
                "{\"capabilities\":{\"workspaceDiffPages\":false,\"artifactRanges\":false,"
                + "\"questionRequests\":false,\"approvalRequests\":false,\"assistantDeltas\":false},"
                + "\"clientVersion\":\"\\u4e2d\\u6587\\ud83d\\ude00\",\"protocolVersion\":\"2\"}");
        List<JsonNode> responses = serve(first, second);
        assertThat(responses).hasSize(2);
        assertThat(responses.get(0).has("result")).isTrue();
        assertThat(responses.get(1)).isEqualTo(responses.get(0));
    }

    @Test
    void canonicalObjectOrderingDoesNotEraseArrayOrderingOrTypes() {
        String array = "\"a\":[1,\"2\",true,null]";
        String object = "\"z\":{\"first\":1,\"second\":2}";
        String ordered = fingerprint("{" + array + "," + object + "}");
        String reordered = fingerprint("{\"z\":{\"second\":2,\"first\":1}," + array + "}");
        assertThat(ordered).isEqualTo(reordered);
        assertThat(ordered).isNotEqualTo(fingerprint("{\"a\":[\"2\",1,true,null]," + object + "}"));
        assertThat(ordered).isNotEqualTo(fingerprint("{\"a\":[1,2,true,null]," + object + "}"));
    }

    private static void assertIdentityConflict(String firstValue, String secondValue) throws Exception {
        List<JsonNode> responses = serve(request(initialize(firstValue)), request(initialize(secondValue)));
        assertThat(responses).hasSize(2);
        assertThat(responses.get(0).has("result")).isTrue();
        assertConflict(responses.get(1));
    }

    private static void assertConflict(JsonNode response) {
        assertThat(response.has("error")).as("distinct request must not replay a success receipt: %s", response).isTrue();
        assertThat(response.path("error").path("data").path("reasonCode").stringValue())
            .isEqualTo("protocol.request-id-reused");
    }

    private static String initialize(String clientVersion) {
        return "{\"protocolVersion\":\"2\",\"clientVersion\":\"" + clientVersion + "\",\"capabilities\":{"
                + "\"assistantDeltas\":false,\"approvalRequests\":false,\"questionRequests\":false,"
                + "\"artifactRanges\":false,\"workspaceDiffPages\":false}}";
    }

    private static String request(String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"same-request\",\"method\":\"initialize\",\"params\":" + params + "}";
    }

    private static String fingerprint(String params) {
        return ProtocolJson.fingerprint(ProtocolJson.request(request(params).getBytes(StandardCharsets.UTF_8)));
    }

    private static List<JsonNode> serve(String... requests) throws Exception {
        LongoAppServer server = new LongoAppServer("identity-test", ignored -> {
            throw new AssertionError("Request identity checks must not open a task");
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (PipedOutputStream requestsOut = new PipedOutputStream();
                PipedInputStream serverInput = new PipedInputStream(requestsOut, 65_536);
                PipedOutputStream serverOutput = new PipedOutputStream();
                PipedInputStream responsesIn = new PipedInputStream(serverOutput, 65_536);
                BufferedReader reader = new BufferedReader(new InputStreamReader(responsesIn, StandardCharsets.UTF_8))) {
            Future<?> serving = executor.submit(() -> {
                server.serve(serverInput, serverOutput);
                return null;
            });
            List<JsonNode> responses = new ArrayList<>();
            for (String request : requests) {
                requestsOut.write((request + "\n").getBytes(StandardCharsets.UTF_8));
                requestsOut.flush();
                while (true) {
                    String frame = reader.readLine();
                    assertThat(frame).as("request must receive a runtime receipt").isNotNull();
                    JsonNode parsed = JsonMapper.builder().build().readTree(frame);
                    if (parsed.has("id")) {
                        responses.add(parsed);
                        break;
                    }
                }
            }
            requestsOut.close();
            serving.get(5, TimeUnit.SECONDS);
            return responses;
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
