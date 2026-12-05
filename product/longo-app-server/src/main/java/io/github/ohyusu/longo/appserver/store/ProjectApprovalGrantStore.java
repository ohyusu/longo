package io.github.ohyusu.longo.appserver.store;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Host-owned durable approval grants for one canonical workspace.
 *
 * <p>The App Server owns grant matching and never supplies raw Tool arguments
 * to this store. Implementations persist only opaque match keys, bounded
 * display receipts and audit metadata. A product host must bind one instance
 * to exactly one canonical workspace and keep its storage outside
 * workspace-controlled files.</p>
 */
public interface ProjectApprovalGrantStore extends AutoCloseable {
    /**
     * Maximum durable grants admitted for one canonical workspace.
     */
    int MAX_GRANTS = 64;

    /**
     * @return stable lowercase SHA-256 namespace for the canonical workspace
     */
    String namespace();

    /**
     * @return whether the exact Runtime-owned match key is active
     */
    boolean contains(String key);

    /**
     * @return active grants in stable installation order
     */
    List<Grant> list();

    /**
     * Installs one idempotent, Runtime-validated project grant.
     *
     * @return {@code true} only when this call installed new durable state
     */
    boolean grant(Grant grant);

    /**
     * Revokes one exact opaque scope identity when present.
     */
    boolean revoke(String scopeId);

    /**
     * Durable stores have no required process-local resources by default.
     */
    @Override
    default void close() {
        // no-op
    }

    /**
     * A known capacity conflict; no grant was installed by the rejected operation.
     */
    final class CapacityExceededException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public CapacityExceededException() {
            super("Project approval-grant capacity is exhausted");
        }
    }

    /**
     * Closed reusable-scope vocabulary shared with the App Protocol.
     */
    enum Kind {
        /**
         * All first-party structurally confined file changes in the bound workspace under one
         * versioned Product approval-authority contract.
         */
        TOOL,
        /**
         * Only the same Tool name and exact argument digest.
         */
        EXACT_CALL
    }

    /**
     * One durable, display-safe approval receipt without raw arguments.
     */
    record Grant(String key, String scopeId, Kind kind, String label, String actor, Instant grantedAt) {
        /**
         * Validates bounded store input before it crosses the host edge.
         */
        public Grant {
            key = bounded(key, "key", 512);
            if (!key.startsWith("compileflow/project-grant/v2/")) {
                throw new IllegalArgumentException("key must be a Runtime-issued project grant key");
            }
            scopeId = bounded(scopeId, "scopeId", 64);
            if (!scopeId.matches("grant_[a-f0-9]{32}")) {
                throw new IllegalArgumentException("scopeId must be a Runtime-issued grant identity");
            }
            kind = Objects.requireNonNull(kind, "kind");
            label = display(label, "label", 512);
            actor = display(actor, "actor", 160);
            grantedAt = Objects.requireNonNull(grantedAt, "grantedAt");
        }

        private static String bounded(String value, String name, int maximum) {
            Objects.requireNonNull(value, name);
            if (value.isBlank() || value.length() > maximum) {
                throw new IllegalArgumentException(name + " must be non-blank and at most " + maximum + " characters");
            }
            return value;
        }

        private static String display(String value, String name, int maximum) {
            String bounded = bounded(value, name, maximum);
            if (bounded
                .codePoints()
                .anyMatch(codePoint -> Character.isISOControl(codePoint)
                        || Character.getType(codePoint) == Character.FORMAT || codePoint == 0x2028
                        || codePoint == 0x2029)) {
                throw new IllegalArgumentException(name + " must not contain unsafe display characters");
            }
            return bounded;
        }
    }
}
