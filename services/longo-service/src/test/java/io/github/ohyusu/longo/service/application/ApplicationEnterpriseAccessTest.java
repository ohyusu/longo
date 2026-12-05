package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.durable.session.MemoryAuthorization;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.http.SessionPrincipal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Current enterprise decisions must never become a process-lifetime grant snapshot. */
class ApplicationEnterpriseAccessTest {
    @TempDir Path directory;
    private static final String OWNER = "sha256:" + "b".repeat(64);
    private static final IntentActor ALICE = new IntentActor("enterprise-idp", "alice", ActorKind.HUMAN);
    private static final TargetResource REPORT = new TargetResource("reports", "tenant", "app",
            "merchant", "analytics", "REPORT", "daily-sales");

    @Test void tokenRotationKeepsOriginalOwnerAndDoesNotRetainOldCredential() throws Exception {
        var authority = new CurrentAccess();
        var auth = new ApplicationAuth(config(false), authority);
        var before = auth.business().authenticate("token-v1").orElseThrow();
        authority.token.set("token-v2");
        assertTrue(auth.business().authenticate("token-v1").isEmpty());
        var after = auth.business().authenticate("token-v2").orElseThrow();
        assertTrue(before.sameOwner(after));
        assertEquals(OWNER, after.ownerBindingRef());
        assertTrue(auth.memory().permits(ALICE, OWNER, MemoryAuthorization.Access.USE_MEMORY));
    }

    @Test void recoveryCallbacksAndRetainedChildOwnerReadCurrentPermissions() throws Exception {
        var authority = new CurrentAccess();
        var auth = new ApplicationAuth(config(false), authority);
        TrustedOwner child = auth.childOwner(ALICE);
        assertTrue(auth.controls().permits(ALICE, OWNER, TrustedOwner.Action.CANCEL_TURN));
        assertTrue(auth.memory().permits(ALICE, OWNER, MemoryAuthorization.Access.USE_MEMORY));
        assertDoesNotThrow(() -> child.require(TrustedOwner.Action.READ));
        authority.principal.set(principal(Set.of()));
        assertFalse(auth.controls().permits(ALICE, OWNER, TrustedOwner.Action.CANCEL_TURN));
        assertFalse(auth.memory().permits(ALICE, OWNER, MemoryAuthorization.Access.USE_MEMORY));
        assertThrows(SessionAuthorityException.class, () -> child.require(TrustedOwner.Action.READ));
        assertTrue(authority.ownerReads.get() >= 6);
    }

    @Test void enterpriseIdentityMustMatchWholeOriginalDomainActorAndOwner() throws Exception {
        var authority = new CurrentAccess();
        var auth = new ApplicationAuth(config(false), authority);
        for (SessionPrincipal wrong : List.of(
                new SessionPrincipal("other", "app", ALICE, OWNER, Set.of(SessionPrincipal.Permission.READ)),
                new SessionPrincipal("tenant", "other", ALICE, OWNER, Set.of(SessionPrincipal.Permission.READ)),
                new SessionPrincipal("tenant", "app", new IntentActor("other", "alice", ActorKind.HUMAN), OWNER,
                        Set.of(SessionPrincipal.Permission.READ)),
                new SessionPrincipal("tenant", "app", ALICE, "sha256:" + "c".repeat(64),
                        Set.of(SessionPrincipal.Permission.READ)))) {
            authority.principal.set(wrong);
            assertTrue(auth.currentOwner(ALICE, OWNER).isEmpty());
            assertFalse(auth.permitsRead(ALICE, OWNER, REPORT));
        }
        authority.principal.set(new SessionPrincipal("other", "app", ALICE, OWNER,
                Set.of(SessionPrincipal.Permission.READ)));
        assertTrue(auth.business().authenticate("token-v1").isEmpty());
    }

    @Test void currentReadGrantChecksExactResourceAndRevokesWithoutRebuildingTheApplication() throws Exception {
        var authority = new CurrentAccess();
        var auth = new ApplicationAuth(config(false), authority);
        assertTrue(auth.permitsRead(ALICE, OWNER, REPORT));
        for (TargetResource wrong : List.of(
                new TargetResource("reports", "other", "app", "merchant", "analytics", "REPORT", "daily-sales"),
                new TargetResource("reports", "tenant", "app", "merchant", "analytics", "REPORT", "private-sales"),
                new TargetResource("reports", "tenant", "app", "merchant", "analytics", "ORDER", "daily-sales"))) {
            assertFalse(auth.permitsRead(ALICE, OWNER, wrong));
        }
        authority.resource.set(false);
        assertFalse(auth.permitsRead(ALICE, OWNER, REPORT));
        authority.resource.set(true);
        authority.principal.set(principal(Set.of(SessionPrincipal.Permission.SUBMIT)));
        assertFalse(auth.permitsRead(ALICE, OWNER, REPORT));
    }

