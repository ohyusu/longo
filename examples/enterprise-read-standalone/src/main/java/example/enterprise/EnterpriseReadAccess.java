package example.enterprise;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.service.application.ManagedApplicationAccess;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Controlled enterprise authority fixture. A real host delegates these methods to its existing identity and policy system. */
public final class EnterpriseReadAccess implements ManagedApplicationAccess {
    public static final IntentActor ALICE = new IntentActor("enterprise-idp", "alice", ActorKind.HUMAN);
    public static final String OWNER = "sha256:" + "b".repeat(64);
    public static final TargetResource REPORT = new TargetResource("reports-api", "merchant-a", "report-agent",
            "merchant-account", "analytics", "REPORT", "daily-sales");
    public final AtomicReference<String> currentToken = new AtomicReference<>("fixture-token-v1");
    public final AtomicBoolean resourceAllowed = new AtomicBoolean(true);
    public final AtomicBoolean businessReadAllowed = new AtomicBoolean(true);

    public Optional<SessionPrincipal> authenticate(String token) {
        if (currentToken.get().equals(token)) return currentOwner(ALICE, OWNER);
        if ("fixture-bob".equals(token)) return Optional.of(new SessionPrincipal("merchant-a", "report-agent",
                new IntentActor("enterprise-idp", "bob", ActorKind.HUMAN), "sha256:" + "c".repeat(64), Set.of(SessionPrincipal.Permission.READ)));
        return Optional.empty();
    }

    public Optional<SessionPrincipal> currentOwner(IntentActor actor, String originalOwner) {
        if (!ALICE.equals(actor) || !OWNER.equals(originalOwner)) return Optional.empty();
        Set<SessionPrincipal.Permission> permissions = businessReadAllowed.get()
                ? Set.of(SessionPrincipal.Permission.CREATE_SESSION, SessionPrincipal.Permission.SUBMIT,
                        SessionPrincipal.Permission.READ, SessionPrincipal.Permission.CLOSE_NEW_WORK)
                : Set.of(SessionPrincipal.Permission.CREATE_SESSION, SessionPrincipal.Permission.SUBMIT);
        return Optional.of(new SessionPrincipal("merchant-a", "report-agent", ALICE, OWNER, permissions));
    }

    public boolean permitsRead(SessionPrincipal owner, TargetResource resource) {
        return owner.actor().equals(ALICE) && owner.ownerBindingRef().equals(OWNER)
                && resourceAllowed.get() && REPORT.equals(resource);
    }
}
