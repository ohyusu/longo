package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;

/**
 * Original immutable receipt for an atomic release-admission policy change.
 * Current policy reads cannot replace this original command's receipt.
 *
 * @param domainRef original execution domain
 * @param commandId authority-assigned command identity
 * @param commandKey original key within the domain and stable actor scope
 * @param actor original stable authenticated actor
 * @param intentDigest original canonical management intent digest
 * @param acceptedAt original policy-recording time
 * @param policyRef exact policy digest, checked against bytes by the protocol codec
 * @param policy original policy fact produced by this command
 */
public record ManagementCommandReceipt(String domainRef, String commandId, String commandKey, IntentActor actor,
        String intentDigest, Instant acceptedAt, String policyRef, ReleaseAdmissionPolicy policy) implements ManagementReceipt {
    /**
     * Wire schema identifier for the original management command receipt.
     */
    public static final String SCHEMA = "compileflow-agent.management-command-receipt/v1";

    /**
     * Validates the original receipt and its exact policy, domain, actor and time join.
     *
     * @param domainRef original execution domain
     * @param commandId authority-assigned command identity
     * @param commandKey original key within the domain and stable actor scope
     * @param actor original stable authenticated actor
     * @param intentDigest original canonical management intent digest
     * @param acceptedAt original policy-recording time
     * @param policyRef exact policy digest, verified against bytes by the protocol codec
     * @param policy original policy fact produced by this command
     */
    public ManagementCommandReceipt {
        domainRef = ManagementValues.domain(domainRef);
        commandId = WireScalars.opaqueRef(commandId, "commandId");
        commandKey = ManagementValues.commandKey(commandKey);
        actor = Objects.requireNonNull(actor, "actor");
        intentDigest = WireScalars.digest(intentDigest, "intentDigest");
        acceptedAt = Objects.requireNonNull(acceptedAt, "acceptedAt");
        WireScalars.microInstant(acceptedAt);
        policyRef = WireScalars.digest(policyRef, "policyRef");
        policy = Objects.requireNonNull(policy, "policy");
        if (policy.origin() != ReleaseAdmissionPolicy.Origin.COMMAND || !domainRef.equals(policy.domainRef())
                || !actor.equals(policy.actor().orElseThrow()) || !acceptedAt.equals(policy.recordedAt())) {
            throw new IllegalArgumentException("Management receipt does not identify its original policy fact");
        }
    }

    /**
     * Returns the wire schema for this receipt.
     *
     * @return management command receipt schema identifier
     */
    public String schema() {
        return SCHEMA;
    }

    @Override
    public String toString() {
        return "ManagementCommandReceipt[redacted]";
    }
}
