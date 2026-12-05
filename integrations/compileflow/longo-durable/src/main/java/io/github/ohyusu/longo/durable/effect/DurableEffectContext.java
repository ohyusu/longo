package io.github.ohyusu.longo.durable.effect;

import io.github.ohyusu.longo.api.wire.WireScalars;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Stable identity, bounded timing, and first-party evidence for one Durable Effect attempt.
 *
 * @param effectId the stable Effect occurrence identity
 * @param deadline the latest admitted invocation time bound
 * @param invocationAuthority the actual CF invocation authority, when present
 * @param preparedCallRef the optional digest reference to the frozen PreparedCall
 */
public record DurableEffectContext(String effectId, Instant deadline, Optional<EffectInvocation> invocationAuthority,
        Optional<String> preparedCallRef) {
    /**
     * Creates an Effect context without invocation authority or prepared-call evidence.
     *
     * @param effectId the stable Effect occurrence identity
     * @param deadline the invocation time bound
     */
    public DurableEffectContext(String effectId, Instant deadline) {
        this(effectId, deadline, Optional.empty(), Optional.empty());
    }

    /**
     * Validates the Effect identity and its attached invocation and preparation evidence.
     *
     * @param effectId the non-blank Effect identity, at most 512 characters
     * @param deadline the invocation time bound
     * @param invocationAuthority the optional CF authority for this same Effect
     * @param preparedCallRef the optional frozen PreparedCall digest reference
     */
    public DurableEffectContext {
        effectId = text(effectId, "effectId", 512);
        deadline = Objects.requireNonNull(deadline, "deadline");
        invocationAuthority = Objects.requireNonNull(invocationAuthority, "invocationAuthority");
        preparedCallRef = Objects.requireNonNull(preparedCallRef, "preparedCallRef");
        preparedCallRef.ifPresent(ref -> WireScalars.digest(ref, "preparedCallRef"));
        if (invocationAuthority.isPresent() && !effectId.equals(invocationAuthority.orElseThrow().effectId())) {
            throw new IllegalArgumentException("Invocation authority belongs to another Effect");
        }
    }

    /**
     * Captures only real CF facts available in the admitted first-party invocation stack.
     *
     * @param effectId the stable Effect occurrence identity
     * @param deadline the invocation time bound
     * @param preparedCallRef the optional frozen PreparedCall digest reference
     * @return a context carrying the current CF invocation authority, when available
     */
    public static DurableEffectContext capture(String effectId, Instant deadline, Optional<String> preparedCallRef) {
        return new DurableEffectContext(effectId, deadline, EffectInvocation.current(), preparedCallRef);
    }

    /**
     * Uses the stable Effect occurrence identity as the external idempotency key.
     *
     * @return the unchanged Effect identity
     */
    public String idempotencyKey() {
        return effectId;
    }

    private static String text(String value, String name, int maximum) {
        String checked = Objects.requireNonNull(value, name);
        if (checked.isBlank() || checked.length() > maximum) {
            throw new IllegalArgumentException(name + " must be non-blank and bounded");
        }
        return checked;
    }
}
