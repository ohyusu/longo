package io.github.ohyusu.longo.service.application;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Host contract/assembly tests only; actual PG execution belongs to its independent consumer. */
class ApplicationSessionForksTest {
    private static final String DOMAIN = "fork-host-domain", RELEASE = "sha256:" + "a".repeat(64),
            OWNER = "sha256:" + "b".repeat(64);
    private static final EffectiveProfile.ForkLimits LIMITS = new EffectiveProfile.ForkLimits(3, 4096, 4096, 4194304);
    @TempDir Path directory;

    @Test void currentSchemaAcceptsExplicitForkBoundsAndClosedOptionalDeclarations() throws Exception {
        var ordinary = read(fields(false));
        assertEquals(LIMITS, ordinary.sessionForks().orElseThrow());
        assertTrue(ordinary.sessionControls().isPresent());
        assertFalse(ordinary.fields.containsKey("children"));
        assertTrue(read(fields(true)).fields.containsKey("children"));
        var extra = fields(false); extra.put("forkAuthority", Map.of());
        assertThrows(IllegalArgumentException.class, () -> read(extra));
    }

    @Test void forksComposeWithReadAndMemoryWithoutSessionControls() throws Exception {
        var values = fields(false); values.remove("sessionControls");
        var config = read(values);
        assertTrue(config.sessionControls().isEmpty());
        for (boolean memory : List.of(false, true)) {
            var base = ManagedApplications.sessionProfile(config, DOMAIN, memory);
            var profile = ManagedApplications.sessionForkProfile(config, base);
            assertEquals(memory ? List.of(MEMORY, SESSION_FORKS) : List.of(SESSION_FORKS),
                    profile.value().capabilities());
            assertEquals(LIMITS, profile.value().limits().forks().orElseThrow());
            assertEquals(0, profile.value().limits().session().maxSessionUpdates());
            assertEquals(0, profile.value().limits().session().maxSessionPauseCauses());
            assertEquals(base.value().retention(), profile.value().retention());
            assertEquals(base.value().controlRecovery(), profile.value().controlRecovery());
        }
    }

    @Test void forkLimitsAreClosedCanonicalAndBoundedWithoutNumericCoercion() {
        assertEquals(EffectiveProfile.ForkLimits.standard(), parse("{\"maxDepth\":\"16\",\"maxSourceFacts\":\"65536\","
                + "\"maxSourceMessages\":\"65536\",\"maxSourceBytes\":\"67108864\"}"));
        var bounds = Map.of("maxDepth", 16L, "maxSourceFacts", 65536L, "maxSourceMessages", 65536L, "maxSourceBytes", 67108864L);
        for (var field : bounds.entrySet()) {
            for (String invalid : List.of("0", "01", "+1", "-1", " 1", "1.0", "1e0", "99999999999999999999",
                    Long.toString(field.getValue() + 1))) {
                var value = forks(); value.put(field.getKey(), invalid);
                assertThrows(IllegalArgumentException.class, () -> ApplicationConfiguration.sessionForks(
                        StrictJsonReader.read(InternalMaterialCodec.encode(value, 4096).bytes(), 4096).root()), field.getKey() + "=" + invalid);
            }
            var missing = forks(); missing.remove(field.getKey());
            assertThrows(IllegalArgumentException.class, () -> ApplicationConfiguration.sessionForks(
                    StrictJsonReader.read(InternalMaterialCodec.encode(missing, 4096).bytes(), 4096).root()));
        }
        for (String invalid : List.of("null", "[]", "{}",
                "{\"maxDepth\":3,\"maxSourceFacts\":\"4096\",\"maxSourceMessages\":\"4096\",\"maxSourceBytes\":\"4194304\"}",
                "{\"maxDepth\":\"3\",\"maxSourceFacts\":true,\"maxSourceMessages\":\"4096\",\"maxSourceBytes\":\"4194304\"}",
                "{\"maxDepth\":\"3\",\"maxSourceFacts\":\"4096\",\"maxSourceMessages\":\"4096\",\"maxSourceBytes\":\"4194304\",\"all\":true}")) {
            assertThrows(IllegalArgumentException.class, () -> parse(invalid));
        }
        assertThrows(RuntimeException.class, () -> parse("{\"maxDepth\":\"3\",\"maxDepth\":\"4\","
                + "\"maxSourceFacts\":\"4096\",\"maxSourceMessages\":\"4096\",\"maxSourceBytes\":\"4194304\"}"));
    }

