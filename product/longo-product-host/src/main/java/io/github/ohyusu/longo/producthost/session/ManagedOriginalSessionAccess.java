package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.service.ManagedDomain;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Only original creation reads from the exact already assembled Managed authority. No HTTP or owner is created. */
final class ManagedOriginalSessionAccess implements SessionAccess {
    private final ScopeContext source;
    private final String executionScope;
    private final TrustedOwner owner;
    private final Runnable currentRegistration;
    private volatile ManagedDomain.OriginalCreationLookup lookup;

    ManagedOriginalSessionAccess(ScopeContext source, String executionScope, TrustedOwner owner, Runnable currentRegistration) {
        this.source = Objects.requireNonNull(source); this.executionScope = Objects.requireNonNull(executionScope);
        this.owner = Objects.requireNonNull(owner); this.currentRegistration = Objects.requireNonNull(currentRegistration);
    }

    synchronized void bind(ManagedDomain.OriginalSessionSource original) {
        Objects.requireNonNull(original);
        if (lookup != null || !source.equals(original.source()) || !executionScope.equals(original.executionScope()))
            throw new IllegalStateException("Original Managed Session source differs or is already bound");
        currentRegistration.run(); owner.require(TrustedOwner.Action.READ);
        lookup = original.lookup();
    }

    @Override public CompletionStage<CommandLookup> creationCommand(CommandLookupRef original) {
        try {
            currentRegistration.run(); owner.require(TrustedOwner.Action.READ);
            var current = lookup;
            if (current == null) throw new IllegalStateException("Original Managed Session authority is not assembled");
            var result = Objects.requireNonNull(current.read(owner, Objects.requireNonNull(original)));
            if (!original.scope().equals(result.scope())) throw new IllegalStateException("Original creation scope differs");
            result.commandView().ifPresent(view -> {
                if (view.receipt().kind() != CommandReceipt.Kind.CREATE_SESSION)
                    throw new IllegalStateException("Managed Workspace owned resources require their original CREATE");
            });
            return CompletableFuture.completedFuture(result);
        } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    @Override public CompletionStage<ParentScopeView> creationScope() { return denied(); }
    @Override public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(
            ParentScopeRef scope, CreateSessionRequest request, CommandKey key) { return denied(); }
    @Override public SessionHandle session(SessionRef ref) { throw new UnsupportedOperationException("Original creation lookup only"); }
    private static <T> CompletionStage<T> denied() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Original creation lookup only"));
    }
}
