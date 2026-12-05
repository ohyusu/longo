package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.ActorRef;
import io.github.ohyusu.longo.durable.material.BudgetEvidence;
import io.github.ohyusu.longo.durable.material.CredentialResolutionEvidence;
import io.github.ohyusu.longo.durable.material.InvocationAuthority;
import java.time.Instant;
import java.util.Objects;

/**
 * First-party execution boundary inputs, captured from the actual CF invocation and trusted
 * credential/budget providers. Structural construction does not authenticate an arbitrary caller.
 * This is not a public tool SPI and never carries a credential or lease capability.
 * @hidden
 */
public record TrustedRefundAttempt(ActorRef executor, InvocationAuthority invocation,
        CredentialResolutionEvidence credential, BudgetEvidence budget, String runtimeAttestationRef,
        String preparedCallRef, String sourceToolCallId, String toolBindingId, Instant deadline) {
    /**
     * Validates the captured attempt's structure without granting invocation or target authority.
     *
     * @param executor authenticated service actor selected by trusted Host assembly
     * @param invocation authority captured from the actual native Effect invocation
     * @param credential logical credential-resolution observation from the configured target handle
     * @param budget budget evidence captured for this dispatch
     * @param runtimeAttestationRef digest of the runtime attestation retained for this attempt
     * @param preparedCallRef digest of the exact prepared call being dispatched
     * @param sourceToolCallId original provider Tool-call identity
     * @param toolBindingId exact registered Tool binding identity
     * @param deadline effective absolute deadline for this attempt, aligned to microseconds
     * @throws IllegalArgumentException if the actor is not a service or an identity or deadline is invalid
     */
    public TrustedRefundAttempt {
        Objects.requireNonNull(executor, "executor");
        Objects.requireNonNull(invocation, "invocation");
        Objects.requireNonNull(credential, "credential");
        Objects.requireNonNull(budget, "budget");
        WireScalars.microInstant(deadline);
        if (executor.kind() != ActorRef.Kind.SERVICE) {
            throw new IllegalArgumentException("Execution requires a service actor");
        }
        runtimeAttestationRef = WireScalars.digest(runtimeAttestationRef, "runtimeAttestationRef");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        sourceToolCallId = WireScalars.unicode(sourceToolCallId, "sourceToolCallId", 512);
        toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
    }

    @Override
    public String toString() {
        return "TrustedRefundAttempt[redacted]";
    }
}
