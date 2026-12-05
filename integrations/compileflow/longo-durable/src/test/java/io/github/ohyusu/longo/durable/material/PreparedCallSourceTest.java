package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PreparedCallSourceTest {
    private static final String RAW =
            "{\"amountMinor\":\"1000\",\"orderId\":\"O17\",\"refundRequestId\":"
            + "\"model-cannot-select-this\"}";

    @Test
    void bindsExactOriginalBytesAndDoesNotSelectModelBusinessKey() throws Exception {
        PreparedCall call = prepared();
        PreparedCallSource.verify(call, new ToolCall(ToolCallId.of("tc9"), "refund", RAW));
        assertThat(call.operation().identity().businessKey()).isEqualTo("refund79");
    }

    @Test
    void changedCallIdentityInputOrWhitespaceCannotReuseOriginalPreparation() throws Exception {
        PreparedCall call = prepared();
        assertThatThrownBy(() -> PreparedCallSource.verify(call, new ToolCall(ToolCallId.of("tc-other"), "refund", RAW)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PreparedCallSource.verify(call,
                new ToolCall(ToolCallId.of("tc9"), "refund", RAW.replace("1000", "2000"))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PreparedCallSource.verify(call, new ToolCall(ToolCallId.of("tc9"), "refund", " " + RAW)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retainsOneSourceAndReadsOnlyTheClosedNestedGrammar() throws Exception {
        PreparedCall original = prepared();
        var source = original.source();
        var call = new PreparedCall(source, original.finalParameters(), original.resource(), original.operation(),
                original.sqlTemplateRef());
        assertThat(call.source()).isSameAs(source);
        assertThat(call.fields()).containsOnlyKeys("schema", "kind", "source", "finalParameters", "resource",
                "operation", "sqlTemplateRef", "effectKind", "recoveryKind");
        assertThat(PreparedOperations.read(call.bytes(), call.digest())).isEqualTo(call);
        var flat = new LinkedHashMap<>(call.fields());
        flat.remove("source");
        flat.putAll(source.fields());
        assertThatThrownBy(() -> PreparedCall.read(MaterialValues.encode(flat).bytes()))
                .isInstanceOf(IllegalArgumentException.class);
        var unknown = new LinkedHashMap<>(source.fields());
        unknown.put("dispatchAuthorized", true);
        assertThatThrownBy(() -> readWithSource(call, unknown)).isInstanceOf(IllegalArgumentException.class);
        var missing = new LinkedHashMap<>(source.fields());
        missing.remove("commandTrustRef");
        assertThatThrownBy(() -> readWithSource(call, missing)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nestedSourceStillRejectsScopeDigestTimeAndVisibilitySubstitution() throws Exception {
        PreparedCall call = prepared();
        var source = call.source();
        Map<String, Object> invalid = Map.of(
                "submitCommandRef", CommandRef.of("other-scope", source.submitCommandRef().commandId()),
                "stepMaterialRef", "not-a-digest",
                "sourceToolCallId", "",
                "preparedAt", "2026-10-25T00:00:01.000000001Z",
                "expiresAt", source.preparedAt(),
                "sourceVisibilityRevision", "-1");
        for (var entry : invalid.entrySet()) {
            var fields = new LinkedHashMap<>(source.fields());
            fields.put(entry.getKey(), entry.getValue());
            assertThatThrownBy(() -> readWithSource(call, fields))
                    .as(entry.getKey()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void refundSourceLimitStillCountsExactUtf8Bytes() throws Exception {
        PreparedCall original = prepared();
        String exact = "{\"x\":\"" + "a".repeat(4088) + "\"}";
        assertThat(exact.getBytes(StandardCharsets.UTF_8)).hasSize(4096);
        PreparedCall bounded = withInput(original, exact);
        PreparedCallSource.verify(bounded, new ToolCall(ToolCallId.of("tc9"), "refund", exact));
        assertThat(PreparedCall.read(bounded.bytes(), bounded.digest())).isEqualTo(bounded);
        assertThatThrownBy(() -> withInput(original, exact + " "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sourceInput size");
        String multibyte = "\"" + "\u6c49".repeat(1365) + "\"";
        assertThat(multibyte.length()).isLessThan(4096);
        assertThat(multibyte.getBytes(StandardCharsets.UTF_8)).hasSize(4097);
        assertThatThrownBy(() -> PreparedCallSource.verify(original,
                new ToolCall(ToolCallId.of("tc9"), "refund", multibyte)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sourceInput byte limit");
    }

    @Test
    void refundDomainOrderSqlAndFixedEffectRemainLocalConstraints() throws Exception {
        PreparedCall call = prepared();
        var r = call.resource();
        for (var wrong : List.of(
                TargetResource.order(r.targetAuthorityId(), r.tenantId(), r.applicationId(), r.accountId(),
                        r.namespace(), "another-order"),
                TargetResource.order(r.targetAuthorityId(), "another-tenant", r.applicationId(), r.accountId(),
                        r.namespace(), r.resourceId()))) {
            assertThatThrownBy(() -> new PreparedCall(call.source(), call.finalParameters(), wrong,
                    call.operation(), call.sqlTemplateRef())).isInstanceOf(IllegalArgumentException.class);
        }
        for (var entry : Map.of("schema", "unsupported/v99", "kind", "WORKSPACE_MUTATION", "effectKind", "READ",
                "recoveryKind", "OBSERVE_ORIGINAL_ATTEMPT", "sqlTemplateRef", "not-a-digest").entrySet()) {
            var fields = new LinkedHashMap<>(call.fields());
            fields.put(entry.getKey(), entry.getValue());
            assertThatThrownBy(() -> PreparedCall.read(MaterialValues.encode(fields).bytes()))
                    .as(entry.getKey()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static PreparedCall readWithSource(PreparedCall original, Map<String, Object> source) {
        var fields = new LinkedHashMap<>(original.fields());
        fields.put("source", source);
        return PreparedCall.read(MaterialValues.encode(fields).bytes());
    }

    private static PreparedCall withInput(PreparedCall original, String raw) {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        var s = original.source();
        var old = s.sourceInput();
        var input = new SchemaContent(old.schemaId(), old.schemaRevision(), old.codecId(),
                new Blob("sha256:" + EvidenceDigests.sha256(bytes), bytes.length, old.content().mediaType()));
        var source = new PreparedOperationSource(s.turnRef(), s.submitCommandRef(), s.occurrenceRef(),
                s.stepMaterialRef(), s.commandTrustRef(), s.sessionBindingRef(), s.releaseRef(), s.sourceToolCallId(),
                s.toolBindingId(), input, s.resourceBindingId(), s.approvalPolicyRef(), s.preparedAt(), s.expiresAt(),
                s.sourceVisibilityRevision());
        return new PreparedCall(source, original.finalParameters(), original.resource(), original.operation(),
                original.sqlTemplateRef());
    }

    private static PreparedCall prepared() throws IOException {
        try (InputStream in = PreparedCallSourceTest.class.getResourceAsStream("/material-v2/prepared.json")) {
            if (in == null) {
                throw new IOException("fixture missing");
            }
            return PreparedCall.read(in.readAllBytes());
        }
    }
}
