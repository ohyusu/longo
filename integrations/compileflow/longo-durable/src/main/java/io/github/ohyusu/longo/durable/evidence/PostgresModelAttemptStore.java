package io.github.ohyusu.longo.durable.evidence;

import io.github.ohyusu.longo.durable.jdbc.PostgresConnectionScope;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence.AcceptedOutcome;
import io.github.ohyusu.longo.core.model.ModelAttemptUsage;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.core.model.ModelAttemptBudgetException;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tenant-bound cost ledger using short Run-serialized transactions and the database clock.
 */
public final class PostgresModelAttemptStore implements ModelAttemptStore {
    private final DataSource dataSource;
    private final String tenant;
    private final int timeoutSeconds;
    private final boolean managed;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ObjectWriter chargeWriter = json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /**
     * Creates a Model-attempt ledger for one authorized tenant.
     * The Host provides the schema and connections on which this store owns short transactions.
     *
     * @param dataSource the Host-owned source of initially auto-commit connections
     * @param tenant the authorized tenant namespace, non-blank and at most 160 characters
     * @param timeoutSeconds the query timeout, between 1 and 300 seconds
     */
    public PostgresModelAttemptStore(DataSource dataSource, String tenant, int timeoutSeconds) {
        this(dataSource, tenant, timeoutSeconds, false);
    }

    private PostgresModelAttemptStore(DataSource dataSource, String tenant, int timeoutSeconds, boolean managed) {
        this.managed = managed;
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.tenant = text(tenant);
        if (timeoutSeconds < 1 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("Invalid timeout");
        }
        this.timeoutSeconds = timeoutSeconds;
    }

    /** Creates the opt-in original-Run budget gate. @hidden */
    public static PostgresModelAttemptStore managed(DataSource source, String tenant, int timeoutSeconds) {
        return new PostgresModelAttemptStore(source, tenant, timeoutSeconds, true);
    }

    /** Requires an accounting store bound to original Managed Run admission. @hidden */
    public void requireManagedMode() {
        if (!managed) throw new IllegalArgumentException("Managed accounting requires its original strict store");
    }

    /** Verifies the Host supplies the same original database connection domain. @hidden */
    public void requireSource(DataSource source) {
        requireManagedMode();
        if (dataSource != Objects.requireNonNull(source, "source")) throw new IllegalArgumentException("Managed accounting source differs from its original Host source");
    }

    /** Binds the verified original SUBMIT inside its caller-owned Session transaction. @hidden */
    public void bindRun(Connection connection, String runId, String admissionRef, RunLimits limits,
            Instant originalDeadline) throws SQLException {
        requireManagedMode();
        Objects.requireNonNull(connection, "connection");
        if (connection.getAutoCommit()) throw new IllegalArgumentException("Original admission transaction required");
        String original = UUID.fromString(admissionRef).toString();
        if (!original.equals(admissionRef)) throw new IllegalArgumentException("Canonical admission UUID required");
        byte[] encoded = limitsBytes(limits);
        Instant deadline = Objects.requireNonNull(originalDeadline, "originalDeadline");
        lockRun(connection, runId);
        Optional<RunBudget> existing = readBudget(connection, runId);
        if (existing.isPresent()) {
            RunBudget value = existing.orElseThrow();
            if (!value.admissionRef().equals(original) || !Arrays.equals(value.encoded(), encoded)
                    || !value.deadline().equals(deadline)) throw new IllegalStateException("Original Run budget binding changed");
            return;
        }
        try (PreparedStatement check = statement(connection,
                "SELECT 1 FROM cfa_model_attempt WHERE tenant=? AND run_id=? LIMIT 1")) {
            check.setString(1, tenant); check.setString(2, text(runId));
            try (ResultSet rows = check.executeQuery()) {
                if (rows.next()) throw new IllegalStateException("Run attempts predate trusted budget binding");
            }
        }
        try (PreparedStatement insert = statement(connection,
                "INSERT INTO cfa_model_run_budget(tenant,run_id,admission_ref,limits,limits_digest,deadline) VALUES (?,?,?,?,?,?)")) {
            insert.setString(1, tenant); insert.setString(2, text(runId)); insert.setString(3, original);
            insert.setBytes(4, encoded); insert.setString(5, digest(encoded)); insert.setString(6, deadline.toString());
            insert.executeUpdate();
        }
    }

    /** Checks identity only; original outcomes remain readable after their deadline. @hidden */
    public void requireBoundRun(ModelCallContext context) {
        requireManagedMode();
        transaction(context.runId().value(), c -> { requireBudget(c, context); return null; });
    }

    /** Reads the immutable logical decision without a new reservation or Provider call. @hidden */
    public Optional<AcceptedOutcome> selectedOutcome(String requestBinding, ModelCallContext context) {
        requireManagedMode();
        return transaction(context.runId().value(), c -> {
            requireBudget(c, context);
            return selected(c, requestBinding, context);
        });
    }

    /** Authenticates an original admission refusal or a committed logical budget refusal. @hidden */
    public boolean isManagedBudgetFailure(String requestBinding, ModelCallContext context,
            ModelExecutionException failure) {
        requireManagedMode();
        Objects.requireNonNull(failure, "failure");
        if (failure.kind() != ModelFailureKind.KNOWN_FAILURE) return false;
        if (failure.getCause() instanceof BudgetRefusal marker && marker.owner == this
                && marker.runId.equals(context.runId().value()) && marker.callId.equals(context.turnId().value())
                && marker.binding.equals(requestBinding) && marker.code.equals(failure.errorCode())) return true;
        return logicalBudgetRejection(requestBinding, context, failure.errorCode(), Optional.empty());
    }

