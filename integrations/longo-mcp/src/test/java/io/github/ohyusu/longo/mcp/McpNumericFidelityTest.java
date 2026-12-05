package io.github.ohyusu.longo.mcp;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(20)
class McpNumericFidelityTest {
    private static final String INPUT_SCHEMA = "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"number\"}},"
            + "\"required\":[\"value\"],\"additionalProperties\":false}";
    private static final String OUTPUT_SCHEMA = "{\"type\":\"object\",\"properties\":{"
            + "\"value\":{\"type\":\"number\"},\"receivedLexeme\":{\"type\":\"string\"}},"
            + "\"required\":[\"value\",\"receivedLexeme\"],\"additionalProperties\":false}";
    @TempDir Path directory;

    @Test void originalAuthorizedDecimalReachesPeerWithoutRounding() throws Exception {
        assertReceived("1.0000000000000001");
    }

    @Test void originalAuthorizedExponentRemainsANumber() throws Exception {
        assertReceived("1e400");
    }

    @Test void structuredDecimalRetainsTheOriginalServerValue() throws Exception {
        assertStructured("1.0000000000000001");
    }

    @Test void structuredExponentRemainsANumber() throws Exception {
        assertStructured("1e400");
    }

    @Test void ordinaryNumericArgumentsAndResultStillWork() throws Exception {
        var structured = invoke("0.125", "0.125");
        assertEquals(0, new BigDecimal("0.125").compareTo(new BigDecimal(text(structured, "receivedLexeme"))));
        assertEquals(0, new BigDecimal("0.125").compareTo(number(structured, "value")));
    }

    private void assertReceived(String original) throws Exception {
        var structured = invoke(original, "0.125");
        String received = text(structured, "receivedLexeme");
        assertEquals(0, new BigDecimal(original).compareTo(new BigDecimal(received)),
                "the peer must receive the same numeric value that the Host authorized: " + received);
    }

    private void assertStructured(String original) throws Exception {
        var structured = invoke("0.125", original);
        assertEquals(0, new BigDecimal(original).compareTo(number(structured, "value")),
                "the successful Tool result must retain the original server number");
    }