    @Test void absentEnterpriseResourceAndManagementMethodsRemainDenied() throws Exception {
        ManagedApplicationAccess minimal = new ManagedApplicationAccess() {
            public Optional<SessionPrincipal> authenticate(String token) { return Optional.of(principal(Set.of(SessionPrincipal.Permission.READ))); }
            public Optional<SessionPrincipal> currentOwner(IntentActor actor, String owner) { return authenticate(""); }
        };
        var auth = new ApplicationAuth(config(false), minimal);
        assertFalse(auth.permitsRead(ALICE, OWNER, REPORT));
        assertTrue(auth.management().authenticate("business-token").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> auth.childOwner(ALICE));
    }

    @Test void configurationCannotShadowEnterpriseAuthorityAndMissingAuthorityFails() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new ApplicationAuth(config(true), new CurrentAccess()));
        assertThrows(IllegalArgumentException.class, () -> new ApplicationAuth(config(false)));
    }

    @Test void unavailableAuthorityNeverFallsBackToAnEarlierSuccessfulDecision() throws Exception {
        var authority = new CurrentAccess();
        var auth = new ApplicationAuth(config(false), authority);
        assertTrue(auth.permitsRead(ALICE, OWNER, REPORT));
        authority.principal.set(null);
        assertTrue(auth.currentOwner(ALICE, OWNER).isEmpty());
        assertFalse(auth.permitsRead(ALICE, OWNER, REPORT));
    }

    @Test void explicitBusinessResourceKindSurvivesCanonicalReadAndSeparatesOrderIdentity() {
        var fields = Map.of("targetAuthorityId", "reports", "tenantId", "tenant", "applicationId", "app",
                "accountId", "merchant", "namespace", "analytics", "kind", "REPORT", "resourceId", "daily-sales");
        assertEquals(REPORT, TargetResource.read(InternalMaterialCodec.encode(fields, 4096).bytes()));
        assertNotEquals(REPORT, TargetResource.order("reports", "tenant", "app", "merchant", "analytics", "daily-sales"));
    }

    private static SessionPrincipal principal(Set<SessionPrincipal.Permission> permissions) {
        return new SessionPrincipal("tenant", "app", ALICE, OWNER, permissions);
    }

    private ApplicationConfiguration config(boolean staticAuth) throws Exception {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("schema", "cfa.managed-read-host/v1"); config.put("mode", "PREVIEW");
        config.put("scope", Map.of("authorityId", "authority", "tenantId", "tenant", "applicationId", "app"));
        config.put("executionScope", "enterprise-test"); config.put("defaultReleaseRef", "sha256:" + "a".repeat(64));
        for (String field : List.of("source", "inboxKey", "material", "listen")) config.put(field, Map.of());
        config.put("releases", List.of());
        if (staticAuth) config.put("auth", Map.of());
        Path file = Files.createTempFile(directory, "host-", ".json");
        Files.write(file, InternalMaterialCodec.encode(config, 65536).bytes());
        return new ApplicationConfiguration(file);
    }

    private static final class CurrentAccess implements ManagedApplicationAccess {
        final AtomicReference<String> token = new AtomicReference<>("token-v1");
        final AtomicReference<SessionPrincipal> principal = new AtomicReference<>(principal(Set.of(
                SessionPrincipal.Permission.READ, SessionPrincipal.Permission.USE_MEMORY,
                SessionPrincipal.Permission.CANCEL_TURN)));
        final AtomicReference<Boolean> resource = new AtomicReference<>(true);
        final AtomicInteger ownerReads = new AtomicInteger();
        public Optional<SessionPrincipal> authenticate(String value) {
            return token.get().equals(value) ? Optional.ofNullable(principal.get()) : Optional.empty();
        }
        public Optional<SessionPrincipal> currentOwner(IntentActor actor, String owner) {
            ownerReads.incrementAndGet(); return Optional.ofNullable(principal.get());
        }
        public Optional<SessionPrincipal> childOwner(IntentActor actor) { return Optional.ofNullable(principal.get()); }
        public boolean permitsRead(SessionPrincipal owner, TargetResource target) { return resource.get() && target.equals(REPORT); }
    }
}
