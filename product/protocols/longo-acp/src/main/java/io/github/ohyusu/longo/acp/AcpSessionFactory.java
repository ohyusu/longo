package io.github.ohyusu.longo.acp;

import io.github.ohyusu.longo.api.session.CommandKey;

/** Host policy and ownership boundary. It never derives authority from client workspace text. */
@FunctionalInterface
public interface AcpSessionFactory {
    /**
     * Authorizes the workspace and binds one newly created common Session.
     * The key is generated before this invocation and must be used unchanged for
     * CREATE_SESSION and any original-command lookup. An uncertain exchange must
     * never be replaced by another creation. Failed setup remains the Host's
     * cleanup responsibility; closing a returned binding must not close a shared app owner.
     */
    AcpSessionBinding open(AcpSessionRequest request, CommandKey creationKey);
}
