package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RefundParameters(String orderId, long amountMinor, long expectedOrderVersion) {
    public String currency() {
        return "CNY";
    }

    /**
     * Validates fixed CNY refund inputs without authorizing the refund or checking the current order.
     *
     * @param orderId exact target order identity
     * @param amountMinor positive refund amount in CNY minor units
     * @param expectedOrderVersion nonnegative original order version required by the intent
     */
    public RefundParameters {
        orderId = WireScalars.opaqueRef(orderId, "orderId");
        amountMinor = WireScalars.positiveCount(amountMinor, "amountMinor");
        expectedOrderVersion = WireScalars.wideUInt(expectedOrderVersion, "expectedOrderVersion");
    }

    /**
     * Reads canonical CNY refund parameters bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the CNY refund parameters
     * @return the immutable CNY refund parameters after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RefundParameters read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RefundParameters::from);
    }

    /**
     * Reads and optionally checks the digest of canonical CNY refund parameters bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the CNY refund parameters
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable CNY refund parameters after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RefundParameters read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RefundParameters::from);
    }

    static RefundParameters from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("orderId", "amountMinor", "currency", "expectedOrderVersion"));
        MaterialValues.same("CNY", MaterialValues.string(f.get("currency")), "currency");
        return new RefundParameters(MaterialValues.string(f.get("orderId")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("amountMinor")), "amountMinor"),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("expectedOrderVersion")), "expectedOrderVersion"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("orderId", orderId, "amountMinor", amountMinor, "currency", "CNY",
                "expectedOrderVersion", expectedOrderVersion);
    }

    @Override
    public String toString() {
        return "RefundParameters[redacted]";
    }
}
