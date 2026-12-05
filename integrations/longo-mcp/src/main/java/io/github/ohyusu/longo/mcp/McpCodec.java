package io.github.ohyusu.longo.mcp;

import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/** Strict fixed-version projection. Remote extension fields stay data and never become Host authority. */
final class McpCodec {
    static final ObjectMapper JSON = JsonMapper.builder()
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private McpCodec() { }
    static JsonNode complete(JsonNode reply, boolean dispatched) {
        if (reply.has("error")) throw new McpFailure("mcp.rpc-error", dispatched);
        JsonNode result = reply.get("result");
        if (result == null || !result.isObject() || !"complete".equals(result.path("resultType").asString())
                || result.has("task") || result.has("inputRequests") || result.has("requestState"))
            throw new McpFailure("mcp.result-unsupported", dispatched);
        return result;
    }
    static boolean discovery(JsonNode reply) {
        JsonNode result = complete(reply, false);
        JsonNode versions = result.get("supportedVersions");
        boolean supported = false;
        if (versions == null || !versions.isArray() || versions.size() > 32)
            throw new McpFailure("mcp.discovery-invalid", false);
        for (JsonNode version : versions) {
            if (!version.isString()) throw new McpFailure("mcp.discovery-invalid", false);
            supported |= McpStdioChannel.VERSION.equals(version.asString());
        }
        JsonNode capabilities = result.get("capabilities");
        if (!supported || capabilities == null || !capabilities.isObject()
                || !capabilities.path("tools").isObject()) throw new McpFailure("mcp.version-or-tools-unsupported", false);
        JsonNode changed = capabilities.path("tools").get("listChanged");
        if (changed != null && !changed.isBoolean()) throw new McpFailure("mcp.discovery-invalid", false);
        return changed != null && changed.asBoolean();
    }
    static McpToolDescriptor descriptor(JsonNode node) {
        if (!node.isObject()) throw new McpFailure("mcp.catalog-invalid", false);
        String name = string(node, "name", 128, false);
        String description = node.has("description") ? string(node, "description", 8192, true) : "MCP READ Tool " + name;
        JsonNode input = node.get("inputSchema");
        if (input == null || !input.isObject() || !"object".equals(input.path("type").asString()))
            throw new McpFailure("mcp.input-schema-unsupported", false);
        JsonNode output = node.get("outputSchema");
        if (output != null && (!output.isObject() || !"object".equals(output.path("type").asString())))
            throw new McpFailure("mcp.output-schema-unsupported", false);
        return new McpToolDescriptor(name, description.isBlank() ? "MCP READ Tool " + name : description,
                JSON.writeValueAsString(input), Optional.ofNullable(output).map(JSON::writeValueAsString),
                digest(JSON.writeValueAsBytes(node)));
    }
    static String string(JsonNode value, String field, int bound, boolean allowEmpty) {
        JsonNode node = value.get(field);
        if (node == null || !node.isString() || node.asString().length() > bound
                || (!allowEmpty && node.asString().isBlank())) throw new McpFailure("mcp.invalid-" + field, false);
        return node.asString();
    }
    static long ttl(JsonNode result) {
        JsonNode ttl = result.get("ttlMs");
        if (ttl == null) return 0;
        if (!ttl.isIntegralNumber() || !ttl.canConvertToLong() || ttl.asLong() < 0)
            throw new McpFailure("mcp.invalid-ttl", false);
        return Math.min(ttl.asLong(), 60_000);
    }
    static JsonNode arguments(String json) {
        try {
            StrictJsonReader.validateValue(json, McpStdioChannel.MAX_FRAME);
            JsonNode result = JSON.readTree(json);
            if (!result.isObject()) throw new McpFailure("mcp.arguments-invalid", false);
            return result;
        } catch (RuntimeException invalid) { throw new McpFailure("mcp.arguments-invalid", false); }
    }
    static ToolResult toolResult(JsonNode reply) {
        JsonNode result = complete(reply, true);
        JsonNode content = result.get("content");
        if (content == null || !content.isArray() || content.size() > 256)
            throw new McpFailure("mcp.content-invalid", true);
        List<ToolResultPayload.Part> parts = new ArrayList<>();
        for (JsonNode item : content) {
            if (!item.isObject() || !"text".equals(item.path("type").asString()) || !item.path("text").isString())
                throw new McpFailure("mcp.rich-content-unsupported", true);
            parts.add(new ToolResultPayload.Text(item.get("text").asString()));
        }
        JsonNode error = result.get("isError");
        if (error != null && !error.isBoolean()) throw new McpFailure("mcp.result-invalid", true);
        JsonNode structured = result.get("structuredContent");
        if (structured != null && !structured.isObject()) throw new McpFailure("mcp.structured-content-invalid", true);
        if (error != null && error.asBoolean()) {
            if (structured != null) throw new McpFailure("mcp.error-structured-content-unsupported", true);
            return ToolResult.of(ToolResult.Outcome.KNOWN_FAILURE, ToolResult.Disposition.CONTINUE,
                    ToolResultPayload.of(parts, Optional.empty()), "mcp.tool-failed", Map.of());
        }
        return ToolResult.of(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE,
                ToolResultPayload.of(parts, Optional.ofNullable(structured).map(JSON::writeValueAsString)), "", Map.of());
    }
    static String digest(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
