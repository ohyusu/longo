package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.github.ohyusu.longo.example.managed.ManagedConfiguration.*;

/**
 * Process-lifetime current grants; activating a changed configuration requires a new process.
 */
final class ManagedAuth {
    private final Map<String, SessionPrincipal> business = new HashMap<>();
    private final Map<String, ManagementPrincipal> management = new HashMap<>();
    private final Map<IntentActor, SessionPrincipal> actors = new HashMap<>();
    private final Set<IntentActor> approvers = new HashSet<>();

    ManagedAuth(ManagedConfiguration config) throws IOException {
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
        if (config.application.equals("read")
                && (!approvers.isEmpty()
                || actors
                    .values()
                    .stream()
                    .anyMatch(value -> value.permissions().contains(SessionPrincipal.Permission.RESPOND)))) {
            throw invalid();
        }
    }

    SessionRequestAuthenticator business() {
        return credential -> Optional.ofNullable(business.get(token(credential)));
    }

    ManagementRequestAuthenticator management() {
        return credential -> Optional.ofNullable(management.get(token(credential)));
    }

    ControlAuthorization controls() {
        return (actor, owner, action) -> {
            SessionPrincipal principal = actors.get(actor);
            return principal != null && principal.ownerBindingRef().equals(owner)
                    && principal.permissions().contains(SessionPrincipal.Permission.valueOf(action.name()));
        };
    }

    InteractionAuthorization interactions() {
        // Explicit domain-wide approver grant; never derives the Session owner's binding.
        return (actor, interaction, action) -> approvers.contains(actor);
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
