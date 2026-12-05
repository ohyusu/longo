package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.util.*;

/** Exact first-party Host target. This value grants no permission and performs no I/O. @hidden */
public final class PostgresChildTarget {
    final PostgresSessionAuthority authority;
    final TrustedOwner owner;
    final ParentScopeRef parent;
    final CommandIntentInput.CreateRequest creation;
    final RunLimits limits;
    final UpdateSessionRequest initialUpdate;
    final CanonicalMaterial descriptor;
    private final ChildTargetRef ref;

    public PostgresChildTarget(String targetId, PostgresSessionAuthority authority, TrustedOwner owner,
            ParentScopeRef parent, CreateSessionRequest creation, RunLimits limits) {
        this.authority = Objects.requireNonNull(authority);
        this.owner = Objects.requireNonNull(owner);
        this.parent = Objects.requireNonNull(parent);
        this.limits = Objects.requireNonNull(limits);
        Objects.requireNonNull(creation);
        if (creation.releaseRef().isEmpty()) throw new IllegalArgumentException("Child target requires an exact Release");
        this.creation = new CommandIntentInput.CreateRequest(creation.releaseRef(),
                creation.requiredGuarantees().map(v -> v.stream().map(g -> new CommandIntentInput.RequiredGuarantee(g.id(),g.version())).toList()),
                creation.requestedLimits().map(v -> new CommandIntentInput.RequestedLimits(v.maxAcceptedTurns(),v.maxQueuedTurns(),v.maxInputBytesPerCommand())));
        var profile = authority.childTargetProfile(this.creation);
        var session = profile.value().limits().session();
        if (!(profile.value().execution() instanceof EffectiveProfile.PgExecution)
                || !profile.value().execution().actions().contains(EffectiveProfile.Action.UPDATE_SESSION)
                || session.maxSessionUpdates() < 1 || session.maxChildSessions() != 0 || session.maxChildGoals() != 0
                || profile.value().limits().memory().isPresent() || profile.value().limits().context().isPresent())
            throw new IllegalArgumentException("Child target requires an independent non-child, source-free configuration authority");
        initialUpdate = initialUpdate(limits);
        var input = new CommandIntentInput.CreateSession(parent.value(), owner.actor(), this.creation, Optional.empty());
        var fields = new LinkedHashMap<String,Object>();
        fields.put("schema", "cfa.pg-child-target/1"); fields.put("targetId", targetId);
        fields.put("transactionDomainRef", authority.childDomain()); fields.put("parentScope", parent.value());
        fields.put("ownerBindingRef", owner.ownerBindingRef()); fields.put("createIntentRef", CommandIntentCodec.encode(input).digest());
        fields.put("profileRef", profile.digest()); fields.put("runLimits", SessionConfigurationCodec.limits(limits));
        descriptor = InternalMaterialCodec.encode(fields, 1_048_576);
        ref = new ChildTargetRef(targetId, descriptor.digest());
    }
    static UpdateSessionRequest initialUpdate(RunLimits limits) {
        Objects.requireNonNull(limits, "limits");
        var update = new UpdateSessionRequest(0, OptionalLong.of(limits.maxProviderTurns()), OptionalLong.of(limits.maxToolCalls()),
                OptionalLong.of(limits.maxOutputCharacters()), OptionalLong.of(limits.maxInputMessages()), Set.of());
        RunLimits representable = update.apply(RunLimits.defaults(), RunLimits.defaults());
        if (!SessionConfigurationCodec.limits(limits).equals(SessionConfigurationCodec.limits(representable)))
            throw new IllegalArgumentException("Child limits cannot be represented by the original Session update contract");
        return update;
    }
    public ChildTargetRef ref() { return ref; }
    public byte[] descriptorBytes() { return descriptor.bytes(); }
    void requireCurrent(boolean create) {
        owner.require(TrustedOwner.Action.READ); owner.require(TrustedOwner.Action.SUBMIT);
        if (create) { owner.require(TrustedOwner.Action.CREATE_SESSION); owner.require(TrustedOwner.Action.UPDATE_SESSION); }
    }
    @Override public String toString() { return "PostgresChildTarget[redacted]"; }
}
