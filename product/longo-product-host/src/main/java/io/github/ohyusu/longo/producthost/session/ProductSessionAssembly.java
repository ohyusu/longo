package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Optional;

/** Trusted Product assembly. Borrows its original access and store; creates no owner, listener or database. @hidden */
public final class ProductSessionAssembly {
    public enum Mode { MANAGED, EPHEMERAL_DEVELOPMENT }
    @FunctionalInterface public interface CurrentResourceAccess {
        void requireSubmit(SessionRef session);
        /** A creation waiting for a slot has no published workspace to authorize for submission. */
        default void requireQueueRead(SessionRef session) { requireSubmit(session); }
    }
    @FunctionalInterface interface CreationAccepted {
        void accepted(CommandLookupRef lookup, SessionRef session, CommandReceipt.Kind kind);
    }
    private final SessionAccess access;
    private final CommandIntentInput.IntentActor actor;
    private final Optional<String> release;
    private final ProductResourceStore catalog;
    private final CurrentResourceAccess resources;
    private final Mode mode;
    private final CreationAccepted creationAccepted;

    private ProductSessionAssembly(SessionAccess access, CommandIntentInput.IntentActor actor, Optional<String> release,
            ProductResourceStore catalog, CurrentResourceAccess resources, Mode mode) {
        this(access, actor, release, catalog, resources, mode, (lookup, session, kind) -> {});
    }
    private ProductSessionAssembly(SessionAccess access, CommandIntentInput.IntentActor actor, Optional<String> release,
            ProductResourceStore catalog, CurrentResourceAccess resources, Mode mode, CreationAccepted creationAccepted) {
        this.access = Objects.requireNonNull(access); this.actor = Objects.requireNonNull(actor);
        this.release = release.map(value -> WireScalars.digest(value, "releaseRef"));
        this.catalog = Objects.requireNonNull(catalog); this.resources = Objects.requireNonNull(resources); this.mode = mode;
        this.creationAccepted = Objects.requireNonNull(creationAccepted);
    }
    /** Pass the already configured AgentClient as SessionAccess; this factory opens no network or execution owner. */
    public static ProductSessionAssembly managed(SessionAccess access, CommandIntentInput.IntentActor actor, String fixedRelease,
            ProductResourceStore catalog, CurrentResourceAccess resources) {
        return new ProductSessionAssembly(access, actor, Optional.of(fixedRelease), catalog, resources, Mode.MANAGED);
    }
    /** Explicit owner-lifetime development only. Reopening the Product catalog does not restore the Local owner. */
    public static ProductSessionAssembly ephemeralDevelopment(SessionAccess access, CommandIntentInput.IntentActor actor,
            ProductResourceStore catalog, CurrentResourceAccess resources) {
        return new ProductSessionAssembly(access, actor, Optional.empty(), catalog, resources, Mode.EPHEMERAL_DEVELOPMENT);
    }
    public CreateSessionRequest defaultCreationRequest() { return CreateSessionRequest.of(release, Optional.empty(), Optional.empty()); }
    public Mode mode() { return mode; }
    SessionAccess access() { return access; }
    CommandIntentInput.IntentActor actor() { return actor; }
    ProductResourceStore catalog() { return catalog; }
    CurrentResourceAccess resources() { return resources; }
    ProductSessionAssembly withCreationAccepted(CreationAccepted listener) {
        return new ProductSessionAssembly(access, actor, release, catalog, resources, mode, listener);
    }
    void creationAccepted(CommandLookupRef lookup, CommandReceipt receipt) {
        if (receipt.result() instanceof CommandReceipt.SessionCreated created)
            creationAccepted.accepted(lookup, created.sessionRef(), receipt.kind());
        else if (receipt.result() instanceof CommandReceipt.SessionForked forked)
            creationAccepted.accepted(lookup, forked.sessionRef(), receipt.kind());
    }
    void requireRelease(CreateSessionRequest request) {
        if (!request.releaseRef().equals(release)) throw new IllegalArgumentException("product.creation-release-mismatch");
    }
}
