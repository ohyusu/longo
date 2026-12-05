package io.github.ohyusu.longo.api.wire;

import java.util.Locale;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.session.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class EffectEvidenceContractTest {
    private static final Instant AT = Instant.parse("2026-10-25T01:02:03.123456Z");
    private static final List<String> SOURCES = List.of("sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64));

    @Test
    void writerMatchesFourIndependentGoldenBranches() throws Exception {
        Properties golden = new Properties();
        try (var input = getClass().getResourceAsStream("/effect-evidence-golden.properties")) {
            golden.load(input);
        }
        Object[][] cases = {{"read", EffectObservation.EffectKind.READ, EffectObservation.EffectKnowledge.APPLIED,
                EffectObservation.DispatchKnowledge.ACKNOWLEDGED, EffectEvidence.Basis.READ_RESULT},
                {"not-dispatched", EffectObservation.EffectKind.READ, EffectObservation.EffectKnowledge.NOT_APPLIED,
                EffectObservation.DispatchKnowledge.NOT_DISPATCHED, EffectEvidence.Basis.PRE_DISPATCH_DECISION},
                {"write", EffectObservation.EffectKind.WRITE, EffectObservation.EffectKnowledge.APPLIED,
                EffectObservation.DispatchKnowledge.ACKNOWLEDGED, EffectEvidence.Basis.TARGET_RECEIPT},
                {"unknown", EffectObservation.EffectKind.EXTERNAL_WORK, EffectObservation.EffectKnowledge.UNKNOWN,
                EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED, EffectEvidence.Basis.NATIVE_DISPATCH}};
        for (Object[] c : cases) {
            var value = EffectEvidence.of(OperationRef.of("scope-1", "operation-1"),
                    (EffectObservation.EffectKind) c[1], (EffectObservation.EffectKnowledge) c[2],
                    (EffectObservation.DispatchKnowledge) c[3], (EffectEvidence.Basis) c[4], SOURCES, AT);
            var encoded = PublicContentCodec.effectEvidence(value);
            assertArrayEquals(Base64.getDecoder().decode(golden.getProperty(c[0] + ".bytes")), encoded.bytes());
            assertEquals(golden.getProperty(c[0] + ".digest"), encoded.digest());
        }
    }

    @Test
    void basisConstrainsKindAndKeepsReceiptKnowledgeIndependent() {
        for (var kind : EffectObservation.EffectKind.values()) {
            for (var knowledge : EffectObservation.EffectKnowledge.values()) {
                for (var dispatch : EffectObservation.DispatchKnowledge.values()) {
                    for (var basis : EffectEvidence.Basis.values()) {
                        boolean allowed = basis == EffectEvidence.Basis.NATIVE_DISPATCH
                                ? knowledge == EffectObservation.EffectKnowledge.UNKNOWN
                                : basis == EffectEvidence.Basis.TARGET_RECEIPT
                                ? kind == EffectObservation.EffectKind.WRITE
                                : basis == EffectEvidence.Basis.READ_RESULT
                                ? kind == EffectObservation.EffectKind.READ
                                && knowledge == EffectObservation.EffectKnowledge.APPLIED
                                : kind == EffectObservation.EffectKind.READ
                                && knowledge == EffectObservation.EffectKnowledge.NOT_APPLIED
                                && dispatch == EffectObservation.DispatchKnowledge.NOT_DISPATCHED;
                        if (allowed) {
                            assertDoesNotThrow(() -> EffectEvidence.of(OperationRef.of("s", "o"), kind, knowledge,
                                    dispatch, basis, SOURCES, AT));
                        } else {
                            assertThrows(IllegalArgumentException.class, () -> EffectEvidence.of(OperationRef.of("s",
                                            "o"), kind, knowledge, dispatch, basis, SOURCES, AT));
                        }
                    }
                }
            }
        }
    }

    @Test
    void sourcesAreBoundedUniqueCopiedAndDoNotBecomeDisclosureAuthority() {
        var mutable = new ArrayList<>(SOURCES);
        var value = unknown(mutable, AT);
        mutable.clear();
        assertEquals(SOURCES, value.sourceRefs());
        assertThrows(UnsupportedOperationException.class, () -> value.sourceRefs().clear());
        assertFalse(value.toString().contains(SOURCES.get(0)));
        assertThrows(IllegalArgumentException.class, () -> unknown(List.of(), AT));
        assertThrows(IllegalArgumentException.class, () -> unknown(List.of(SOURCES.get(0), SOURCES.get(0)), AT));
        assertThrows(IllegalArgumentException.class, () -> unknown(List.of("sha256:A" + "a".repeat(63)), AT));
        assertThrows(IllegalArgumentException.class, () -> unknown(SOURCES, AT.plusNanos(1)));
        var maximum = IntStream
            .range(0, 64)
            .mapToObj(i -> "sha256:" + String.format(Locale.ROOT, "%064x", i))
            .toList();
        assertEquals(64, unknown(maximum, AT).sourceRefs().size());
        var tooMany = new ArrayList<>(maximum);
        tooMany.add("sha256:" + "f".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> unknown(tooMany, AT));
        assertThrows(IllegalArgumentException.class, () -> PublicContent.EffectEvidence.of(PublicMaterialRef.of(SOURCES.get(
                                0), PublicMaterialRef.Kind.MESSAGE), value));
    }

    private static EffectEvidence unknown(List<String> sources, Instant at) {
        return EffectEvidence.of(OperationRef.of("s", "o"), EffectObservation.EffectKind.WRITE,
                EffectObservation.EffectKnowledge.UNKNOWN, EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED,
                EffectEvidence.Basis.NATIVE_DISPATCH, sources, at);
    }
}