    @Test void forksDecorateTheActualReadMemoryOrChildParentWithoutChangingChildTargets() throws Exception {
        var ordinary = read(fields(false));
        var read = ManagedApplications.sessionProfile(ordinary, DOMAIN, false);
        var memory = ManagedApplications.sessionProfile(ordinary, DOMAIN, true);
        var childConfig = read(fields(true));
        var children = ApplicationChildTargets.read(childConfig);
        var target = children.targetProfile(DOMAIN);
        var child = children.parentProfile(ManagedApplications.sessionProfile(childConfig, DOMAIN, false));
        var targetBytes = ProfileCodec.encode(target.value()).bytes();
        for (var base : List.of(read, memory, child)) {
            var enabled = ManagedApplications.sessionForkProfile(ordinary, base);
            var expectedCapabilities = new ArrayList<>(base.value().capabilities());
            expectedCapabilities.add(SESSION_FORKS);
            expectedCapabilities.sort(java.util.Comparator.comparing(Enum::name));
            assertEquals(expectedCapabilities, enabled.value().capabilities());
            assertEquals(LIMITS, enabled.value().limits().forks().orElseThrow());
            var added = new HashSet<>(enabled.value().execution().actions()); added.removeAll(base.value().execution().actions());
            assertEquals(Set.of(EffectiveProfile.Action.FORK_SESSION), added);
            assertEquals(base.value().limits().session(), enabled.value().limits().session());
            assertEquals(base.value().limits().memory(), enabled.value().limits().memory());
            assertEquals(base.value().contextCapabilities(), enabled.value().contextCapabilities());
            assertEquals(base.value().retention(), enabled.value().retention());
            assertEquals(base.value().controlRecovery(), enabled.value().controlRecovery());
            assertEquals(((EffectiveProfile.PgExecution)base.value().execution()).qualificationRef(),
                    ((EffectiveProfile.PgExecution)enabled.value().execution()).qualificationRef());
            assertEquals(((EffectiveProfile.PgExecution)base.value().execution()).transactionDomainRef(),
                    ((EffectiveProfile.PgExecution)enabled.value().execution()).transactionDomainRef());
            assertTrue(enabled.value().formats().materialWriters().containsAll(base.value().formats().materialWriters()));
            assertTrue(enabled.value().formats().materialWriters().contains("cfa.fork-source/1"));
        }
        assertTrue(read.value().limits().memory().isEmpty());
        assertEquals(0, read.value().limits().session().maxChildSessions());
        assertTrue(memory.value().limits().memory().isPresent());
        assertEquals(0, memory.value().limits().session().maxChildSessions());
        assertTrue(child.value().limits().memory().isEmpty());
        assertTrue(child.value().limits().session().maxChildSessions() > 0);
        assertEquals(List.of(SESSION_UPDATES, TURN_PUBLICATION), target.value().capabilities());
        assertTrue(target.value().limits().forks().isEmpty());
        assertFalse(target.value().execution().actions().contains(EffectiveProfile.Action.FORK_SESSION));
        assertArrayEquals(targetBytes, ProfileCodec.encode(target.value()).bytes());
    }

    @Test void absentForkDeclarationPreservesEachBaseProfileAndItsCapabilities() throws Exception {
        for (boolean controls : List.of(false, true)) {
            var values = fields(false); values.remove("sessionForks");
            if (!controls) values.remove("sessionControls");
            var config = read(values);
            for (boolean memory : List.of(false, true)) {
                var original = ManagedApplications.sessionProfile(config, DOMAIN, memory);
                var bytes = ProfileCodec.encode(original.value()).bytes();
                assertSame(original, ManagedApplications.sessionForkProfile(config, original));
                assertArrayEquals(bytes, ProfileCodec.encode(original.value()).bytes());
                assertTrue(original.value().limits().forks().isEmpty());
            }
        }
        var values = fields(true); values.remove("sessionForks");
        var config = read(values); var children = ApplicationChildTargets.read(config);
        var target = children.targetProfile(DOMAIN);
        var original = children.parentProfile(ManagedApplications.sessionProfile(config, DOMAIN, false));
        assertSame(original, ManagedApplications.sessionForkProfile(config, original));
        assertEquals(List.of(CHILD_SESSIONS, SESSION_UPDATES, TURN_PAUSE), original.value().capabilities());
        assertEquals(List.of(SESSION_UPDATES, TURN_PUBLICATION), target.value().capabilities());
        assertTrue(original.value().limits().forks().isEmpty());
    }

    @Test void childParentForksDoNotRequireParentControlsOrChangeTargetCapabilities() throws Exception {
        var values = fields(true); values.remove("sessionControls");
        var config = read(values); var children = ApplicationChildTargets.read(config);
        var target = children.targetProfile(DOMAIN);
        var targetBytes = ProfileCodec.encode(target.value()).bytes();
        var child = children.parentProfile(ManagedApplications.sessionProfile(config, DOMAIN, false));
        var parent = ManagedApplications.sessionForkProfile(config, child);
        assertEquals(List.of(CHILD_SESSIONS, SESSION_FORKS), parent.value().capabilities());
        assertEquals(0, parent.value().limits().session().maxSessionUpdates());
        assertEquals(0, parent.value().limits().session().maxSessionPauseCauses());
        assertEquals(LIMITS, parent.value().limits().forks().orElseThrow());
        assertEquals(List.of(SESSION_UPDATES, TURN_PUBLICATION), target.value().capabilities());
        assertEquals(1, target.value().limits().session().maxSessionUpdates());
        assertEquals(0, target.value().limits().session().maxSessionPauseCauses());
        assertTrue(target.value().limits().forks().isEmpty());
        assertArrayEquals(targetBytes, ProfileCodec.encode(target.value()).bytes());
        assertEquals(((EffectiveProfile.PgExecution) target.value().execution()).qualificationRef(),
                ((EffectiveProfile.PgExecution) parent.value().execution()).qualificationRef());
    }

