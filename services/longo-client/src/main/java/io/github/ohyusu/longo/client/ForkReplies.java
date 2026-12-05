package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.ForkSessionRequest;

/** Exact source/selection association only; transport and authority checks remain at their original boundaries. */
final class ForkReplies {
    private ForkReplies() {}
    static boolean matches(ForkSessionRequest request, CommandReceipt receipt) {
        return receipt.result() instanceof CommandReceipt.SessionForked result
                && result.source().source().equals(request.source()) && result.source().selection().equals(request.selection());
    }
}