    /** Pure original-row read; a Provider's same-named failure has no logical response. @hidden */
    public boolean originalBudgetRejection(String requestBinding, ModelCallContext context, AcceptedOutcome outcome) {
        requireManagedMode();
        Objects.requireNonNull(outcome, "outcome");
        return outcome.failureCode().map(code -> logicalBudgetRejection(requestBinding, context, code,
                Optional.of(outcome.observedAt()))).orElse(false);
    }

    private boolean logicalBudgetRejection(String requestBinding, ModelCallContext context, String code,
            Optional<Instant> observedAt) {
        return transaction(context.runId().value(), c -> {
            requireBudget(c, context);
            try (PreparedStatement query = statement(c,
                    "SELECT request_binding,decision,reason_code,response_digest,physical_observed_at FROM cfa_model_logical_result WHERE tenant=? AND run_id=? AND call_id=? AND response IS NOT NULL")) {
                query.setString(1, tenant); query.setString(2, context.runId().value()); query.setString(3, context.turnId().value());
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next()) return false;
                    if (!requestBinding.equals(row.getString(1))) throw new IllegalStateException("Logical budget request binding conflict");
                    return "REJECT".equals(row.getString(2)) && code.equals(row.getString(3))
                            && row.getString(4) != null
                            && (observedAt.isEmpty() || observedAt.orElseThrow().equals(row.getTimestamp(5).toInstant()));
                }
            }
        });
    }

    /** Selects the final Accounted response once, after original physical facts were persisted. @hidden */
    public AcceptedOutcome selectOutcome(String requestBinding, ModelCallContext context, AcceptedOutcome physical) {
        requireManagedMode();
        Objects.requireNonNull(physical, "physical");
        return transaction(context.runId().value(), c -> {
            RunBudget budget = requireBudget(c, context);
            Optional<AcceptedOutcome> winner = selected(c, requestBinding, context);
            if (winner.isPresent()) return winner.orElseThrow();
            List<AttemptEvidence> facts = observeCall(c, new Identity(context.runId().value(), context.turnId().value(), 1));
            Attempt accepted = null;
            for (AttemptEvidence fact : facts) {
                Attempt attempt = fact.attempt();
                if (!attempt.reservation().bindingDigest().equals(requestBinding)) throw new IllegalStateException("Logical request binding changed");
                if (attempt.outcome() == Outcome.KNOWN_RESPONSE
                        && attempt.acceptedAt().orElseThrow().equals(physical.observedAt())) accepted = attempt;
                if (attempt.outcome() == Outcome.KNOWN_FAILURE
                        && attempt.failure().orElseThrow().observedAt().equals(physical.observedAt())
                        && physical.failureCode().filter(attempt.accountedFailureCode()::equals).isPresent()) accepted = attempt;
            }
            if (accepted == null) throw new IllegalStateException("Logical selection requires original accepted physical evidence");
            long characters = physical.response().map(AgentModelBudget::outputCharacters).orElse(0L);
            String refusal = physical.failureCode().orElse(null);
            Instant selectedAt = now(c);
            if (refusal == null) {
                if (!physical.observedAt().isBefore(budget.deadline()) || !physical.observedAt().isBefore(context.deadline())) refusal = "budget.duration";
                else refusal = usageRefusal(c, context.runId().value(), budget.limits(), context.turnId().value(), characters);
            }
            byte[] response = physical.response().map(value -> json.writeValueAsBytes(AgentObservationCodec.encodeResponse(value))).orElse(null);
            if (response != null && response.length > 16777216) throw new IllegalArgumentException("Logical response exceeds 16 MiB");
            ModelUsage usage = physical.response().map(ModelResponse::usage).orElse(physical.usage());
            Optional<String> provider = physical.response().flatMap(ModelResponse::providerResponseId).or(() -> physical.providerResponseId());
            try (PreparedStatement insert = statement(c,
                    "INSERT INTO cfa_model_logical_result(tenant,run_id,call_id,request_binding,attempt_no,response,response_digest,output_characters,decision,reason_code,physical_observed_at,selected_at,provider_response_id,usage) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, tenant); insert.setString(2, context.runId().value()); insert.setString(3, context.turnId().value());
                insert.setString(4, requestBinding); insert.setInt(5, accepted.reservation().identity().number());
                insert.setBytes(6, response); insert.setString(7, response == null ? null : digest(response));
                insert.setLong(8, characters); insert.setString(9, refusal == null ? "ALLOW" : "REJECT"); insert.setString(10, refusal);
                insert.setTimestamp(11, Timestamp.from(physical.observedAt())); insert.setTimestamp(12, Timestamp.from(selectedAt));
                insert.setString(13, provider.orElse(null)); insert.setBytes(14, json.writeValueAsBytes(AgentObservationCodec.encodeUsage(usage)));
                insert.executeUpdate();
            }
            return selected(c, requestBinding, context).orElseThrow();
        });
    }

    private Optional<AcceptedOutcome> selected(Connection c, String requestBinding, ModelCallContext context) throws SQLException {
        try (PreparedStatement query = statement(c,
                "SELECT request_binding,response,response_digest,decision,reason_code,physical_observed_at,provider_response_id,usage FROM cfa_model_logical_result WHERE tenant=? AND run_id=? AND call_id=?")) {
            query.setString(1, tenant); query.setString(2, context.runId().value()); query.setString(3, context.turnId().value());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                if (!requestBinding.equals(row.getString(1))) throw new IllegalStateException("Logical result request binding conflict");
                byte[] response = row.getBytes(2);
                if (response != null && !digest(response).equals(row.getString(3))) throw new IllegalStateException("Logical response digest mismatch");
                boolean allowed = "ALLOW".equals(row.getString(4));
                return Optional.of(new AcceptedOutcome(allowed ? Optional.of(AgentObservationCodec.decodeResponse(json.readValue(response, Map.class), "logicalResponse")) : Optional.empty(),
                        allowed ? Optional.empty() : Optional.of(row.getString(5)), row.getTimestamp(6).toInstant(),
                        Optional.ofNullable(row.getString(7)), AgentObservationCodec.decodeUsage(json.readValue(row.getBytes(8), Map.class))));
            }
        }
    }

    private void checkManagedReservation(Connection c, Reservation reservation) throws SQLException {
        RunBudget budget = readBudget(c, reservation.identity().runId()).orElseThrow(() -> new IllegalStateException("Original Run budget binding is absent"));
        if (reservation.runCostLimit().compareTo(budget.limits().maxCost()) != 0
                || reservation.responseDeadline().isAfter(budget.deadline())) throw new IllegalStateException("Reservation differs from original Run budget");
        String runId = reservation.identity().runId();
        try (PreparedStatement query = statement(c,
                "SELECT count(DISTINCT call_id),count(*) FILTER (WHERE call_id=?) FROM cfa_model_attempt WHERE tenant=? AND run_id=?")) {
            query.setString(1, reservation.identity().callId()); query.setString(2, tenant); query.setString(3, runId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                if (rows.getLong(2) == 0 && rows.getLong(1) >= budget.limits().maxProviderTurns()) throw refused("budget.provider-turns", reservation);
            }
        }
        if (!now(c).isBefore(budget.deadline())) throw refused("budget.duration", reservation);
        String failure = usageRefusal(c, runId, budget.limits(), null, 0);
        if (failure != null) throw refused(failure, reservation);
    }

    private String usageRefusal(Connection c, String runId, RunLimits limits, String selecting, long newCharacters) throws SQLException {
        Map<String, Long> settled = new LinkedHashMap<>();
        try (PreparedStatement query = statement(c, "SELECT call_id,output_characters FROM cfa_model_logical_result WHERE tenant=? AND run_id=?")) {
            query.setString(1, tenant); query.setString(2, runId);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) settled.put(rows.getString(1), rows.getLong(2)); }
        }
        long input = 0, output = 0, characters = newCharacters;
        BigDecimal cost = BigDecimal.ZERO;
        boolean inputReported = true, outputReported = true, costReported = true;
        try {
            for (long value : settled.values()) characters = Math.addExact(characters, value);
            for (var call : runUsage(c, runId)) {
                ModelAttemptUsage.Projection projection = call.projection();
                if (projection.overflow()) return "budget.usage-overflow";
                ModelUsage usage = projection.usage();
                input = Math.addExact(input, usage.inputTokens()); output = Math.addExact(output, usage.outputTokens()); cost = cost.add(usage.cost());
                boolean complete = settled.containsKey(call.id()) || call.id().equals(selecting)
                        || call.lastOutcome() == Outcome.UNKNOWN;
                if (complete) {
                    inputReported &= usage.inputTokensReported(); outputReported &= usage.outputTokensReported(); costReported &= usage.costReported();
                }
            }
        } catch (ArithmeticException overflow) { return "budget.usage-overflow"; }
        try { AgentModelBudget.enforceUsage(limits, new ModelUsage(input, output, cost, inputReported, outputReported, costReported), characters); }
        catch (AgentLoopState.Failure failure) { return failure.reasonCode(); }
        return null;
    }

    private record CallUsage(String id, Outcome lastOutcome, ModelAttemptUsage.Projection projection) {}

    // Both ordered cursors are consumed under the same Run lock. Keep only one call's versions
    // in memory at a time and leave response bodies out of budget checks entirely.
    private List<CallUsage> runUsage(Connection c, String runId) throws SQLException {
        var calls = new ArrayList<CallUsage>();
        try (var attempts = statement(c, "SELECT call_id,attempt_no,reservation,outcome FROM cfa_model_attempt "
                        + "WHERE tenant=? AND run_id=? ORDER BY call_id,attempt_no LIMIT 65537");
                var observations = statement(c, "SELECT call_id,attempt_no,charge_id,usage FROM cfa_model_usage_evidence "
                        + "WHERE tenant=? AND run_id=? ORDER BY call_id,attempt_no,charge_id,digest LIMIT 262145")) {
            for (var query : List.of(attempts, observations)) {
                query.setString(1, tenant);
                query.setString(2, runId);
                query.setFetchSize(128);
            }
            try (var rows = attempts.executeQuery(); var usage = observations.executeQuery()) {
                boolean hasAttempt = rows.next(), hasUsage = usage.next();
                int attemptCount = 0, observationCount = 0;
                while (hasAttempt) {
                    String call = rows.getString(1);
                    var evidence = new ArrayList<List<UsageObservation>>();
                    Outcome outcome;
                    do {
                        if (++attemptCount > 65536) throw new IllegalStateException("Run attempt bound exceeded");
                        int number = rows.getInt(2);
                        if (number != evidence.size() + 1 || number > 16)
                            throw new IllegalStateException("Logical-call attempt sequence is not contiguous and bounded");
                        if (!decode(rows.getBytes(3)).identity().equals(new Identity(runId, call, number)))
                            throw new IllegalStateException("Logical-call reservation identity differs from its original row");
                        outcome = Outcome.valueOf(rows.getString(4));
                        var values = new ArrayList<UsageObservation>();
                        while (hasUsage && call.equals(usage.getString(1)) && number == usage.getInt(2)) {
                            if (++observationCount > 262144) throw new IllegalStateException("Run usage evidence bound exceeded");
                            if (values.size() >= 256 * 16)
                                throw new IllegalStateException("Attempt usage evidence bound exceeded");
                            values.add(new UsageObservation(usage.getString(3),
                                    AgentObservationCodec.decodeUsage(json.readValue(usage.getBytes(4), Map.class))));
                            hasUsage = usage.next();
                        }
                        evidence.add(values);
                        hasAttempt = rows.next();
                    } while (hasAttempt && call.equals(rows.getString(1)));
                    calls.add(new CallUsage(call, outcome, ModelAttemptUsage.projectObservations(evidence)));
                }
                if (hasUsage) throw new IllegalStateException("Usage evidence has no original logical-call reservation");
            }
        }
        return calls;
    }

    private RunBudget requireBudget(Connection c, ModelCallContext context) throws SQLException {
        RunBudget budget = readBudget(c, context.runId().value()).orElseThrow(() -> new IllegalStateException("Original Run budget binding is absent"));
        if (context.singlePhysicalAttempt() || !Arrays.equals(budget.encoded(), limitsBytes(context.runLimits()))
                || context.deadline().isAfter(budget.deadline())) throw new IllegalStateException("Call differs from original Run budget binding");
        return budget;
    }

    private Optional<RunBudget> readBudget(Connection c, String runId) throws SQLException {
        try (PreparedStatement query = statement(c, "SELECT admission_ref,limits,limits_digest,deadline FROM cfa_model_run_budget WHERE tenant=? AND run_id=?")) {
            query.setString(1, tenant); query.setString(2, text(runId));
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                byte[] encoded = row.getBytes(2);
                if (!digest(encoded).equals(row.getString(3))) throw new IllegalStateException("Original Run limits digest mismatch");
                Map<String, Object> fields = json.readValue(encoded, Map.class);
                if (!"cfa.model-run-budget/1".equals(fields.get("schema")) || fields.size() != 2) throw new IllegalStateException("Original Run limits schema mismatch");
                RunLimits limits = AgentRunLimitsCodec.decode((Map<String, Object>) fields.get("limits"));
                if (!Arrays.equals(encoded, limitsBytes(limits))) throw new IllegalStateException("Original Run limits are not canonical");
                return Optional.of(new RunBudget(row.getString(1), encoded, limits, Instant.parse(row.getString(4))));
            }
        }
    }

    private byte[] limitsBytes(RunLimits limits) {
        Map<String, Object> value = new LinkedHashMap<>(); value.put("schema", "cfa.model-run-budget/1");
        value.put("limits", new TreeMap<>(AgentRunLimitsCodec.encode(limits)));
        return json.writeValueAsBytes(value);
    }

    private void lockRun(Connection c, String runId) throws SQLException {
        try (PreparedStatement lock = statement(c, "SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
            lock.setString(1, tenant.length() + ":" + tenant + ":" + text(runId)); lock.execute();
        }
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private ModelExecutionException refused(String code, Reservation reservation) {
        return new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, code, code,
                new BudgetRefusal(this, reservation, code), Optional.empty());
    }

    /** Unforgeable in-process provenance; it is not a Provider error-code namespace. */
    private static final class BudgetRefusal extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient PostgresModelAttemptStore owner;
        private final String runId;
        private final String callId;
        private final String binding;
        private final String code;

        private BudgetRefusal(PostgresModelAttemptStore owner, Reservation reservation, String code) {
            super(code, null, false, false);
            this.owner = owner;
            this.runId = reservation.identity().runId();
            this.callId = reservation.identity().callId();
            this.binding = reservation.bindingDigest();
            this.code = code;
        }
    }

    private record RunBudget(String admissionRef, byte[] encoded, RunLimits limits, Instant deadline) {}

    @Override
    public boolean reserve(Reservation reservation) {
        byte[] encoded = encode(reservation);
        return transaction(reservation.identity().runId(), connection -> {
            Identity id = reservation.identity();
            Optional<Attempt> current = find(connection, id);
            if (current.isPresent()) {
                if (!sameRequest(current.orElseThrow().reservation(), reservation)) {
                    throw new IllegalStateException("Attempt binding conflict");
                }
                return false;
            }
            if (managed) checkManagedReservation(connection, reservation);
            try (PreparedStatement query = statement(connection,
                    "SELECT count(*), COALESCE(sum(decision_cost),0), min(run_cost_limit), max(run_cost_limit) "
                    + "FROM cfa_model_attempt WHERE tenant=? AND run_id=?")) {
                query.setString(1, tenant);
                query.setString(2, id.runId());
                try (ResultSet result = query.executeQuery()) {
                    result.next();
                    if (result.getLong(1) >= 65536) {
                        if (managed) throw refused("budget.physical-attempts", reservation);
                        throw new ModelAttemptBudgetException("Run attempt bound exhausted");
                    }
                    if (result.getLong(1) > 0
                            && (result.getBigDecimal(3).compareTo(reservation.runCostLimit()) != 0
                            || result.getBigDecimal(4).compareTo(reservation.runCostLimit()) != 0)) {
                        throw new IllegalStateException("Run budget identity changed");
                    }
                    if (result
                        .getBigDecimal(2)
                        .add(reservation.cost().amount())
                        .compareTo(reservation.runCostLimit()) > 0) {
                        if (managed) throw refused("budget.cost", reservation);
                        throw new ModelAttemptBudgetException("Model attempt reservation exceeds the Run cost budget");
                    }
                }
            }
            if (id.number() > 1) {
                Attempt previous =
                        find(connection, new Identity(id.runId(), id.callId(), id.number() - 1)).orElseThrow();
                if (!previous.reservation().bindingDigest().equals(reservation.bindingDigest())
                        || !previous.reservation().policy().equals(reservation.policy())) {
                    throw new IllegalStateException("Logical call binding changed");
                }
                if (previous.outcome() == Outcome.KNOWN_FAILURE
                        && (previous.failure().orElseThrow().retryNotBefore().isEmpty()
                        || now(connection).isBefore(previous.failure().orElseThrow().retryNotBefore().orElseThrow()))) {
                    throw new IllegalStateException("Known failure does not yet permit retry");
                }
                if (previous.outcome() != Outcome.NO_USABLE_RESPONSE && previous.outcome() != Outcome.KNOWN_FAILURE) {
                    throw new IllegalStateException("Previous attempt does not permit retry");
                }
            }
            if (!now(connection).isBefore(reservation.responseDeadline())) {
                throw new IllegalStateException("Attempt deadline passed");
            }
            try (PreparedStatement insert = statement(connection,
                    "INSERT INTO cfa_model_attempt(tenant,run_id,call_id,attempt_no,reservation,outcome,decision_cost,run_cost_limit,response_deadline) "
                    + "VALUES (?,?,?,?,?,'OPEN',?,?,?)")) {
                identity(insert, id);
                insert.setBytes(5, encoded);
                insert.setBigDecimal(6, reservation.cost().amount());
                insert.setBigDecimal(7, reservation.runCostLimit());
                insert.setTimestamp(8, Timestamp.from(reservation.responseDeadline()));
                insert.executeUpdate();
            }
            return true;
        });
    }

    @Override
    public Optional<Attempt> find(Identity id) {
        return transaction(id.runId(), c -> find(c, id));
    }

    @Override
    public List<AttemptEvidence> observeCall(String runId, String callId) {
        Identity selected = new Identity(runId, callId, 1);
        return transaction(selected.runId(), connection -> observeCall(connection, selected));
    }

    /**
     * Reads original managed facts in the caller's writable source transaction.
     * No connection is acquired, configured, completed or closed here.
     * @hidden
     */
    public List<AttemptEvidence> observeCall(Connection connection, ModelCallContext context) throws SQLException {
        requireManagedMode();
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(context, "context");
        if (connection.getAutoCommit() || connection.isReadOnly()
                || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
            throw new IllegalArgumentException("Original writable READ_COMMITTED source transaction required");
        }
        Identity selected = new Identity(context.runId().value(), context.turnId().value(), 1);
        lockRun(connection, selected.runId());
        requireBudget(connection, context);
        return observeCall(connection, selected);
    }

    private List<AttemptEvidence> observeCall(Connection connection, Identity selected) throws SQLException {
            List<Attempt> attempts = new ArrayList<>();
            try (PreparedStatement query = statement(connection,
                    "SELECT reservation,outcome,response,decision_cost,accepted_at,failure_code,retry_not_"
                    + "before,failure_observed_at,failure_provider_response_id,failure_usage,attempt_no "
                    + "FROM cfa_model_attempt WHERE tenant=? AND run_id=? AND call_id=? ORDER BY attempt_no LIMIT 17")) {
                query.setString(1, tenant);
                query.setString(2, selected.runId());
                query.setString(3, selected.callId());
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        int number = rows.getInt(11);
                        if (number != attempts.size() + 1 || number > 16) {
                            throw new IllegalStateException("Logical-call attempt sequence is not contiguous and bounded");
                        }
                        Attempt current = attempt(rows);
                        if (!current.reservation().identity().equals(new Identity(selected.runId(), selected.callId(), number))) {
                            throw new IllegalStateException("Logical-call reservation identity differs from its original row");
                        }
                        attempts.add(current);
                    }
                }
            }
            List<List<UsageObservation>> observations = new ArrayList<>();
            for (int number = 0; number < attempts.size(); number++) observations.add(new ArrayList<>());
            try (PreparedStatement query = statement(connection,
                    "SELECT attempt_no,charge_id,usage FROM cfa_model_usage_evidence WHERE tenant=? AND run_id=? "
                    + "AND call_id=? ORDER BY attempt_no,charge_id,digest LIMIT 65537")) {
                query.setString(1, tenant);
                query.setString(2, selected.runId());
                query.setString(3, selected.callId());
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        int number = rows.getInt(1);
                        if (number < 1 || number > attempts.size()) {
                            throw new IllegalStateException("Usage evidence has no original logical-call reservation");
                        }
                        List<UsageObservation> values = observations.get(number - 1);
                        if (values.size() >= 256 * 16) {
                            throw new IllegalStateException("Attempt usage evidence bound exceeded");
                        }
                        values.add(new UsageObservation(rows.getString(2),
                                AgentObservationCodec.decodeUsage(json.readValue(rows.getBytes(3), Map.class))));
                    }
                }
            }
            List<AttemptEvidence> result = new ArrayList<>();
            for (int number = 0; number < attempts.size(); number++) {
                result.add(new AttemptEvidence(attempts.get(number), observations.get(number)));
            }
            return List.copyOf(result);
    }

    @Override
    public Attempt respond(Identity id, ModelResponse response) {
        byte[] bytes = chargeWriter.writeValueAsBytes(AgentObservationCodec.encodeResponse(response));
        if (bytes.length > 16777216) {
            throw new IllegalArgumentException("Response evidence exceeds 16 MiB");
        }
        return transaction(id.runId(), connection -> {
            Attempt current = find(connection, id).orElseThrow();
            recordUsage(connection, id, response.providerResponseId().orElse("response"), response.usage(), bytes);
            if (current.outcome() != Outcome.OPEN) {
                return current;
            }
            BigDecimal cost = response.usage().costReported() ? response.usage().cost()
                : current.decisionCost().max(response.usage().cost());
            Instant acceptedAt = now(connection);
            update(connection, id, Outcome.KNOWN_RESPONSE, bytes, cost, acceptedAt, Optional.empty());
            return new Attempt(current.reservation(), Outcome.KNOWN_RESPONSE, Optional.of(response), cost,
                    Optional.of(acceptedAt), Optional.empty());
        });
    }

    @Override
    public Attempt closeWindow(Identity id) {
        return transaction(id.runId(), connection -> {
            Attempt current = find(connection, id).orElseThrow();
            if (!current.reservation().policy().generationOnly()) {
                throw new IllegalStateException("Only GENERATION_ONLY may close a window");
            }
            if (current.outcome() != Outcome.OPEN) {
                return current;
            }
            if (now(connection).isBefore(current.reservation().responseDeadline())) {
                return current;
            }
            update(connection, id, Outcome.NO_USABLE_RESPONSE, null, current.decisionCost(), null, Optional.empty());
            return new Attempt(current.reservation(), Outcome.NO_USABLE_RESPONSE, Optional.empty(),
                    current.decisionCost(), Optional.empty(), Optional.empty());
        });
    }

    @Override
    public Attempt fail(Identity id, Optional<String> knownFailureCode, Duration retryAfter,
            Optional<String> providerResponseId, ModelUsage usage) {
        return settleFailure(id, knownFailureCode, retryAfter, providerResponseId, usage, false);
    }

    @Override
    public Attempt cancelBeforeDispatch(Identity id) {
        return settleFailure(id, Optional.of("MODEL_ATTEMPT_CANCELLED"), Duration.ZERO, Optional.empty(),
                ModelUsage.zero(), true);
    }

    private Attempt settleFailure(Identity id, Optional<String> knownFailureCode, Duration retryAfter,
            Optional<String> providerResponseId, ModelUsage usage, boolean stoppedBeforeDispatch) {
        Objects.requireNonNull(providerResponseId, "providerResponseId");
        Objects.requireNonNull(usage, "usage");
        return transaction(id.runId(), connection -> {
            Attempt current = find(connection, id).orElseThrow();
            if (providerResponseId.isPresent() || !usage.equals(ModelUsage.unreported())) {
                recordUsage(connection, id, providerResponseId.orElse("response"), usage, null);
            }
            if (current.outcome() != Outcome.OPEN) {
                return current;
            }
            Instant observedAt = now(connection);
            var decision = stoppedBeforeDispatch
                    ? Optional.of(new FailureDecision(knownFailureCode.orElseThrow(), observedAt, Optional.empty(),
                            providerResponseId, usage))
                    : ModelAttemptStore.failureDecision(current.reservation(), knownFailureCode, retryAfter,
                            observedAt, providerResponseId, usage);
            Outcome outcome = decision.isPresent() ? Outcome.KNOWN_FAILURE : Outcome.UNKNOWN;
            BigDecimal charged = decision.isPresent() && usage.costReported() ? usage.cost()
                : current.decisionCost().max(usage.cost());
            update(connection, id, outcome, null, charged, null, decision);
            return new Attempt(current.reservation(), outcome, Optional.empty(), charged, Optional.empty(), decision);
        });
    }

    @Override
    public void recordUsage(Identity id, String chargeId, ModelUsage usage) {
        transaction(id.runId(), c -> {
            find(c, id).orElseThrow();
            recordUsage(c, id, chargeId, usage, null);
            return null;
        });
    }

    @Override
    public UsageView usage(String runId) {
        return transaction(text(runId), connection -> {
            Map<Identity, BigDecimal> decisions = new LinkedHashMap<>();
            BigDecimal limit = null;
            try (PreparedStatement query = statement(connection,
                    "SELECT call_id,attempt_no,decision_cost,run_cost_limit FROM cfa_model_attempt WHERE tenant=? AND run_id=? LIMIT 65537")) {
                query.setString(1, tenant);
                query.setString(2, runId);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        decisions.put(new Identity(runId, rows.getString(1), rows.getInt(2)), rows.getBigDecimal(3));
                        limit = rows.getBigDecimal(4);
                    }
                }
            }
            if (decisions.size() > 65536) {
                throw new IllegalStateException("Run attempt bound exceeded");
            }
            Map<Identity, Map<String, List<ModelUsage>>> charges = new LinkedHashMap<>();
            try (PreparedStatement query = statement(connection,
                    "SELECT call_id,attempt_no,charge_id,usage FROM cfa_model_usage_evidence WHERE tenant=? "
                    + "AND run_id=? ORDER BY digest LIMIT 262145")) {
                query.setString(1, tenant);
                query.setString(2, runId);
                int count = 0;
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        if (++count > 262144) {
                            throw new IllegalStateException("Run usage evidence bound exceeded");
                        }
                        Identity id = new Identity(runId, rows.getString(1), rows.getInt(2));
                        charges
                            .computeIfAbsent(id, ignored -> new LinkedHashMap<>())
                            .computeIfAbsent(rows.getString(3), ignored -> new ArrayList<>())
                            .add(AgentObservationCodec.decodeUsage(json.readValue(rows.getBytes(4), Map.class)));
                    }
                }
            }
            BigDecimal observed = BigDecimal.ZERO, decision = BigDecimal.ZERO;
            boolean conflict = false;
            List<Identity> unknown = new ArrayList<>();
            for (var entry : decisions.entrySet()) {
                decision = decision.add(entry.getValue());
                boolean complete = !charges.getOrDefault(entry.getKey(), Map.of()).isEmpty();
                for (var values : charges.getOrDefault(entry.getKey(), Map.of()).values()) {
                    var charge = ModelAttemptUsage.chargeCost(values);
                    observed = observed.add(charge.amount());
                    complete &= charge.complete();
                    conflict |= charge.conflict();
                }
                if (!complete) {
                    unknown.add(entry.getKey());
                }
            }
            return new UsageView(observed, decision, unknown, conflict, limit != null && observed.compareTo(limit) > 0);
        });
    }

    private void recordUsage(Connection c, Identity id, String chargeId, ModelUsage usage, byte[] response)
            throws SQLException {
        if (chargeId == null || chargeId.isBlank() || chargeId.length() > 512) {
            throw new IllegalArgumentException("Invalid charge identity");
        }
        byte[] bytes = chargeWriter.writeValueAsBytes(AgentObservationCodec.encodeUsage(usage));
        if (bytes.length > 4096) {
            throw new IllegalArgumentException("Usage evidence exceeds bound");
        }
        byte[] digestBytes = response == null ? bytes : concat(bytes, response);
        String digest = EvidenceDigests.sha256(digestBytes);
        try (PreparedStatement check = statement(c,
                "SELECT count(*),count(DISTINCT charge_id),count(*) FILTER (WHERE charge_id=?),count(*) "
                + "FILTER (WHERE charge_id=? AND digest=?) FROM cfa_model_usage_evidence WHERE tenant=? AND "
                + "run_id=? AND call_id=? AND attempt_no=?")) {
            check.setString(1, chargeId);
            check.setString(2, chargeId);
            check.setString(3, digest);
            check.setString(4, tenant);
            check.setString(5, id.runId());
            check.setString(6, id.callId());
            check.setInt(7, id.number());
            try (ResultSet row = check.executeQuery()) {
                row.next();
                long chargeVersions = row.getLong(3);
                if (row.getLong(4) > 0 || (chargeVersions > 0 && containsLegacyCharge(c, id, chargeId, bytes, response))) {
                    return;
                }
                if (chargeVersions >= 16 || (chargeVersions == 0 && row.getLong(2) >= 256)) {
                    throw new IllegalStateException("Attempt usage evidence bound exhausted");
                }
            }
        }
        try (PreparedStatement insert = statement(c,
                "INSERT INTO cfa_model_usage_evidence(tenant,run_id,call_id,attempt_no,charge_id,digest,"
                + "usage,response) VALUES(?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")) {
            identity(insert, id);
            insert.setString(5, chargeId);
            insert.setString(6, digest);
            insert.setBytes(7, bytes);
            insert.setBytes(8, response);
            insert.executeUpdate();
        }
    }

    // Earlier writers hashed JSON object keys in JVM iteration order. Match those immutable rows
    // before charging another version, including when the charge is already at its version limit.
    private boolean containsLegacyCharge(Connection connection, Identity id, String chargeId, byte[] usage,
            byte[] response) throws SQLException {
        try (PreparedStatement query = statement(connection,
                "SELECT usage,response FROM cfa_model_usage_evidence WHERE tenant=? AND run_id=? AND call_id=? "
                        + "AND attempt_no=? AND charge_id=? AND octet_length(usage)=? "
                        + "AND COALESCE(octet_length(response),-1)=?")) {
            identity(query, id);
            query.setString(5, chargeId);
            query.setInt(6, usage.length);
            query.setInt(7, response == null ? -1 : response.length);
            query.setFetchSize(1);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (sameChargeDocument(usage, rows.getBytes(1))
                            && (response == null || sameChargeDocument(response, rows.getBytes(2)))) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private boolean sameChargeDocument(byte[] canonical, byte[] stored) {
        return Arrays.equals(canonical, stored)
                || Arrays.equals(canonical, chargeWriter.writeValueAsBytes(json.readValue(stored, Map.class)));
    }

    private Optional<Attempt> find(Connection c, Identity id) throws SQLException {
        try (PreparedStatement query = statement(c,
                "SELECT reservation,outcome,response,decision_cost,accepted_at,failure_code,retry_not_"
                + "before,failure_observed_at,failure_provider_response_id,failure_usage FROM cfa_model_attempt "
                + "WHERE tenant=? AND run_id=? AND call_" + "id=? AND attempt_no=?")) {
            identity(query, id);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                return Optional.of(attempt(row));
            }
        }
    }

    private Attempt attempt(ResultSet row) throws SQLException {
        byte[] response = row.getBytes(3);
        return new Attempt(decode(row.getBytes(1)), Outcome.valueOf(row.getString(2)),
                response == null
                ? Optional.empty()
                : Optional.of(AgentObservationCodec.decodeResponse(json.readValue(response, Map.class), "response")),
                row.getBigDecimal(4), Optional.ofNullable(row.getTimestamp(5)).map(Timestamp::toInstant),
                row.getString(6) == null
                ? Optional.empty()
                : Optional.of(new FailureDecision(row.getString(6), row.getTimestamp(8).toInstant(),
                        Optional.ofNullable(row.getTimestamp(7)).map(Timestamp::toInstant),
                        Optional.ofNullable(row.getString(9)),
                        row.getBytes(10) == null
                        ? ModelUsage.unreported()
                        : AgentObservationCodec.decodeUsage(json.readValue(row.getBytes(10), Map.class)))));
    }

    private void update(Connection c, Identity id, Outcome outcome, byte[] response, BigDecimal decision,
            Instant acceptedAt, Optional<FailureDecision> failure) throws SQLException {
        try (PreparedStatement update = statement(c,
                "UPDATE cfa_model_attempt SET outcome=?,response=?,decision_cost=?,accepted_at=?,failure_"
                + "code=?,retry_not_before=?,failure_observed_at=?,failure_provider_response_id=?,failure_usage=? "
                + "WHERE tenant=? AND run_id=? AND call_id=? " + "AND attempt_no=?")) {
            update.setString(1, outcome.name());
            update.setBytes(2, response);
            update.setBigDecimal(3, decision);
            update.setTimestamp(4, acceptedAt == null ? null : Timestamp.from(acceptedAt));
            update.setString(5, failure.map(FailureDecision::errorCode).orElse(null));
            update.setTimestamp(6, failure.flatMap(FailureDecision::retryNotBefore).map(Timestamp::from).orElse(null));
            update.setTimestamp(7, failure.map(FailureDecision::observedAt).map(Timestamp::from).orElse(null));
            update.setString(8, failure.flatMap(FailureDecision::providerResponseId).orElse(null));
            update.setBytes(9,
                    failure
                        .map(value -> json.writeValueAsBytes(AgentObservationCodec.encodeUsage(value.usage())))
                        .orElse(null));
            update.setString(10, tenant);
            update.setString(11, id.runId());
            update.setString(12, id.callId());
            update.setInt(13, id.number());
            update.executeUpdate();
        }
    }

    private byte[] encode(Reservation r) {
        return json.writeValueAsBytes(Map.of("runId", r.identity().runId(), "callId", r.identity().callId(), "attempt",
                r.identity().number(), "binding", r.bindingDigest(), "policy",
                Map.of("identity", r.policy().identity(), "mode", r.policy().costMode().name(), "generationOnly",
                        r.policy().generationOnly(), "window", r.policy().responseWindow().toString(), "attempts",
                        r.policy().maxAttempts(), "retryCodes",
                        r.policy().retryableFailureCodes().stream().sorted().toList()), "cost",
                r.cost().amount().toPlainString(), "upperBound", r.cost().trustedUpperBound(), "limit",
                r.runCostLimit().toPlainString(), "deadline", r.responseDeadline().toString()));
    }

    private Reservation decode(byte[] bytes) {
        Map<String, Object> r = AgentObservationCodec.map(json.readValue(bytes, Map.class), "reservation");
        Map<String, Object> p = AgentObservationCodec.map(r.get("policy"), "policy");
        @SuppressWarnings("unchecked")
        List<String> codes = (List<String>) p.get("retryCodes");
        return new Reservation(new Identity((String) r.get("runId"), (String) r.get("callId"),
                        ((Number) r.get("attempt")).intValue()), (String) r.get("binding"),
                new ModelAttemptPolicy((String) p.get("identity"),
                        ModelAttemptPolicy.CostMode.valueOf((String) p.get("mode")), (Boolean) p.get("generationOnly"),
                        Duration.parse((String) p.get("window")), ((Number) p.get("attempts")).intValue(),
                        Set.copyOf(codes)),
                new ModelAttemptCost(new BigDecimal((String) r.get("cost")), (Boolean) r.get("upperBound")),
                new BigDecimal((String) r.get("limit")), Instant.parse((String) r.get("deadline")));
    }

    private Instant now(Connection c) throws SQLException {
        try (PreparedStatement q = statement(c, "SELECT clock_timestamp()");
                ResultSet r = q.executeQuery()) {
            r.next();
            return r.getTimestamp(1).toInstant();
        }
    }

    private PreparedStatement statement(Connection c, String sql) throws SQLException {
        PreparedStatement s = c.prepareStatement(sql);
        s.setQueryTimeout(timeoutSeconds);
        return s;
    }

    private void identity(PreparedStatement s, Identity id) throws SQLException {
        s.setString(1, tenant);
        s.setString(2, id.runId());
        s.setString(3, id.callId());
        s.setInt(4, id.number());
    }

    private <T> T transaction(String runId, SqlWork<T> work) {
        try (var owner = new PostgresConnectionScope(connection())) {
            Connection connection = owner.connection();
            int isolation = connection.getTransactionIsolation();
            Throwable primary = null;
            try {
                connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                return owner.inTransaction(timeoutSeconds, current -> {
                    lockRun(current, runId);
                    return work.run(current);
                });
            } catch (SQLException | RuntimeException | Error failure) {
                primary = failure;
                throw failure;
            } finally {
                owner.restoreSession(current -> {
                    current.setTransactionIsolation(isolation);
                    return null;
                }, primary);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Model accounting storage unavailable", failure);
        }
    }

    private Connection connection() throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            if (!connection.getAutoCommit()) {
                throw new IllegalStateException("Accounting requires an owned transaction");
            }
            return connection;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.abort(Runnable::run);
                connection.close();
            } catch (SQLException | RuntimeException | Error cleanup) {
                // Never return an unverified transaction to the pool if termination failed.
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private static String text(String value) {
        if (value == null || value.isBlank() || value.length() > 160) {
            throw new IllegalArgumentException("Invalid scope identity");
        }
        return value;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection c) throws SQLException;
    }

    private static boolean sameRequest(Reservation first, Reservation second) {
        return first.identity().equals(second.identity()) && first.bindingDigest().equals(second.bindingDigest())
                && first.policy().equals(second.policy()) && first.cost().equals(second.cost())
                && first.runCostLimit().compareTo(second.runCostLimit()) == 0;
    }
}