    @Test void childrenMustMatchTheExistingPublicEntryBeforeAnyFactoryOrStateIsOpened() throws Exception {
        var described = new AtomicInteger(); var opened = new AtomicInteger();
        var factory = new ManagedApplicationFactory() {
            public String definitionSchema() { return "test.fork-host/1"; }
            public Description describe(byte[] original) { described.incrementAndGet(); throw new AssertionError("Unexpected describe"); }
            public Instance open(byte[] original, Credentials credentials) { opened.incrementAndGet(); throw new AssertionError("Unexpected open"); }
        };
        var withChildren = file(fields(true));
        assertThrows(IllegalArgumentException.class, () -> ManagedApplications.serve(factory, withChildren));
        assertThrows(IllegalArgumentException.class, () -> ManagedApplications.serveMemory(factory, withChildren));
        var withoutChildren = file(fields(false));
        assertThrows(IllegalArgumentException.class, () -> ManagedApplications.serveChildren(factory, withoutChildren));
        assertFalse(Files.exists(directory.resolve("children-state.json")));
        assertEquals(0, described.get()); assertEquals(0, opened.get());
    }

    @Test void declaringForksDoesNotGrantCurrentActorPermissions() throws Exception {
        var actor = new CommandIntentInput.IntentActor("issuer", "owner", CommandIntentInput.ActorKind.SERVICE);
        var token = directory.resolve("token.txt"); Files.writeString(token, "host-fork-test-token");
        Files.setPosixFilePermissions(token, PosixFilePermissions.fromString("rw-------"));
        for (boolean allowed : List.of(false, true)) {
            var value = fields(false);
            var permissions = allowed ? List.of("READ", "CREATE_SESSION", "FORK_SESSION") : List.of("READ", "CREATE_SESSION");
            value.put("auth", Map.of("business", List.of(Map.of("actor", Map.of("issuer", "issuer", "subject", "owner", "kind", "SERVICE"),
                    "ownerBindingRef", OWNER, "permissions", permissions, "tokens", List.of(Map.of("file", "token.txt")))),
                    "management", List.of(), "approvers", List.of()));
            var config = read(value); var auth = new ApplicationAuth(config);
            assertEquals(allowed, auth.controls().permits(actor, OWNER, TrustedOwner.Action.FORK_SESSION));
            assertFalse(auth.controls().permits(actor, "sha256:" + "c".repeat(64), TrustedOwner.Action.FORK_SESSION));
            assertFalse(auth.controls().permits(actor, OWNER, TrustedOwner.Action.SUBMIT_CHILD));
        }
    }

    private EffectiveProfile.ForkLimits parse(String json) {
        return ApplicationConfiguration.sessionForks(StrictJsonReader.read(json.getBytes(StandardCharsets.UTF_8), 4096).root()).orElseThrow();
    }
    private ApplicationConfiguration read(Map<String, Object> values) throws Exception { return new ApplicationConfiguration(file(values)); }
    private Path file(Map<String, Object> values) throws Exception {
        Path file = Files.createTempFile(directory, "fork-host-", ".json");
        Files.write(file, InternalMaterialCodec.encode(values, 65536).bytes()); return file;
    }
    private static Map<String, Object> fields(boolean children) {
        var value = new LinkedHashMap<String, Object>();
        value.put("schema", "cfa.managed-read-host/v1"); value.put("mode", "PREVIEW");
        value.put("scope", Map.of("authorityId", "authority", "tenantId", "tenant", "applicationId", "app"));
        value.put("executionScope", DOMAIN); value.put("defaultReleaseRef", RELEASE);
        for (String field : List.of("source", "inboxKey", "material", "auth", "listen")) value.put(field, Map.of());
        value.put("releases", List.of());
        value.put("sessionControls", Map.of("maxSessionUpdates", "4", "maxSessionPauseCauses", "2"));
        value.put("sessionForks", forks());
        if (children) value.put("children", Map.of("maxChildSessions", "2", "maxChildGoals", "4",
                "state", Map.of("path", "children-state.json", "mode", "INITIALIZE"),
                "targets", List.of(Map.of("targetId", "child", "releaseRef", "sha256:" + "d".repeat(64),
                        "actor", Map.of("issuer", "issuer", "subject", "owner", "kind", "SERVICE"),
                        "runLimits", Map.of("maxProviderTurns", "16", "maxToolCalls", "64", "maxOutputCharacters", "4194304", "maxInputMessages", "4096")))));
        return value;
    }
    private static Map<String, Object> forks() {
        return new LinkedHashMap<>(Map.of("maxDepth", "3", "maxSourceFacts", "4096", "maxSourceMessages", "4096", "maxSourceBytes", "4194304"));
    }
}
