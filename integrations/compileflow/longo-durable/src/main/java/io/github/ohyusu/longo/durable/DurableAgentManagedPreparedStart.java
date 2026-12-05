package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.child.DurableChildContinuation;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority;
import io.github.ohyusu.longo.durable.context.DurableContextContinuation;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact initial roots of the fixed Managed graph in one original Session Run.
 * The caller retains the foreground and each enabled controller reference with admission.
 * Disabled controllers have no origin or evidence root. Controller origins are derived from
 * the one retained Run, foreground frame and deadline, then compared with the complete original
 * LOAD evidence before native input is returned. This value grants no execution eligibility.
 * @hidden
 */
public record DurableAgentManagedPreparedStart(
        @JsonProperty(required = true) int schemaVersion,
        @JsonProperty(required = true) DurableAgentPreparedStart foreground,
        @JsonProperty(required = true) Instant controllerDeadline,
        @JsonProperty(required = true) Optional<DurableContextContinuation> context,
        @JsonProperty(required = true) Optional<DurableChildContinuation> child) {
    public DurableAgentManagedPreparedStart {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Managed preparation schema");
        Objects.requireNonNull(foreground, "foreground");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(child, "child");
        requireDeadline(foreground.acceptedAt(), foreground.deadline(), controllerDeadline);
        if (controllerDeadline.getNano() % 1_000_000 != 0)
            throw new IllegalArgumentException("Managed deadline requires whole milliseconds");
        if (context.isEmpty() && child.isEmpty())
            throw new IllegalArgumentException("Managed preparation requires an enabled controller");
        context.ifPresent(value -> requireInitial(foreground, value.runId(), value.route()));
        child.ifPresent(value -> requireInitial(foreground, value.runId(), value.route()));
    }

    /** Exact origin of the enabled Context branch; no origin exists for a disabled branch. */
    public DurableContextControllerAuthority.Origin contextOrigin() {
        context.orElseThrow(() -> new IllegalStateException("Context branch is disabled"));
        return new DurableContextControllerAuthority.Origin(1, foreground.runId().value(),
                foreground.continuation().frameRef(), controllerDeadline);
    }

    /** Exact origin of the enabled Child branch; no origin exists for a disabled branch. */
    public DurableChildControllerAuthority.Origin childOrigin() {
        child.orElseThrow(() -> new IllegalStateException("Child branch is disabled"));
        return new DurableChildControllerAuthority.Origin(1, foreground.runId().value(),
                foreground.continuation().frameRef(), controllerDeadline);
    }

    private static void requireInitial(DurableAgentPreparedStart foreground, String runId, String route) {
        if (!foreground.runId().value().equals(runId) || !"LOAD".equals(route))
            throw new IllegalArgumentException("Controller must start in its original foreground Run");
    }

    static void requireDeadline(Instant acceptedAt, Instant deadline, Instant controllerDeadline) {
        Objects.requireNonNull(acceptedAt, "acceptedAt");
        WireScalars.microInstant(Objects.requireNonNull(controllerDeadline, "controllerDeadline"));
        if (!controllerDeadline.isAfter(acceptedAt) || (deadline != null && controllerDeadline.isAfter(deadline)))
            throw new IllegalArgumentException("Controller deadline must follow admission without extending the original deadline");
    }
}
