package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.time.Instant;

/** Original management command facts, distinguished by their exact wire schema and result type. */
public sealed interface ManagementReceipt permits ManagementCommandReceipt, ReleaseExecutionRevocationReceipt {
    /**
     * Identifies the management authority domain of the original command.
     *
     * @return the original management domain reference
     */
    String domainRef();
    /**
     * Identifies the command originally admitted by that authority.
     *
     * @return the original opaque command identifier
     */
    String commandId();
    /**
     * Returns the caller key preserved for exact command lookup and idempotency.
     *
     * @return the original key within the management domain
     */
    String commandKey();
    /**
     * Returns the actor identity recorded with the original intent; this value does not authenticate it.
     *
     * @return the retained original intent actor
     */
    IntentActor actor();
    /**
     * Binds the receipt to the exact original management intent bytes.
     *
     * @return the original intent SHA-256 digest
     */
    String intentDigest();
    /**
     * Returns the original admission time without resampling on lookup or recovery.
     *
     * @return the original microsecond-aligned acceptance instant
     */
    Instant acceptedAt();
    /**
     * Selects the exact wire schema needed to interpret this closed receipt variant.
     *
     * @return the receipt wire-schema identifier
     */
    String schema();
}
