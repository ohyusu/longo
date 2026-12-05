package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * An approval response for a prepared call.
 * @hidden
 */
public sealed interface ApprovalDecision permits ApprovalDecision.Approve, ApprovalDecision.Reject {
    /**
     * Identifies the closed decision branch; this tag alone grants no execution authority.
     *
     * @return APPROVE or REJECT
     */
    String kind();

    /**
     * Approval of one exact prepared call, pending the surrounding authority checks.
     *
     * @param preparedCallRef canonical digest reference of the approved PreparedCall
     */
    record Approve(String preparedCallRef) implements ApprovalDecision {
        public String kind() {
            return "APPROVE";
        }

        /**
         * Validates the approved call's canonical digest reference.
         *
         * @param preparedCallRef exact PreparedCall digest reference
         */
        public Approve {
            preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        }

        /**
         * Decodes a canonical APPROVE decision for one exact prepared call.
         *
         * @param bytes exact canonical decision bytes
         * @return validated approval data, without establishing approver authority
         */
        public static Approve read(byte[] bytes) {
            return MaterialValues.read(bytes, null, Approve::from);
        }

        /**
         * Decodes a canonical APPROVE decision and optionally verifies its digest.
         *
         * @param bytes exact canonical decision bytes
         * @param expectedDigest expected canonical digest reference, or null to omit comparison
         * @return validated approval data matching the supplied digest when present
         */
        public static Approve read(byte[] bytes, String expectedDigest) {
            return MaterialValues.read(bytes, expectedDigest, Approve::from);
        }

        static Approve from(RawJsonValue input) {
            var f = MaterialValues.object(input, Set.of("kind", "preparedCallRef"));
            MaterialValues.same("APPROVE", MaterialValues.string(f.get("kind")), "kind");
            return new Approve(MaterialValues.string(f.get("preparedCallRef")));
        }

        Map<String, Object> fields() {
            return MaterialValues.fields("kind", "APPROVE", "preparedCallRef", preparedCallRef);
        }

        @Override
        public String toString() {
            return "Approve[redacted]";
        }
    }

    /**
     * Rejection carrying a stable reason code rather than replacement call content.
     *
     * @param reasonCode opaque machine-readable rejection reason
     */
    record Reject(String reasonCode) implements ApprovalDecision {
        public String kind() {
            return "REJECT";
        }

        /**
         * Validates the rejection's machine-readable reason code.
         *
         * @param reasonCode opaque rejection reason
         */
        public Reject {
            reasonCode = WireScalars.opaqueRef(reasonCode, "reasonCode");
        }

        /**
         * Decodes a canonical REJECT decision and validates its reason code.
         *
         * @param bytes exact canonical decision bytes
         * @return validated rejection data
         */
        public static Reject read(byte[] bytes) {
            return MaterialValues.read(bytes, null, Reject::from);
        }

        /**
         * Decodes a canonical REJECT decision and optionally verifies its digest.
         *
         * @param bytes exact canonical decision bytes
         * @param expectedDigest expected canonical digest reference, or null to omit comparison
         * @return validated rejection data matching the supplied digest when present
         */
        public static Reject read(byte[] bytes, String expectedDigest) {
            return MaterialValues.read(bytes, expectedDigest, Reject::from);
        }

        static Reject from(RawJsonValue input) {
            var f = MaterialValues.object(input, Set.of("kind", "reasonCode"));
            MaterialValues.same("REJECT", MaterialValues.string(f.get("kind")), "kind");
            return new Reject(MaterialValues.string(f.get("reasonCode")));
        }

        Map<String, Object> fields() {
            return MaterialValues.fields("kind", "REJECT", "reasonCode", reasonCode);
        }

        @Override
        public String toString() {
            return "Reject[redacted]";
        }
    }
}
