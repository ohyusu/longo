package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostgresRefundToolContractTest {
    private static boolean accepts(String schema, String json) {
        return new OfflineJsonSchemaValidator()
            .validateOutput(JsonOutputSchema.of("refund_contract", schema), json)
            .valid();
    }

    @Test
    void schemasRetainFrozenCanonicalBytes() {
        assertEquals("57252e34009003a189aa7b0a35ee558e479f00ce96a6a42fac7dca4590e2b275",
                EvidenceDigests.sha256(PostgresRefundToolContract.inputSchemaBytes()));
        assertEquals("fac9da902c2f500e49e2f6f5d27be84ab3308902625e4e7ab653ae9925a7ea87",
                EvidenceDigests.sha256(PostgresRefundToolContract.outputSchemaBytes()));
    }

    @Test
    void inputUsesExactRefundParameterScalars() {
        String input =
                "{\"orderId\":\"order\",\"amountMinor\":\"100\",\"currency\":"
                + "\"CNY\",\"expectedOrderVersion\":\"0\"}";
        assertTrue(accepts(PostgresRefundToolContract.inputSchema(), input));
        assertTrue(accepts(PostgresRefundToolContract.inputSchema(), input.replace("100", "9223372036854775807")));
        for (String invalid : new String[] {"0", "01", "9223372036854775808", "1\\n"}) {
            assertFalse(accepts(PostgresRefundToolContract.inputSchema(), input.replace("100", invalid)), invalid);
        }
        assertFalse(accepts(PostgresRefundToolContract.inputSchema(), input.replace("order\"", "order/other\"")));
    }

    @Test
    void outputDescribesSuccessfulJsonContent() {
        String output = "{\"receiptRef\":\"sha256:" + "a".repeat(64) + "\",\"resultRef\":\"sha256:" + "b".repeat(64)
                + "\",\"refundId\":\"refund-1\",\"currency\":\"CNY\",\"amountMinor\":\"100\",\"orderVersionAfter\":\"1\"}";
        assertTrue(accepts(PostgresRefundToolContract.outputSchema(), output));
        assertFalse(accepts(PostgresRefundToolContract.outputSchema(), "\"a string is not a refund result\""));
        assertFalse(accepts(PostgresRefundToolContract.outputSchema(), output.replace(",\"currency\":\"CNY\"", "")));
        assertFalse(accepts(PostgresRefundToolContract.outputSchema(), output.replace("}", ",\"extra\":true}")));
        assertFalse(accepts(PostgresRefundToolContract.outputSchema(), output.replace("sha256:", "sha1:")));
        assertFalse(
                accepts(PostgresRefundToolContract.outputSchema(),
                        output.replace("\"orderVersionAfter\":\"1\"", "\"orderVersionAfter\":\"0\"")));
    }
}
