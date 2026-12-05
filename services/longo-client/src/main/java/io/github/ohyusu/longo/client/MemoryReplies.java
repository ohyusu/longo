package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.MemorySourceBinding;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.util.HashSet;

/** Exact result association, shared by both clients; no retry or acceptance authority. */
final class MemoryReplies {
    private MemoryReplies() {}

    static boolean matches(CommandIntentInput input, CommandReceipt receipt) {
        if (input instanceof CommandIntentInput.ContributeMemory contribute) {
            if (!(receipt.result() instanceof CommandReceipt.MemoryClaimCommitted result)) return false;
            var request = contribute.request();
            var claim = result.claim();
            if (!result.sessionRef().equals(contribute.target())
                    || !claim.version().claim().scope().equals(request.scope())
                    || !claim.contribution().equals(receipt.commandRef())
                    || claim.kind() != request.kind() || !claim.text().equals(request.text())
                    || !claim.validFrom().equals(request.validFrom()) || !claim.validUntil().equals(request.validUntil())
                    || !new HashSet<>(claim.sources().stream().map(MemorySourceBinding::source).toList())
                        .equals(new HashSet<>(request.sources()))) return false;
            return request.expected().map(expected -> claim.version().claim().equals(expected.claim())
                    && claim.version().revision() - expected.revision() == 1)
                    .orElseGet(() -> claim.version().revision() == 1
                            && claim.version().claim().firstContribution().equals(receipt.commandRef()));
        }
        if (input instanceof CommandIntentInput.RevokeMemorySource revoke) {
            if (!(receipt.result() instanceof CommandReceipt.MemorySourceRevoked result)) return false;
            return result.sessionRef().equals(revoke.target()) && result.memoryScope().equals(revoke.request().scope())
                    && result.source().equals(revoke.request().source())
                    && result.sourceRevision() - revoke.request().expectedSourceRevision() == 1;
        }
        return false;
    }
}
