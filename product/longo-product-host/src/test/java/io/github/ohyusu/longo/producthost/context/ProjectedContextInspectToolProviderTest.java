package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

class ProjectedContextInspectToolProviderTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    void keepsTheCoreToolSurfaceUnchangedWithoutProjectionPressure() {
        ProjectedContextInspectToolProvider provider = provider();

        assertThat(provider.tools(context(result("small"))).toCompletableFuture().join()).isEmpty();
    }

    @Test
    void exposesBoundedExactCanonicalReaccessOnlyUnderProjectionPressure() throws Exception {
        String original = "{\"content\":\"" + "x".repeat(48_000) + "\"}";
        ProjectedContextInspectToolProvider provider = provider();
        Tool tool = provider.tools(context(result(original))).toCompletableFuture().join().get(0);

        ToolResult first = invoke(tool, "{\"toolCallId\":\"source-call\",\"maxBytes\":1024}");
        JsonNode page = JSON.readTree(first.structuredJson().orElseThrow());

        assertThat(tool.spec().name()).isEqualTo("context_inspect");
        assertThat(first.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(page.get("toolCallId").stringValue()).isEqualTo("source-call");
        assertThat(page.get("totalBytes").intValue()).isEqualTo(original.getBytes(StandardCharsets.UTF_8).length);
        assertThat(page.get("nextOffsetBytes").intValue()).isEqualTo(1024);
        assertThat(page.get("truncated").booleanValue()).isTrue();
        assertThat(page.get("sha256").stringValue()).isEqualTo(sha256(original));
        assertThat(page.get("content").stringValue()).isEqualTo(original.substring(0, 1024));
    }

    @Test
    void cannotReadOutsideTheCurrentCanonicalConversation() {
        Tool tool = provider()
            .tools(context(result("{\"content\":\"" + "x".repeat(48_000) + "\"}")))
            .toCompletableFuture()
            .join()
            .get(0);

        ToolResult missing = invoke(tool, "{\"toolCallId\":\"other-session-call\"}");

        assertThat(missing.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(missing.errorCode()).isEqualTo("context.inspect-not-found");
    }

    @Test
    void findsAnExactLiteralWithoutSequentiallyReadingTheProjectedResult() throws Exception {
        String prefix = "日志行\n".repeat(8_000);
        String query = "AssertionError: expected 7 but was 9";
        String original = prefix + query + "\nremaining diagnostic output";
        Tool tool = provider().tools(context(result(original))).toCompletableFuture().join().get(0);

        ToolResult found =
                invoke(tool,
                        JSON.writeValueAsString(Map.of("toolCallId", "source-call", "query", query, "maxBytes", 128)));
        JsonNode page = JSON.readTree(found.structuredJson().orElseThrow());

        assertThat(found.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(page.get("matchOffsetBytes").intValue()).isEqualTo(prefix.getBytes(StandardCharsets.UTF_8).length);
        assertThat(page.get("offsetBytes").intValue()).isEqualTo(page.get("matchOffsetBytes").intValue());
        assertThat(page.get("querySha256").stringValue()).isEqualTo(sha256(query));
        assertThat(page.get("content").stringValue()).startsWith(query).contains("remaining diagnostic output");
    }

    @Test
    void reportsAContentFreeKnownFailureWhenTheLiteralIsAbsent() throws Exception {
        String original = "{\"content\":\"" + "x".repeat(48_000) + "\"}";
        Tool tool = provider().tools(context(result(original))).toCompletableFuture().join().get(0);

        ToolResult missing = invoke(tool,
                JSON.writeValueAsString(Map.of("toolCallId", "source-call", "query", "private missing needle")));

        assertThat(missing.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(missing.errorCode()).withFailMessage(missing.requireTextOnly()).isEqualTo("context.inspect-no-match");
        assertThat(missing.requireTextOnly()).doesNotContain("private missing needle", original);
    }

    @Test
    void unrepresentableQueriesCannotMatchAReplacementQuestionMark() {
        String original = "x".repeat(48_000) + "?";
        AgentMessage source = textResult(original);
        Tool tool = provider().tools(context(source)).toCompletableFuture().join().get(0);
        var validator = new io.github.ohyusu.longo.core.OfflineJsonSchemaValidator();
        for (String escaped : List.of("\\uD800", "\\uD801", "\\uDC00")) {
            String input = "{\"toolCallId\":\"source-call\",\"query\":\"" + escaped + "\",\"maxBytes\":16}";
            assertThat(validator.validateToolArguments(tool.spec(), ToolInput.json(input)).valid()).isTrue();
            ToolResult result = invoke(tool, input);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.errorCode()).isEqualTo("context.inspect-invalid");
            assertThat(result.requireTextOnly()).contains("query cannot be represented exactly as UTF-8");
            assertThat(result.structuredJson()).isEmpty();
        }
        assertThat(source.toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo(original);
    }

    @Test
    void unrepresentableCanonicalContentNeverReturnsChangedBytesAsExactEvidence() {
        for (char unit : new char[] {(char) 0xD800, (char) 0xD801, (char) 0xDC00}) {
            String original = "x".repeat(48_000) + unit;
            AgentMessage source = textResult(original);
            Tool tool = provider().tools(context(source)).toCompletableFuture().join().get(0);
            ToolResult result = invoke(tool, "{\"toolCallId\":\"source-call\",\"maxBytes\":16}");
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.errorCode()).isEqualTo("context.inspect-invalid");
            assertThat(result.requireTextOnly()).contains("Canonical Tool result cannot be represented exactly as UTF-8");
            assertThat(result.structuredJson()).isEmpty();
            assertThat(source.toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo(original);
        }
    }

    @Test
    void unicodePagesAndLiteralMatchesKeepTheirOriginalUtf8Offsets() throws Exception {
        String original = "中文🧭?" + "x".repeat(48_000);
        Tool tool = provider().tools(context(textResult(original))).toCompletableFuture().join().get(0);
        ToolResult first = invoke(tool, "{\"toolCallId\":\"source-call\",\"maxBytes\":7}");
        assertThat(first.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        JsonNode firstPage = JSON.readTree(first.structuredJson().orElseThrow());
        assertThat(firstPage.get("content").stringValue()).isEqualTo("中文");
        assertThat(firstPage.get("nextOffsetBytes").intValue()).isEqualTo(6);
        assertThat(firstPage.get("sha256").stringValue()).isEqualTo(sha256(original));

        ToolResult second = invoke(tool, "{\"toolCallId\":\"source-call\",\"offsetBytes\":6,\"maxBytes\":4}");
        assertThat(second.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        JsonNode secondPage = JSON.readTree(second.structuredJson().orElseThrow());
        assertThat(secondPage.get("content").stringValue()).isEqualTo("🧭");
        assertThat(secondPage.get("nextOffsetBytes").intValue()).isEqualTo(10);
        assertThat(secondPage.get("sha256").stringValue()).isEqualTo(sha256(original));

        String query = "🧭?";
        ToolResult matched = invoke(tool, JSON.writeValueAsString(
                Map.of("toolCallId", "source-call", "query", query, "maxBytes", 5)));
        assertThat(matched.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        JsonNode matchPage = JSON.readTree(matched.structuredJson().orElseThrow());
        assertThat(matchPage.get("matchOffsetBytes").intValue()).isEqualTo(6);
        assertThat(matchPage.get("nextOffsetBytes").intValue()).isEqualTo(11);
        assertThat(matchPage.get("content").stringValue()).isEqualTo(query);
        assertThat(matchPage.get("querySha256").stringValue()).isEqualTo(sha256(query));
    }

    private static AgentMessage textResult(String text) {
        ToolResult success = ToolResult.success(text);
        return AgentMessage.tool(MessageId.of("tool"), ToolCallId.of("source-call"), text,
                ToolResultFact.from("run_command", success), Map.of());
    }

    private static ProjectedContextInspectToolProvider provider() {
        return new ProjectedContextInspectToolProvider(
                new ToolResultCompactionProjector(60_000, 8_192, ToolResultCompactionProjector.Mode.CAPACITY));
    }

    private static HarnessStepContext context(AgentMessage result) {
        return HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30))
            .conversation(List.of(AgentMessage.system(MessageId.of("system"), "system"),
                    AgentMessage.assistant(MessageId.of("assistant"), "", List.of()), result))
            .build();
    }

    private static AgentMessage result(String structuredJson) {
        ToolResult success = ToolResult.successJson(structuredJson);
        return AgentMessage.toolStructured(MessageId.of("tool"), ToolCallId.of("source-call"), structuredJson,
                structuredJson, ToolResultFact.from("read_file", success), Map.of());
    }

    private static ToolResult invoke(Tool tool, String input) {
        return tool
            .handler()
            .execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("inspect"), tool
                                .spec()
                                .name(), ToolInput.json(input), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
            .toCompletableFuture()
            .join();
    }

    private static String sha256(String value) throws Exception {
        return HexFormat
            .of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
