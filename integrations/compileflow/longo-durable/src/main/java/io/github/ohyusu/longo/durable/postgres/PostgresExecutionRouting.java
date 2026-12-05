package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Arrays;
import io.github.ohyusu.longo.durable.material.ExecutionRequirement;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.ClaimSelector;
import com.alibaba.compileflow.durable.spi.store.ExecutionRequirementRef;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Frozen supported requirements, shared by native claims and Longo's original queue/control delivery.
 */
final class PostgresExecutionRouting {
    private final boolean registered;
    private final Map<String, ExecutionRequirement> requirements;
    private final String[] references;

    private PostgresExecutionRouting(boolean registered, Map<String, ExecutionRequirement> requirements) {
        this.registered = registered;
        this.requirements = Map.copyOf(requirements);
        if (requirements.size() > 1024) {
            throw new IllegalArgumentException("Execution registration capacity exceeded");
        }
        references = requirements
            .values()
            .stream()
            .map(value -> value.digest().substring(7))
            .sorted()
            .toArray(String[]::new);
    }

    static PostgresExecutionRouting untagged() {
        return new PostgresExecutionRouting(false, Map.of());
    }

    static PostgresExecutionRouting registered(Map<String, ExecutionRequirement> values) {
        return new PostgresExecutionRouting(true, values);
    }

    void configureWorker(DurableProcessEngineConfig.Builder configuration) {
        // The application customizer owns timing and capacity. This assembly owns which work is claimable.
        var worker = configuration.build().getWorker();
        configuration.worker(worker.withClaimSelector(selector()));
    }

    ClaimSelector selector() {
        return registered
                ? ClaimSelector.registered(Set
            .of(references)
            .stream()
            .map(ExecutionRequirementRef::new)
            .collect(Collectors.toUnmodifiableSet()))
                : ClaimSelector.untagged();
    }

    ExecutionRequirement require(String binding) {
        ExecutionRequirement value = requirements.get(binding);
        if (value == null) {
            throw new IllegalStateException("Original execution requirement is unavailable in this worker");
        }
        return value;
    }

    boolean registered() {
        return registered;
    }

    /**
     * Counts this frozen worker registration only; it is not a current qualification or cluster inventory.
     */
    long registeredRequirementCount(String releaseRef) {
        String exact = WireScalars.digest(releaseRef, "releaseRef");
        return requirements
            .values()
            .stream()
            .filter(value -> value.releaseRef().equals(exact))
            .count();
    }

    String runPredicate(String alias) {
        return registered ? alias + ".execution_requirement_ref=ANY(?)" : alias + ".execution_requirement_ref IS NULL";
    }

    /**
     * Internal aliases are fixed call-site constants, never user input. Parameter is always bound.
     */
    String sessionPredicate(String scopeColumn, String sessionColumn) {
        String exact = "SELECT 1 FROM cfa_durable_session_head route WHERE route.scope_id=" + scopeColumn
                + " AND route.session_id=" + sessionColumn;
        return registered
                ? "EXISTS (" + exact + " AND route.execution_requirement_ref=ANY(?))"
                : "NOT EXISTS (" + exact + " AND route.execution_requirement_ref IS NOT NULL)";
    }

    int bind(PreparedStatement statement, int index) throws SQLException {
        if (registered) {
            statement.setArray(index++, statement.getConnection().createArrayOf("text", references));
        }
        return index;
    }

    boolean allowsSession(Connection connection, String scope, String session) throws SQLException {
        try (var query = connection.prepareStatement(
                "SELECT execution_requirement_ref FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?")) {
            query.setString(1, scope);
            query.setString(2, session);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return !registered;
                }
                String ref = rows.getString(1);
                if (rows.next()) {
                    throw new IllegalStateException("Ambiguous execution route");
                }
                return registered ? ref != null && Arrays.binarySearch(references, ref) >= 0 : ref == null;
            }
        }
    }
}