    private RawJsonValue.ObjectValue invoke(String inputNumber, String outputNumber) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java").toAbsolutePath();
        List<String> command = List.of(java.toString(), "-cp", System.getProperty("java.class.path"),
                Peer.class.getName(), outputNumber);
        String applicationDigest = peerDigest();
        var spec = new McpServerSpec("numeric-peer", command, directory.toAbsolutePath(), Map.of(),
                applicationDigest, Duration.ofSeconds(5), Duration.ofSeconds(3));
        String original = "{\"value\":" + inputNumber + "}";
        var invocation = new ToolInvocation(RunId.of("numeric-run"), TurnId.of("numeric-turn"),
                ToolCallId.of("numeric-call"), "numeric_read", ToolInput.json(original), Map.of());
        AtomicReference<ToolInvocation> authorized = new AtomicReference<>();
        var policy = new McpAccessPolicy() {
            @Override public void authorizeStart(McpServerSpec server) {
                assertEquals(command, server.command());
                assertEquals(directory.toAbsolutePath(), server.directory());
                assertEquals(Map.of(), server.environment());
                assertEquals(applicationDigest, server.applicationDigest());
                assertEquals(applicationDigest, peerDigest());
            }
            @Override public Optional<String> localToolName(McpServerSpec server, McpToolDescriptor descriptor,
                    HarnessStepContext step) {
                assertEquals("numeric_read", descriptor.name());
                assertEquals(INPUT_SCHEMA, descriptor.inputSchema());
                assertEquals(Optional.of(OUTPUT_SCHEMA), descriptor.outputSchema());
                // This exact local peer only reads the numeric value; no remote hint grants safety.
                return Optional.of("numeric_read");
            }
            @Override public void authorizeCall(McpServerSpec server, McpToolDescriptor descriptor,
                    ToolInvocation actual) {
                assertSame(invocation, actual);
                assertEquals(original, actual.input().raw());
                assertTrue(authorized.compareAndSet(null, actual), "one original invocation, without retry");
            }
        };
        try (var provider = McpToolProvider.open(spec, policy, ContributionIdentity.of("numeric-peer", applicationDigest))) {
            var step = HarnessStepContext.builder(AgentId.of("numeric-agent"), invocation.runId(),
                    invocation.turnId(), Instant.now().plusSeconds(10)).build();
            Tool tool = provider.tools(step).toCompletableFuture().get(5, TimeUnit.SECONDS).get(0);
            ToolResult result = tool.handler().execute(invocation,
                    new ToolExecutionContext(Instant.now().plusSeconds(5), () -> false))
                    .toCompletableFuture().get(6, TimeUnit.SECONDS);
            assertSame(invocation, authorized.get(), "the original invocation must reach the current authority check");
            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome(),
                    () -> "peer result: " + result.requireTextOnly());
            return object(result.payload().structuredJson().orElseThrow());
        }
    }

    private static String peerDigest() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Class<?> type : List.of(McpNumericFidelityTest.class, Peer.class)) {
                try (var source = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
                    digest.update(java.util.Objects.requireNonNull(source).readAllBytes());
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot identify the exact test peer application", failure);
        }
    }

    private static RawJsonValue.ObjectValue object(String json) {
        return StrictJsonReader.read(json.getBytes(StandardCharsets.UTF_8), 1_048_576).root();
    }

    private static String text(RawJsonValue.ObjectValue object, String name) {
        return assertInstanceOf(RawJsonValue.StringValue.class, object.member(name).orElseThrow()).value();
    }

    private static BigDecimal number(RawJsonValue.ObjectValue object, String name) {
        return new BigDecimal(assertInstanceOf(RawJsonValue.NumberValue.class,
                object.member(name).orElseThrow(), "structured JSON must retain number type").lexeme());
    }

    /** A real stdio server with exact syntax reading and literal numeric output, independent of Jackson trees. */
    public static final class Peer {
        public static void main(String[] args) throws Exception {
            new BigDecimal(args[0]); // The fixed Host argv selects one valid finite JSON numeric value.
            try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String line; (line = input.readLine()) != null;) {
                    var request = object(line);
                    String method = text(request, "method");
                    String id = text(request, "id");
                    if (!id.matches("[A-Za-z0-9:-]+")) throw new IllegalArgumentException("Unexpected request identity");
                    String result;
                    if ("server/discover".equals(method)) {
                        result = "{\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],"
                                + "\"capabilities\":{\"tools\":{}}}";
                    } else if ("tools/list".equals(method)) {
                        result = "{\"resultType\":\"complete\",\"tools\":[{\"name\":\"numeric_read\","
                                + "\"inputSchema\":" + INPUT_SCHEMA + ",\"outputSchema\":" + OUTPUT_SCHEMA + "}]}";
                    } else if ("tools/call".equals(method)) {
                        var params = (RawJsonValue.ObjectValue) request.member("params").orElseThrow();
                        var arguments = (RawJsonValue.ObjectValue) params.member("arguments").orElseThrow();
                        var value = arguments.member("value").orElseThrow();
                        if (value instanceof RawJsonValue.NumberValue numeric) {
                            result = "{\"resultType\":\"complete\",\"content\":[],\"structuredContent\":{"
                                    + "\"value\":" + args[0] + ",\"receivedLexeme\":\"" + numeric.lexeme() + "\"}}";
                        } else {
                            result = "{\"resultType\":\"complete\",\"isError\":true,\"content\":[{"
                                    + "\"type\":\"text\",\"text\":\"arguments.value must be a number\"}]}";
                        }
                    } else {
                        throw new IllegalArgumentException("Unexpected method");
                    }
                    System.out.println("{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":" + result + "}");
                    System.out.flush();
                }
            }
        }
    }
}
