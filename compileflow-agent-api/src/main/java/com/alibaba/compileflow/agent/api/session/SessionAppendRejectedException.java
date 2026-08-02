package com.alibaba.compileflow.agent.api.session;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/**
 * A session store rejected an append before committing any entry.
 *
 * <p>Stores must use this exception only when they can prove that the append
 * did not mutate the session. Ambiguous transport or persistence failures must
 * remain ordinary failures so the runtime preserves an unknown outcome.
 */
public final class SessionAppendRejectedException extends RuntimeException {

    private final String reasonCode;

    public SessionAppendRejectedException(
            String reasonCode, String message) {
        super(AgentApiValues.requireText(message, "message", 2_048));
        this.reasonCode = AgentApiValues.requireText(
                reasonCode, "reasonCode", 128);
    }

    public String reasonCode() {
        return reasonCode;
    }
}
