package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.ExecutionRegistration;
import io.github.ohyusu.longo.durable.material.PgWriteToolBinding;
import io.github.ohyusu.longo.durable.material.RefundParameters;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;

/**
 * Fixed refund Tool inputs and exact registered binding checks, without I/O.
 */
final class ManagedRefundToolContract {
    private ManagedRefundToolContract() {
    }

    static void verifyToolRoute(ExecutionRegistration registration, ManagedRefundHost.ToolLink link) {
        ExecutionRegistration.ToolRoute route = registration.toolRoutes().get(link.releaseToolBindingId());
        if (route == null || !route.toolName().equals(link.toolName()) || !route
            .contribution()
            .equals(link.provider())
                || !route.runtimeImplementationRef().equals("sha256:" + link.runtimeImplementationDigest())) {
            throw unavailable("Original Tool execution registration differs");
        }
        if (link.refundTarget().isPresent()) {
            var refund = link.refundTarget().orElseThrow();
            if (!(route instanceof ExecutionRegistration.PgRefundRoute write)
                    || !write.resourceBindingId().equals(refund.resourceBindingId())
                    || !write.operationNamespace().equals(refund.operationNamespace())) {
                throw unavailable("Original refund route differs");
            }
        } else if (!(route instanceof ExecutionRegistration.ReadRoute)) {
            throw unavailable("Original read route differs");
        }
    }

    static PgWriteToolBinding requireWrite(ReleaseManifest release, String bindingId) {
        if (!(release.toolBindings().get(bindingId) instanceof PgWriteToolBinding tool)) {
            throw unavailable("Pinned Release does not declare this PostgreSQL write Tool");
        }
        return tool;
    }

    static RefundParameters refundParameters(ToolCall source) {
        if (!(source.input() instanceof ToolInput.Json)) {
            throw unavailable("Refund input must use its fixed JSON contract");
        }
        byte[] bytes = source.input().raw().getBytes(StandardCharsets.UTF_8);
        RawJsonValue root = StrictJsonReader.read(bytes, 4096).root();
        if (!(root instanceof RawJsonValue.ObjectValue object)
                || !object
            .members()
            .keySet()
            .equals(Set.of("orderId", "amountMinor", "currency", "expectedOrderVersion"))) {
            throw unavailable("Refund input must contain only the fixed parameters");
        }
        var fields = object.members();
        same(string(fields.get("currency")), "CNY", "refund currency");
        return new RefundParameters(string(fields.get("orderId")),
                WireScalars.parsePositiveCount(string(fields.get("amountMinor")), "amountMinor"),
                WireScalars.parseWideUInt(string(fields.get("expectedOrderVersion")), "expectedOrderVersion"));
    }

    private static String string(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.StringValue text)) {
            throw unavailable("Expected an exact string value");
        }
        return text.value();
    }

    private static void same(Object left, Object right, String field) {
        boolean equal =
                left instanceof byte[] a && right instanceof byte[] b ? Arrays.equals(a, b) : Objects.equals(left, right);
        if (!equal) {
            throw unavailable("Exact material mismatch: " + field);
        }
    }

    private static IllegalStateException unavailable(String reason) {
        return new IllegalStateException(reason);
    }
}
