package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.github.ohyusu.longo.service.application.ApplicationConfiguration.*;

/**
 * Explicit configured grants or a borrowed enterprise authority. The configured form is process-lifetime;
 * the enterprise form performs a fresh identity/permission lookup for every decision.
 */
final class ApplicationAuth {
    private final Map<String, SessionPrincipal> business = new HashMap<>();
    private final Map<String, ManagementPrincipal> management = new HashMap<>();
    private final Map<IntentActor, SessionPrincipal> actors = new HashMap<>();
    private final Set<IntentActor> approvers = new HashSet<>();
    private final ManagedApplicationAccess external;
    private final String tenant;
    private final String application;

    ApplicationAuth(io.github.ohyusu.longo.durable.material.ScopeContext scope, ManagedApplicationAccess external) {
        this.external = Objects.requireNonNull(external);
        this.tenant = Objects.requireNonNull(scope).tenantId();
        this.application = scope.applicationId();
    }

    ApplicationAuth(ApplicationConfiguration config) throws IOException { this(config, null); }

    ApplicationAuth(ApplicationConfiguration config, ManagedApplicationAccess external) throws IOException {
        this.external = external;
        this.tenant = config.scope.tenantId();
        this.application = config.scope.applicationId();
        if (external != null) {
            // A configured token map must never silently shadow an enterprise authority.
            if (config.fields.containsKey("auth")) throw invalid();
            return;
        }
        if (!config.fields.containsKey("auth")) throw invalid();
        var auth = object(config.fields.get("auth"), Set.of("business", "management", "approvers"), Set.of());
        Set<String> allTokens = new HashSet<>();
        for (RawJsonValue element : array(auth.get("business"), 1, 256)) {
            var value = object(element, Set.of("actor", "ownerBindingRef", "permissions", "tokens"), Set.of());
            Set<SessionPrincipal.Permission> permissions = new HashSet<>();
            for (String name : strings(value.get("permissions"))) {
                if (!permissions.add(SessionPrincipal.Permission.valueOf(name))) {
                    throw invalid();
                }
            }
            var principal = new SessionPrincipal(config.scope.tenantId(), config.scope.applicationId(),
                    actor(value.get("actor")), text(value, "ownerBindingRef"), permissions);
            if (actors.putIfAbsent(principal.actor(), principal) != null) {
                throw invalid();
            }
            for (RawJsonValue token : array(value.get("tokens"), 1, 8)) {
                String hash = token(config.secret(token));
                if (!allTokens.add(hash)) {
                    throw invalid();
                }
                business.put(hash, principal);
            }
        }
        for (RawJsonValue element : array(auth.get("management"), 0, 64)) {
            var value = object(element, Set.of("actor", "permissions", "tokens"), Set.of());
            Set<ManagementPrincipal.Permission> permissions = new HashSet<>();
            for (String name : strings(value.get("permissions"))) {
                if (!permissions.add(ManagementPrincipal.Permission.valueOf(name))) {
                    throw invalid();
                }
            }
            var principal = new ManagementPrincipal(config.scope.tenantId(), config.scope.applicationId(),
                    actor(value.get("actor")), permissions);
            for (RawJsonValue token : array(value.get("tokens"), 1, 8)) {
                String hash = token(config.secret(token));
                if (!allTokens.add(hash)) {
                    throw invalid();
                }
                management.put(hash, principal);
            }
        }
        for (RawJsonValue element : array(auth.get("approvers"), 0, 256)) {
            IntentActor actor = actor(element);
            SessionPrincipal principal = actors.get(actor);
            if (principal == null
                    || !principal
                .permissions()
                .containsAll(Set.of(SessionPrincipal.Permission.RESPOND, SessionPrincipal.Permission.READ))
                    || !approvers.add(actor)) {
                throw invalid();
            }
        }
        if ((!approvers.isEmpty()
                || actors
                    .values()
                    .stream()
                    .anyMatch(value -> value.permissions().contains(SessionPrincipal.Permission.RESPOND)))) {
            throw invalid();
        }
    }

