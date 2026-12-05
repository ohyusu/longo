package io.github.ohyusu.longo.api.session;

import java.util.concurrent.CompletionStage;

/**
 * Borrowed asynchronous Session access. Explicit original scope/key exist before every command send.
 */
public interface SessionAccess {
    /**
     * Reads the configured authority's currently accessible creation scope and profile offers.
     *
     * <p>The observation does not reserve a key or grant future admission permission.</p>
     *
     * @return stage yielding the parent-scope observation
     */
    CompletionStage<ParentScopeView> creationScope();

    /**
     * Sends a creation intent using a scope and command key selected before the send.
     *
     * <p>An accepted reply identifies the original admission receipt. Unconfirmed
     * acceptance must retain this same lookup identity; it is not proof of rejection
     * or permission to invent a replacement key.</p>
     *
     * @param scope complete previously obtained creation scope
     * @param request exact Session creation intent
     * @param key original caller-selected key within that scope
     * @return stage classifying this exchange's admission knowledge
     */
    CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope,
            CreateSessionRequest request, CommandKey key);

    /**
     * Derives one Session from an exact history selection in the original parent creation-key domain.
     * The default implementation fails asynchronously when this authority does not support forks.
     *
     * @param scope complete original parent creation scope
     * @param request exact source-history selection and target Session creation intent
     * @param key caller-selected original key in that parent scope
     * @return stage classifying admission of the original fork command; unsupported access fails the stage
     */
    default CompletionStage<CommandReply<CommandReceipt.SessionForked>> forkSession(ParentScopeRef scope,
            ForkSessionRequest request, CommandKey key) {
        return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException("Session forks are not supported"));
    }

    /**
     * Reads the original creation command by its preserved scope and key.
     *
     * <p>Absence is relative to the returned cut and coverage, not a statement about
     * all later admissions.</p>
     *
     * @param lookup original creation-command lookup identity
     * @return stage yielding the lookup observation
     */
    CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup);

    /**
     * Obtains a borrowed handle for an exact Session identity.
     *
     * <p>The handle itself proves neither existence nor current permission.</p>
     *
     * @param ref complete Session identity
     * @return locally detachable Session handle
     */
    SessionHandle session(SessionRef ref);
}
