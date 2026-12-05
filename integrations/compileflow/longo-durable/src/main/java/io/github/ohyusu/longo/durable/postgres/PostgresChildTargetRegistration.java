package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CreateSessionRequest;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.util.Objects;
import java.util.Optional;

/** Pure trusted Host declaration; resolving borrows the same application's transaction authority. @hidden */
public record PostgresChildTargetRegistration(String targetId, EffectiveProfile profile, TrustedOwner owner,
        Optional<ParentScopeRef> parent, CreateSessionRequest creation, RunLimits limits) {
    public PostgresChildTargetRegistration {
        targetId = WireScalars.opaqueRef(targetId, "targetId");
        Objects.requireNonNull(profile); Objects.requireNonNull(owner); Objects.requireNonNull(parent);
        Objects.requireNonNull(creation); Objects.requireNonNull(limits);
        // The target validates complete representability against the original UPDATE contract.
        PostgresChildTarget.initialUpdate(limits);
    }

    /** Restores a target with its original authority-issued creation scope. */
    public PostgresChildTargetRegistration(String targetId, EffectiveProfile profile, TrustedOwner owner,
            ParentScopeRef parent, CreateSessionRequest creation, RunLimits limits) {
        this(targetId, profile, owner, Optional.of(Objects.requireNonNull(parent)), creation, limits);
    }

    /**
     * First boot only: allocate/read the current scope through the original authority during binding.
     * Retain the returned target descriptor's parentScope and use the explicit-scope constructor on
     * restart. A closed scope must not silently change an existing target's identity.
     */
    public PostgresChildTargetRegistration(String targetId, EffectiveProfile profile, TrustedOwner owner,
            CreateSessionRequest creation, RunLimits limits) {
        this(targetId, profile, owner, Optional.empty(), creation, limits);
    }

    public PostgresChildTarget resolve(PostgresDurableAgentApplication application) {
        var target = Objects.requireNonNull(application).childTargetAuthority(profile);
        var originalParent = parent.orElseGet(() -> ParentScopeRef.of(target.creationScope(owner).scope()));
        return new PostgresChildTarget(targetId, target, owner, originalParent, creation, limits);
    }
}
