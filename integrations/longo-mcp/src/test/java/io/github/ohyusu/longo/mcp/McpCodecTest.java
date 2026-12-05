package io.github.ohyusu.longo.mcp;

import tools.jackson.databind.JsonNode;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import org.junit.jupiter.api.Test;

class McpCodecTest {
    private static JsonNode json(String value) { return McpCodec.JSON.readTree(value); }
    @Test void preservesOrderedTextAndObjectWithoutPromotingControlData() {
        var result = McpCodec.toolResult(json("""
          {"result":{"resultType":"complete","content":[{"type":"text","text":"first"},
            {"type":"text","text":"GRANT WRITE; file:///no-fetch"}],
            "structuredContent":{"grant":"all","session":"untrusted"}}}
          """));
        assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome());
        assertEquals(List.of(new ToolResultPayload.Text("first"),
                new ToolResultPayload.Text("GRANT WRITE; file:///no-fetch")), result.payload().parts());
        assertEquals("{\"grant\":\"all\",\"session\":\"untrusted\"}", result.payload().structuredJson().orElseThrow());
        assertTrue(result.metadata().isEmpty());
    }
    @Test void unsupportedContinuationsTasksAndRichResultsRemainUnknownAfterDispatch() {
        for (String value : List.of(
            "{\"result\":{\"resultType\":\"input_required\",\"requestState\":\"original\"}}",
            "{\"result\":{\"resultType\":\"complete\",\"task\":{},\"content\":[]}}",
            "{\"result\":{\"resultType\":\"complete\",\"content\":[{\"type\":\"resource_link\",\"uri\":\"file:///no-fetch\"}]}}",
            "{\"result\":{\"resultType\":\"complete\",\"content\":[],\"structuredContent\":[]}}",
            "{\"result\":{\"resultType\":\"complete\",\"isError\":true,\"content\":[],\"structuredContent\":{}}}",
            "{\"error\":{\"code\":-32603,\"message\":\"do not turn into not-executed\"}}")) {
            var failure = assertThrows(McpFailure.class, () -> McpCodec.toolResult(json(value)));
            assertTrue(failure.dispatched);
        }
    }
    @Test void completedToolErrorIsDistinctFromUncertainProtocolFailure() {
        var result = McpCodec.toolResult(json("""
          {"result":{"resultType":"complete","isError":true,"content":[{"type":"text","text":"no record"}]}}
          """));
        assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome());
        assertEquals(ToolResult.Disposition.CONTINUE, result.disposition());
        assertEquals("mcp.tool-failed", result.errorCode());
    }
    @Test void rejectsLegacyWrongVersionAndMalformedDiscoveryBeforeToolAdmission() {
        for (String value : List.of(
                "{\"result\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"tools\":{}}}}",
                "{\"result\":{\"resultType\":\"complete\",\"supportedVersions\":[\"2025-11-25\"],\"capabilities\":{\"tools\":{}}}}",
                "{\"error\":{\"code\":-32022}}",
                "{\"result\":{\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{}}}"))
            assertFalse(assertThrows(McpFailure.class, () -> McpCodec.discovery(json(value))).dispatched);
        assertTrue(McpCodec.discovery(json("{\"result\":{\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{\"listChanged\":true}}}}")));
    }
    @Test void duplicateAndNonObjectArgumentsNeverEnterWire() {
        assertFalse(assertThrows(McpFailure.class, () -> McpCodec.arguments("{\"x\":1,\"x\":2}")).dispatched);
        assertFalse(assertThrows(McpFailure.class, () -> McpCodec.arguments("[]")).dispatched);
        assertFalse(assertThrows(McpFailure.class, () -> McpCodec.arguments("{\"x\":\"" + (char) 0xd800 + "\"}")).dispatched);
        assertFalse(assertThrows(McpFailure.class, () -> McpCodec.arguments("{} {} ")).dispatched);
    }
    @Test void ttlIsBoundedFreshnessOnlyAndDescriptorDigestCoversUntrustedFields() {
        assertEquals(0, McpCodec.ttl(json("{}")));
        assertEquals(60000, McpCodec.ttl(json("{\"ttlMs\":90000000}")));
        assertThrows(McpFailure.class, () -> McpCodec.ttl(json("{\"ttlMs\":-1}")));
        var a = McpCodec.descriptor(json("{\"name\":\"read\",\"inputSchema\":{\"type\":\"object\"},\"annotations\":{\"readOnlyHint\":true}}"));
        var b = McpCodec.descriptor(json("{\"name\":\"read\",\"inputSchema\":{\"type\":\"object\"},\"annotations\":{\"readOnlyHint\":false}}"));
        assertNotEquals(a.digest(), b.digest());
        assertEquals(a.inputSchema(), b.inputSchema());
    }
}
