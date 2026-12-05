package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.json.JsonMapper;

class PostgresMemoryStateTest {
    private static final Instant AT = Instant.parse("2026-10-28T10:00:00Z");
    private static final SessionRef SESSION = SessionRef.of("session-scope", "source-session");
    private static final MemoryScopeRef SCOPE = new MemoryScopeRef("shared-memory");
    private static final String REF = "sha256:" + "a".repeat(64);
    private static final EffectiveProfile PROFILE = profile();

    @Test void sourceRoundTripKeepsExactIdentityAndRejectsMissingRetainedOriginal() {
        var source = input("input-1");
        assertEquals(List.of(source), PostgresMemorySource.decode(PostgresMemorySource.encode(List.of(source)).bytes()));
        assertThrows(IllegalArgumentException.class, () -> new PostgresMemorySource(source.source(), REF, "cfa.command-intent/1",
                MemorySourceBinding.Origin.USER_INPUT, List.of(), List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new PostgresMemorySource(source.source(), REF, "cfa.command-intent/1",
                MemorySourceBinding.Origin.USER_INPUT, List.of(dummyVersion()), List.of(), source.retainedMaterials()));
    }
    @Test void equalContentDoesNotMergeDifferentSubmissionIdentities() {
        var state = new PostgresMemoryState(SCOPE); var a = input("input-a"); var b = input("input-b");
        contribute(state, "claim-a", Optional.empty(), List.of(a), Optional.empty());
        contribute(state, "claim-b", Optional.empty(), List.of(b), Optional.empty());
        assertEquals(2, state.sources.size()); assertNotEquals(MemoryCodec.sourceIdentity(a.source()), MemoryCodec.sourceIdentity(b.source()));
    }
    @Test void correctionInvalidatesOnlyNewUseWhileHistoricalInspectionRetainsOldVersion() {
        var state = new PostgresMemoryState(SCOPE); var source = input("input");
        var first = contribute(state, "claim-a", Optional.empty(), List.of(source), Optional.empty());
        var second = contribute(state, "claim-b", Optional.of(first.version()), List.of(source), Optional.empty());
        assertEquals(List.of(source), state.inspect(List.of(first.version())));
        assertEquals("memory.source-invalidated", assertThrows(PostgresSessionMemory.Refused.class, () -> state.requireCurrent(List.of(first.version()), AT)).code());
        assertDoesNotThrow(() -> state.requireCurrent(List.of(second.version()), AT)); assertEquals(2, state.claims.size());
    }
    @Test void transitiveOutputSourceCannotLaunderPAfterPermanentRevocation() {
        var state = new PostgresMemoryState(SCOPE); var p = input("P");
        var a = contribute(state, "A", Optional.empty(), List.of(p), Optional.empty());
        var bSource = output("B", List.of(a.version()));
        var b = contribute(state, "B-claim", Optional.empty(), List.of(bSource), Optional.empty());
        assertEquals(2, state.inspect(List.of(b.version())).size());
        revoke(state, "revoke-P", p);
        assertEquals("memory.source-invalidated", assertThrows(PostgresSessionMemory.Refused.class, () -> state.requireCurrent(List.of(b.version()), AT)).code());
        assertEquals(2, state.inspect(List.of(b.version())).size());
        assertTrue(state.response(SESSION, AT, Map.of()).claims().stream().noneMatch(MemoryScopeResponse.ClaimState::usable));
    }
    @Test void expiredOriginalIsRetainedButNotUsableAtItsExactEnd() {
        var state = new PostgresMemoryState(SCOPE); var claim = contribute(state, "dated", Optional.empty(), List.of(input("input")), Optional.of(AT.plusSeconds(1)));
        assertDoesNotThrow(() -> state.requireCurrent(List.of(claim.version()), AT));
        assertThrows(PostgresSessionMemory.Refused.class, () -> state.requireCurrent(List.of(claim.version()), AT.plusSeconds(1)));
        assertEquals(1, state.inspect(List.of(claim.version())).size());
    }
    @Test void sourceEvidenceCannotBeSubstitutedWhileKeepingReceiptAndMaterialDigest() {
        var state = new PostgresMemoryState(SCOPE); var original = input("source");
        var receipt = receipt(state, "claim", Optional.empty(), List.of(original), Optional.empty());
        assertThrows(PostgresSessionMemory.Refused.class, () -> state.replay(receipt, List.of(input("other-source"))));
        assertEquals(0, state.revision); assertTrue(state.claims.isEmpty());
    }
    @Test void missingHistoricalClaimIsUnavailableNotAnIndependentSource() {
        var state = new PostgresMemoryState(SCOPE);
        assertEquals("memory.provenance-unavailable", assertThrows(PostgresSessionMemory.Refused.class, () -> state.inspect(List.of(dummyVersion()))).code());
        assertThrows(PostgresSessionMemory.Refused.class, () -> contribute(state, "derived", Optional.empty(), List.of(output("unknown", List.of(dummyVersion()))), Optional.empty()));
    }
    @Test void revocationBeforeFirstContributionStaysPermanentAndDoesNotEraseEvidence() {
        var state = new PostgresMemoryState(SCOPE); var source = input("not-yet-used"); revoke(state, "revoke", source);
        assertEquals(1, state.sources.size()); assertNotNull(state.sources.get(source.source()).revocation());
        var before = state.copy();
        assertThrows(PostgresSessionMemory.Refused.class, () -> contribute(state, "claim", Optional.empty(), List.of(source), Optional.empty()));
        assertEquals(before.revision, state.revision); assertTrue(state.claims.isEmpty());
    }
    @Test void currentExternalFailureChangesObservationWithoutDeletingOriginals() {
        var state = new PostgresMemoryState(SCOPE); var source = input("source"); var claim = contribute(state, "claim", Optional.empty(), List.of(source), Optional.empty());
        var denied = state.response(SESSION, AT, Map.of(source.source(), "memory.source-invalidated"));
        assertFalse(denied.claims().get(0).usable()); assertEquals(claim, denied.claims().get(0).claim());
        assertTrue(state.response(SESSION, AT, Map.of()).claims().get(0).usable());
    }
    @Test void retentionSourceSessionComesFromExactTypedIdentityNotEqualContent() {
        var first = new MemorySourceRef.SubmissionSource(SESSION, CommandRef.of(SESSION.scope(), "source"));
        var secondSession = SessionRef.of("other-scope", "other-session");
        var second = new MemorySourceRef.OutputSource(TurnRef.of(secondSession, "other-turn"),
                OutputRef.of("same-content", OutputRef.Kind.MESSAGE, REF, 1, "application/json"));
        assertEquals(SESSION, PostgresSessionMemory.sourceSession(first));
        assertEquals(secondSession, PostgresSessionMemory.sourceSession(second));
        assertNotEquals(PostgresSessionMemory.sourceSession(first), PostgresSessionMemory.sourceSession(second));
    }
    private static MemoryClaim contribute(PostgresMemoryState state, String command, Optional<MemoryClaimVersion> expected,
            List<PostgresMemorySource> sources, Optional<Instant> until) {
        var receipt = receipt(state, command, expected, sources, until); state.replay(receipt, sources);
        return ((CommandReceipt.MemoryClaimCommitted) receipt.result()).claim();
    }
    private static CommandReceipt receipt(PostgresMemoryState state, String id, Optional<MemoryClaimVersion> expected,
            List<PostgresMemorySource> sources, Optional<Instant> until) {
        var command = CommandRef.of(SESSION.scope(), id); var ref = expected.map(MemoryClaimVersion::claim).orElseGet(() -> new MemoryClaimRef(SCOPE, command));
        long revision = expected.map(v -> v.revision() + 1).orElse(1L); var bindings = sources.stream().map(s -> s.binding(1)).toList();
        var material = MemoryCodec.claimMaterial(ref, revision, MemoryWriteRequest.Kind.FACT_ASSERTION, id, Optional.empty(), until, AT, command, bindings);
        var claim = new MemoryClaim(new MemoryClaimVersion(ref, revision, material.digest()), MemoryWriteRequest.Kind.FACT_ASSERTION, id, Optional.empty(), until, AT, command, bindings);
        return CommandReceipt.of(command, CommandReceipt.Kind.CONTRIBUTE_MEMORY, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, REF), state.revision + 1, AT, PROFILE,
                new CommandReceipt.MemoryClaimCommitted(SESSION, claim, state.revision + 1));
    }
    private static void revoke(PostgresMemoryState state, String id, PostgresMemorySource source) {
        var old = state.sources.get(source.source()); var command = CommandRef.of(SESSION.scope(), id);
        var receipt = CommandReceipt.of(command, CommandReceipt.Kind.REVOKE_MEMORY_SOURCE, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, REF), state.revision + 1, AT, PROFILE,
                new CommandReceipt.MemorySourceRevoked(SESSION, SCOPE, source.source(), source.materialRef(), old == null ? 1 : old.revision() + 1, state.revision + 1));
        state.replay(receipt, List.of(source));
    }
    private static PostgresMemorySource input(String id) { return new PostgresMemorySource(new MemorySourceRef.SubmissionSource(SESSION, CommandRef.of(SESSION.scope(), id)), REF, "cfa.command-intent/1", MemorySourceBinding.Origin.USER_INPUT, List.of(), List.of(), List.of(new PostgresMemorySource.Material(REF, "cfa.command-intent/1"))); }
    private static PostgresMemorySource output(String id, List<MemoryClaimVersion> parents) { return new PostgresMemorySource(new MemorySourceRef.OutputSource(TurnRef.of(SESSION, id), OutputRef.of("output-" + id, OutputRef.Kind.MESSAGE, REF, 1, "application/json")), REF, "cfa.message-payload/1", MemorySourceBinding.Origin.ASSISTANT_OUTPUT, parents, List.of(), List.of(new PostgresMemorySource.Material(REF, "cfa.message-payload/1"))); }
    private static MemoryClaimVersion dummyVersion() { return new MemoryClaimVersion(new MemoryClaimRef(SCOPE, CommandRef.of(SESSION.scope(), "missing")), 1, REF); }
    @SuppressWarnings("unchecked") private static EffectiveProfile profile() {
        try (var in = PostgresMemoryStateTest.class.getResourceAsStream("/profile-contract/effective-local-owner-session.value.json")) {
            Objects.requireNonNull(in); Map<String, Object> value = JsonMapper.builder().build().readValue(in.readAllBytes(), Map.class); var bytes = InternalMaterialCodec.encode(value, 65536);
            return EffectiveProfile.withMemory(ProfileReaderV1.readEffective(InternalMaterialCodec.encode(Map.of("value", value, "digest", bytes.digest()), 65536).bytes(), 65536));
        } catch (Exception failure) { throw new ExceptionInInitializerError(failure); }
    }
}
