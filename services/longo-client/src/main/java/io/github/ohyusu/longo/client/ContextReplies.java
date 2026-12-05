package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;

/** Request/result association in addition to the independently verified original intent fingerprint. */
final class ContextReplies {
    private ContextReplies() {}
    static boolean matches(CommandIntentInput input,CommandReceipt receipt) {
        if(input instanceof CommandIntentInput.PrepareContext prepare) {
            if(!(receipt.result() instanceof CommandReceipt.ContextWorkAccepted result)) return false;
            var request=prepare.request();
            return result.originTurn().equals(request.originTurn()) && result.originTurn().sessionRef().equals(prepare.target())
                    && result.kind()==request.kind() && result.expectedContextRevision()==request.expectedContextRevision()
                    && result.expectedHistoryHead()==request.expectedHistoryHead();
        }
        if(input instanceof CommandIntentInput.CancelContextWork cancel)
            return receipt.result() instanceof CommandReceipt.ContextWorkTargeted result
                    && result.sessionRef().equals(cancel.target()) && result.preparation().equals(cancel.preparation());
        return false;
    }
}
