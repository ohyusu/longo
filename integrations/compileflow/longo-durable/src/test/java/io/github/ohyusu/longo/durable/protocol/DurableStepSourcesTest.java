package io.github.ohyusu.longo.durable.protocol;

import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.harness.step.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class DurableStepSourcesTest {
    private static final String REF = "sha256:" + "b".repeat(64);

    @Test void fullTypedSourcesIncludingOwnerFlagsSurviveEncodingAndCompaction() {
        var source = sources();
        var step = step(source);
        assertEquals(source, DurableStepSources.decode(DurableStepSources.encode(source)));
        var decoded = DurableStepEvidence.decode(step.encode());
        assertEquals(step, decoded);
        assertTrue(decoded.sourceEvidence().history().get(0).safeToOmit());
        assertFalse(decoded.sourceEvidence().history().get(1).safeToOmit());
        assertTrue(decoded.sourceEvidence().history().get(0).current());
        assertEquals(source.digest(), decoded.sourceEvidence().digest());
        assertEquals(source, DurableStepEvidence.decode(decoded.compactAfterProvider().encode()).sourceEvidence());
    }

    @Test void oneCurrentSchemaCarriesExplicitEmptyOrNonemptySources() {
        var sourceFree = step(StepSourceEvidence.NONE);
        Map<String,Object> expected = Map.ofEntries(Map.entry("schemaVersion", 1), Map.entry("providerTurn", 1),
                Map.entry("runtimeGeneration", 1L), Map.entry("runtimeCapabilityDigest", "a".repeat(64)),
                Map.entry("stepDigest", "b".repeat(64)), Map.entry("modelProvider", Map.of("id", "model", "revision", "1")),
                Map.entry("modelId", "test-model"), Map.entry("modelOptions", Map.of()), Map.entry("conversation", List.of()),
                Map.entry("tools", List.of()), Map.entry("problems", List.of()),
                Map.entry("sourceEvidence", Map.of("schema", "cfa.durable-step-sources/1", "claims", List.of(),
                        "sources", List.of(), "history", List.of(), "omitted", List.of(), "operations", List.of())));
        var json = JsonMapper.builder()
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
        assertArrayEquals(json.writeValueAsBytes(expected), json.writeValueAsBytes(sourceFree.encode()));
        assertEquals(sourceFree, DurableStepEvidence.decode(expected));
        assertEquals(1, step(sources()).schemaVersion());
        for (var good : List.of(sourceFree.encode(), step(sources()).encode())) {
            for (String field : good.keySet()) {
                var missing = new LinkedHashMap<>(good); missing.remove(field);
                assertThrows(IllegalArgumentException.class, () -> DurableStepEvidence.decode(missing), field);
            }
            var unknown = new LinkedHashMap<>(good); unknown.put("future", true);
            assertThrows(IllegalArgumentException.class, () -> DurableStepEvidence.decode(unknown));
            for (int version : List.of(0, 2, 3)) {
                var wrong = new LinkedHashMap<>(good); wrong.put("schemaVersion", version);
                assertThrows(IllegalArgumentException.class, () -> DurableStepEvidence.decode(wrong));
            }
        }
    }

    @Test void portableReaderRejectsMissingUnknownFlagsAndContradictoryHistory() {
        var good = DurableStepSources.encode(sources());
        for (String field : good.keySet()) {
            var missing = new LinkedHashMap<>(good); missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> DurableStepSources.decode(missing), field);
        }
        var unknown = new LinkedHashMap<>(good); unknown.put("future", true);
        assertThrows(IllegalArgumentException.class, () -> DurableStepSources.decode(unknown));
        for (Object flag : List.of("true", false, 1)) {
            var copy = new LinkedHashMap<>(good);
            var item = new LinkedHashMap<>((Map<String,Object>) ((List<?>) good.get("history")).get(0));
            item.put("current", flag); copy.put("history", List.of(item));
            assertThrows(IllegalArgumentException.class, () -> DurableStepSources.decode(copy));
        }
        for (String flag : List.of("current", "safeToOmit")) {
            var copy = new LinkedHashMap<>(good);
            var item = new LinkedHashMap<>((Map<String,Object>) ((List<?>) good.get("history")).get(0));
            item.remove(flag); copy.put("history", List.of(item));
            assertThrows(IllegalArgumentException.class, () -> DurableStepSources.decode(copy));
        }
        var duplicate = new LinkedHashMap<>(good);
        duplicate.put("operations", List.of(((List<?>)good.get("operations")).get(0), ((List<?>)good.get("operations")).get(0)));
        assertThrows(IllegalArgumentException.class, () -> DurableStepSources.decode(duplicate));
    }

    private static DurableStepEvidence step(StepSourceEvidence sources) {
        return new DurableStepEvidence(1, 1, 1, "a".repeat(64), "b".repeat(64), ContributionIdentity.of("model", "1"),
                "test-model", Map.of(), List.of(), List.of(), List.of(), sources);
    }
    private static StepSourceEvidence sources() {
        var command = CommandRef.of("scope", "command");
        var claim = new MemoryClaimVersion(new MemoryClaimRef(new MemoryScopeRef("memory"), command), 1, REF);
        var source = new MemorySourceBinding(new MemorySourceRef.SubmissionSource(SessionRef.of("scope", "session"), command),
                REF, 1, MemorySourceBinding.Origin.USER_INPUT, List.of());
        var history = List.of(new MessageSourceLineage(MessageId.of("history-a"), REF, REF, List.of(claim), true, true),
                new MessageSourceLineage(MessageId.of("history-b"), REF, REF, List.of(), true, false));
        var operation = new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL, command, REF, REF, 1,
                MessageId.of("projection"), REF, List.of());
        return new StepSourceEvidence(List.of(claim), List.of(source), history,
                List.of(new OmittedSourceMessage(MessageId.of("omitted"), REF, REF, "source-revoked")), List.of(operation));
    }
}
