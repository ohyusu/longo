package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostgresControlProjectionTest {
    private static final Instant CLOSED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant OBSERVED = CLOSED.plusSeconds(5);

    @Test void neverClaimedResponseExposesOnlyThePublicEvidenceName() throws Exception {
        var command = new PostgresSessionAuthority.Row(Map.of("application", "NOT_APPLIED",
                "disposition_code", "NEVER_CLAIMED_CLOSED", "disposition_revision", 7L,
                "ack_basis", "NEVER_CLAIMED_TERMINAL", "claim_closed_at", Timestamp.from(CLOSED),
                "claim_close_code", "TARGET_TERMINAL", "ack_evidence_ref", "a".repeat(64)));
        var view = PostgresSessionCommands.controlView(null, null, command).orElseThrow();
        assertEquals("NEVER_CLAIMED_CLOSED", view.basis().orElseThrow());
        assertEquals(CLOSED, view.observedAt().orElseThrow());
    }

    @Test void lateEvidenceUsesTheProjectionTimeNotTheEarlierClaimOrNativeTime() {
        for (var schema : List.of("cfa.control-authority-ack/1", PostgresSessionPauses.SCHEMA)) {
            var proof = PostgresSessionMaterials.canonical(Map.of("schema", schema,
                    "observedCut", Map.of("observedAt", WireScalars.microInstant(OBSERVED))));
            assertEquals(OBSERVED, PostgresSessionCommands.evidenceTime(schema, proof));
            assertThrows(SessionAuthorityException.class, () ->
                    PostgresSessionCommands.evidenceTime("cfa.interaction-adoption/1", proof));
        }
        for (var schema : List.of("cfa.interaction-adoption/1", "cfa.interaction-preclusion/1")) {
            var proof = PostgresSessionMaterials.canonical(Map.of("schema", schema,
                    "observedAt", WireScalars.microInstant(CLOSED), "projectedAt", WireScalars.microInstant(OBSERVED)));
            assertEquals(OBSERVED, PostgresSessionCommands.evidenceTime(schema, proof));
        }
    }
}
