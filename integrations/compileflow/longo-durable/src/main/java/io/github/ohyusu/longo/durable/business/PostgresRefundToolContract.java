package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Fixed first-party PG_REFUND_EXACT v1 JSON contract; not an extensible schema registry.
 * @hidden
 */
public final class PostgresRefundToolContract {
    private static final String COUNT_BODY =
            "[1-9][0-9]{0,17}|" + "[1-8][0-9]{18}|" + "9[0-1][0-9]{17}|" + "92[0-1][0-9]{16}|" + "922[0-2][0-9]{15}|"
            + "9223[0-2][0-9]{14}|" + "92233[0-6][0-9]{13}|" + "922337[0-1][0-9]{12}|" + "92233720[0-2][0-9]{10}|"
            + "922337203[0-5][0-9]{9}|" + "9223372036[0-7][0-9]{8}|" + "92233720368[0-4][0-9]{7}|"
            + "922337203685[0-3][0-9]{6}|" + "9223372036854[0-6][0-9]{5}|" + "92233720368547[0-6][0-9]{4}|"
            + "922337203685477[0-4][0-9]{3}|" + "9223372036854775[0-7][0-9]{2}|" + "922337203685477580[0-6]|"
            + "9223372036854775807";
    private static final String POSITIVE = "^(?:" + COUNT_BODY + ")(?![\\s\\S])";
    private static final String WIDE_UINT = "^(?:0|" + COUNT_BODY + ")(?![\\s\\S])";
    private static final String OPAQUE = "^[A-Za-z0-9._~-]{1,256}(?![\\s\\S])";
    private static final String DIGEST = "^sha256:[0-9a-f]{64}(?![\\s\\S])";
    private static final String INPUT = schema(Map.of("orderId", string(OPAQUE), "amountMinor", string(POSITIVE),
                    "currency", Map.of("const", "CNY"), "expectedOrderVersion", string(WIDE_UINT)),
            List.of("orderId", "amountMinor", "currency", "expectedOrderVersion"));
    private static final String OUTPUT = schema(Map.of("receiptRef", string(DIGEST), "resultRef", string(DIGEST),
                    "refundId", string(OPAQUE), "currency", Map.of("const", "CNY"), "amountMinor", string(POSITIVE),
                    "orderVersionAfter", string(POSITIVE)),
            List.of("receiptRef", "resultRef", "refundId", "currency", "amountMinor", "orderVersionAfter"));

    private PostgresRefundToolContract() {
    }

    private static Map<String, String> string(String pattern) {
        return Map.of("type", "string", "pattern", pattern);
    }

    private static String schema(Map<String, Object> properties, List<String> required) {
        return new String(InternalMaterialCodec
                    .encode(Map.of("$schema", JsonSchemaDialect.DRAFT_2020_12.uri(), "type", "object",
                                    "additionalProperties", false, "properties", properties, "required", required),
                            16_384)
                    .bytes(), StandardCharsets.UTF_8);
    }

    /**
     * Exact schema for the provider-proposed parameters accepted by the refund adapter.
     *
     * @return Draft 2020-12 JSON Schema text for the four bounded CNY refund input fields
     */
    public static String inputSchema() {
        return INPUT;
    }

    /**
     * Exact schema for the six-field JSON content of a successful ToolResult, not its transport envelope.
     *
     * @return Draft 2020-12 JSON Schema text binding the receipt, result and committed refund values
     */
    public static String outputSchema() {
        return OUTPUT;
    }

    public static byte[] inputSchemaBytes() {
        return INPUT.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] outputSchemaBytes() {
        return OUTPUT.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Verifies that the actual provider-visible Tool declaration uses this exact fixed contract.
     *
     * @param tool actual declaration selected by the exact Tool binding
     * @throws IllegalArgumentException if either schema or its dialect differs from the fixed refund contract
     */
    public static void requireDeclaration(ToolSpec tool) {
        Objects.requireNonNull(tool, "tool");
        if (!(tool.inputContract() instanceof ToolInputContract.JsonSchema input)
                || !JsonSchemaDialect.DRAFT_2020_12.equals(input.dialect()) || !INPUT.equals(input.schema())
                || !JsonSchemaDialect.DRAFT_2020_12.equals(tool.outputSchemaDialect())
                || !tool.outputJsonSchema().filter(OUTPUT::equals).isPresent()) {
            throw new IllegalArgumentException("Managed refund requires its fixed input and output JSON contracts");
        }
    }
}