    SessionRequestAuthenticator business() {
        return credential -> external == null ? Optional.ofNullable(business.get(token(credential)))
                : Objects.requireNonNull(external.authenticate(credential)).filter(this::inDomain);
    }

    ManagementRequestAuthenticator management() {
        return credential -> external == null ? Optional.ofNullable(management.get(token(credential)))
                : Objects.requireNonNull(external.authenticateManagement(credential))
                    .filter(value -> tenant.equals(value.tenant()) && application.equals(value.application()));
    }

    ControlAuthorization controls() {
        return (actor, owner, action) -> {
            return currentOwner(actor, owner)
                    .map(principal -> principal.permissions().contains(SessionPrincipal.Permission.valueOf(action.name())))
                    .orElse(false);
        };
    }

    MemoryAuthorization memory() {
        return (actor, owner, access) -> {
            return currentOwner(actor, owner)
                    .map(principal -> principal.permissions().contains(SessionPrincipal.Permission.valueOf(access.name())))
                    .orElse(false);
        };
    }

    io.github.ohyusu.longo.durable.postgres.PostgresSessionChildren.ChildAuthorization children() {
        return (actor, owner, action) -> {
            return currentOwner(actor, owner)
                    .map(principal -> principal.permissions().contains(SessionPrincipal.Permission.valueOf(action.name())))
                    .orElse(false);
        };
    }

    /** The declaration identifies an existing actor; current configured grants remain authoritative. */
    TrustedOwner childOwner(IntentActor actor) {
        Objects.requireNonNull(actor);
        SessionPrincipal principal = external == null ? actors.get(actor)
                : Objects.requireNonNull(external.childOwner(actor)).filter(this::inDomain)
                    .filter(value -> value.actor().equals(actor)).orElse(null);
        if (principal == null) throw invalid();
        return new TrustedOwner(principal.actor(), principal.ownerBindingRef(), action ->
                currentOwner(actor, principal.ownerBindingRef())
                    .map(now -> now.permissions().contains(SessionPrincipal.Permission.valueOf(action.name())))
                    .orElse(false));
    }

    InteractionAuthorization interactions() {
        // Explicit domain-wide approver grant; never derives the Session owner's binding.
        return (actor, interaction, action) -> approvers.contains(actor);
    }

    Optional<SessionPrincipal> currentOwner(IntentActor actor, String ownerBindingRef) {
        Objects.requireNonNull(actor); Objects.requireNonNull(ownerBindingRef);
        Optional<SessionPrincipal> resolved = external == null ? Optional.ofNullable(actors.get(actor))
                : Objects.requireNonNull(external.currentOwner(actor, ownerBindingRef));
        return resolved.filter(this::inDomain).filter(value -> value.actor().equals(actor)
                && value.ownerBindingRef().equals(ownerBindingRef));
    }

    boolean permitsRead(IntentActor actor, String ownerBindingRef,
            io.github.ohyusu.longo.durable.material.TargetResource resource) {
        if (external == null || !tenant.equals(resource.tenantId()) || !application.equals(resource.applicationId()))
            return false;
        return currentOwner(actor, ownerBindingRef)
                .filter(value -> value.permissions().contains(SessionPrincipal.Permission.READ))
                .map(value -> external.permitsRead(value, resource)).orElse(false);
    }

    private boolean inDomain(SessionPrincipal value) {
        return tenant.equals(value.tenant()) && application.equals(value.application());
    }

    private static String token(String value) {
        if (value == null || value.length() > 8192) {
            return "";
        }
        return EvidenceDigests.sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> strings(RawJsonValue input) {
        return array(input, 1, 16).stream().map(value -> {
            if (!(value instanceof RawJsonValue.StringValue string)) {
                throw invalid();
            }
            return string.value();
        }).toList();
    }
}
