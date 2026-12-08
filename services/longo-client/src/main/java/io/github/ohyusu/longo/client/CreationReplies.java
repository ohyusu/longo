package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.ForkSessionRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.ForkCodec;
import java.util.List;

/** Associates the assigned target profile and any fork history with the original creation request. */
final class CreationReplies {
    private CreationReplies() {}

    static boolean matches(ForkSessionRequest request, CommandReceipt receipt) {
        return receipt.result() instanceof CommandReceipt.SessionForked result
                && result.source().source().equals(request.source())
                && result.source().selection().equals(request.selection())
                && matchesProfile(ForkCodec.creation(request.target()), receipt);
    }

    static boolean matchesProfile(CommandIntentInput.CreateRequest request, CommandReceipt receipt) {
        var profile = receipt.effectiveProfile().value();
        for (var required : request.requiredGuarantees().orElse(List.of())) {
            if (!profile.guarantees().contains(GuaranteeRef.of(required.id(), required.version()))) return false;
        }
        var limits = profile.limits().session();
        return request.requestedLimits().map(bounds ->
                limits.maxAcceptedTurns() <= bounds.maxAcceptedTurns().orElse(Long.MAX_VALUE)
                && limits.maxQueuedTurns() <= bounds.maxQueuedTurns().orElse(Long.MAX_VALUE)
                && limits.maxInputBytesPerCommand() <= bounds.maxInputBytesPerCommand().orElse(Long.MAX_VALUE))
                .orElse(true);
    }
}
