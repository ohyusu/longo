package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MemoryProtocolContractTest {
    private static final SessionRef SESSION = SessionRef.of("source-scope", "source-session");
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("issuer", "subject", CommandIntentInput.ActorKind.HUMAN);
    private static final String SOURCE = "{\"kind\":\"SUBMISSION\",\"sessionRef\":{\"scope\":\"source-scope\",\"sessionId\":\"source-session\"},\"submission\":{\"commandId\":\"original-submit\",\"scope\":\"source-scope\"}}";
    private static final String WRITE = "{\"memoryScope\":\"shared-memory\",\"text\":\"Prefer concise answers\",\"kind\":\"PREFERENCE\",\"sources\":[" + SOURCE + "]}";
    private static final int CAP = 4_194_304;

    @Test void independentWireVectorsPreserveOriginalSourceAndExpectedRevision() {
        var reader = SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION);
        var write = reader.read(raw(WRITE), new CommandReadContext.ContributeMemory(SESSION, ACTOR, Optional.empty()));
        var input = (CommandIntentInput.ContributeMemory) write.input();
        assertEquals(SESSION, input.target()); assertEquals(ACTOR, input.actor());
        assertEquals("Prefer concise answers", input.request().text());
        var source = (MemorySourceRef.SubmissionSource) input.request().sources().get(0);
        assertEquals(SESSION, source.session()); assertEquals(CommandRef.of(SESSION.scope(), "original-submit"), source.submission());
        assertEquals(new MemoryScopeRef("shared-memory"), input.request().scope());
        assertTrue(input.request().expected().isEmpty());
        var canonical = CommandIntentCodec.encodeRequest(input).bytes();
        assertArrayEquals(canonical, CommandIntentCodec.encodeRequest(reader.read(StrictJsonReader.read(canonical, CAP),
                new CommandReadContext.ContributeMemory(SESSION, ACTOR, Optional.empty())).input()).bytes());
        String revoke = "{\"source\":" + SOURCE + ",\"expectedSourceRevision\":\"0\",\"memoryScope\":\"shared-memory\"}";
        var revocation = (CommandIntentInput.RevokeMemorySource) reader.read(raw(revoke),
                new CommandReadContext.RevokeMemorySource(SESSION, ACTOR, Optional.empty())).input();
        assertEquals(0, revocation.request().expectedSourceRevision()); assertEquals(source, revocation.request().source());
        assertNotEquals(write.canonicalIntent().digest(), CommandIntentCodec.encode(revocation).digest());
    }

    @Test void readerRefusesUnknownBranchesFieldsScopeConfusionAndDuplicateSources() {
        var reader = SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION);
        var context = new CommandReadContext.ContributeMemory(SESSION, ACTOR, Optional.empty());
        for (String bad : List.of(WRITE.replace("PREFERENCE", "VERIFIED_FACT"),
                WRITE.replace("\"kind\":\"SUBMISSION\"", "\"kind\":\"URL\""),
                WRITE.replace("\"commandId\":\"original-submit\",\"scope\":\"source-scope\"", "\"commandId\":\"original-submit\",\"scope\":\"other-scope\""),
                WRITE.replace("\"sources\":[" + SOURCE + "]", "\"sources\":[" + SOURCE + "," + SOURCE + "]"),
                WRITE.replace("\"sources\":[" + SOURCE + "]", "\"sources\":[]"),
                WRITE.substring(0, WRITE.length() - 1) + ",\"trusted\":true}")) {
            assertThrows(CommandReadException.class, () -> reader.read(raw(bad), context));
        }
    }

    @Test void memoryProfileIsIndependentAndNeverChangesTheOriginalProfileBytes() throws Exception {
        EffectiveProfile original;
        try (var stream = getClass().getResourceAsStream("/profile-contract/effective-local-owner-session.json")) {
            assertNotNull(stream); original = ProfileReaderV1.readEffective(stream.readAllBytes(), CAP);
        }
        byte[] before = ProfileCodec.encode(original.value()).bytes();
        var memory = EffectiveProfile.withMemory(original);
        assertEquals(List.of(EffectiveProfile.Capability.MEMORY), memory.value().capabilities());
        assertTrue(memory.value().execution().actions().containsAll(List.of(EffectiveProfile.Action.USE_MEMORY,
                EffectiveProfile.Action.CONTRIBUTE_MEMORY, EffectiveProfile.Action.REVOKE_MEMORY_SOURCE)));
        assertFalse(memory.value().execution().actions().contains(EffectiveProfile.Action.SUBMIT_CHILD));
        assertEquals(0, memory.value().limits().session().maxSessionPauseCauses());
        assertEquals(0, memory.value().limits().session().maxSessionUpdates());
        assertEquals(0, memory.value().limits().session().maxChildGoals());
        assertEquals(original.value().limits().session().maxAcceptedCommands() + 384,
                memory.value().limits().session().maxAcceptedCommands());
        // The public profile writer provides canonical JSON, not an arbitrary object serializer.
        String wrapped = "{\"digest\":\"" + memory.digest() + "\",\"value\":" + new String(ProfileCodec.encode(memory.value()).bytes(), StandardCharsets.UTF_8) + "}";
        assertEquals(memory, ProfileReaderV1.readEffective(wrapped.getBytes(StandardCharsets.UTF_8), CAP));
        assertArrayEquals(before, ProfileCodec.encode(original.value()).bytes());
        assertFalse(new String(before, StandardCharsets.UTF_8).contains("memory"));
    }

    @Test void declaredClaimDigestCannotHideAlteredTextOrAncestry() {
        var request = MemoryReader.contribute(raw(WRITE).root());
        var command = CommandRef.of(SESSION.scope(), "contribution");
        var ref = new MemoryClaimRef(request.scope(), command);
        var sources = List.of(new MemorySourceBinding(request.sources().get(0), "sha256:" + "a".repeat(64), 1,
                MemorySourceBinding.Origin.USER_INPUT, List.of()));
        var at = Instant.parse("2026-10-27T00:00:00.000001Z");
        var material = MemoryCodec.claimMaterial(ref, 1, request.kind(), request.text(), Optional.empty(), Optional.empty(), at, command, sources);
        var claim = new MemoryClaim(new MemoryClaimVersion(ref, 1, material.digest()), request.kind(), request.text(),
                Optional.empty(), Optional.empty(), at, command, sources);
        byte[] bytes = InternalMaterialCodec.encode(MemoryCodec.claim(claim), CAP).bytes();
        assertEquals(claim, MemoryReader.claim(StrictJsonReader.read(bytes, CAP).root()));
        String corrupted = new String(bytes, StandardCharsets.UTF_8).replace("Prefer concise answers", "Forged preference");
        assertThrows(IllegalArgumentException.class, () -> MemoryReader.claim(raw(corrupted).root()));
        assertThrows(IllegalArgumentException.class, () -> new MemorySourceBinding(request.sources().get(0),
                sources.get(0).materialRef(), 1, MemorySourceBinding.Origin.ASSISTANT_OUTPUT, List.of()));
    }

    private static RawJsonDocument raw(String value) {
        return StrictJsonReader.read(value.getBytes(StandardCharsets.UTF_8), CAP);
    }
}
