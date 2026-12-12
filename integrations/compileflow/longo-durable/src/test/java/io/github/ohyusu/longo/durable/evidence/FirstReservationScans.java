package io.github.ohyusu.longo.durable.evidence;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Strict JDBC expectation for the two empty, bounded budget cursors before a Run's first reservation. */
public final class FirstReservationScans {
    private static final Set<String> QUERIES = Set.of(
            "SELECT call_id,attempt_no,reservation,outcome FROM cfa_model_attempt "
                    + "WHERE tenant=? AND run_id=? ORDER BY call_id,attempt_no LIMIT 65537",
            "SELECT call_id,attempt_no,charge_id,usage FROM cfa_model_usage_evidence "
                    + "WHERE tenant=? AND run_id=? ORDER BY call_id,attempt_no,charge_id,digest LIMIT 262145");

    private final Map<Integer, String> binding;
    private final Set<String> configured = new HashSet<>();
    private final Set<String> executed = new HashSet<>();

    public FirstReservationScans(String tenant, String run) {
        binding = Map.of(1, tenant, 2, run);
    }

    public void fetchSize(String sql, int size) {
        assertTrue(QUERIES.contains(sql), sql);
        assertEquals(128, size);
        assertTrue(configured.add(sql), "Duplicate cursor configuration");
    }

    public boolean matches(String sql, Map<Integer, Object> parameters) {
        if (!QUERIES.contains(sql)) return false;
        assertTrue(configured.contains(sql), "Run projection needs a bounded fetch size");
        assertEquals(binding, parameters);
        assertTrue(executed.add(sql), "Duplicate run budget query");
        return true;
    }

    public void assertComplete() {
        assertEquals(QUERIES, executed, "Both projections must precede reservation");
    }
}
