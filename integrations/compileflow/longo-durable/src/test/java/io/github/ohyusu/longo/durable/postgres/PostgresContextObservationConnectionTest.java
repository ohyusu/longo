package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Public Session observations through the real first-party runtime and model closure, over controlled
 * retained JDBC rows. The Application is stopped. This is not a PostgreSQL or complete admission test.
 * Source materialization uses the real process actions without provider dispatch. Summary request,
 * receipt and QUEUED row follow ContextOperations.prepare; model rows are produced by bindRun,
 * reserve and respond. A physical response may exist while native Context work is still RUNNING.
 */
class PostgresContextObservationConnectionTest {
    @Test void queuedSummaryCanBeObservedWithOneSourceConnection() throws Exception {
        try (var f = new Fixture(1)) {
            ContextWorkResponse observed = f.work();
            assertEquals(ContextWorkResponse.Execution.QUEUED, observed.execution());
            assertArrayEquals(f.preparationBytes, CommandReceiptCodec.encode(observed.preparation()).bytes());
            assertTrue(observed.modelAttempts().isEmpty());
            assertTrue(observed.attemptObservation().isPresent());
            f.assertObservation(1, 0);
        }
    }

    @Test void availablePoolCapacityDoesNotHideAdditionalTransactionOwners() throws Exception {
        try (var f = new Fixture(16)) {
            assertTrue(f.work().modelAttempts().isEmpty());
            f.assertObservation(1, 0);
        }
    }

    @Test void originalPhysicalResponseStillRequiresCurrentMaterialDisclosure() throws Exception {
        try (var f = new Fixture(16)) {
            f.produceResponse(false);
            f.summaryAllowed = false;
            SessionAuthorityException failure = assertThrows(SessionAuthorityException.class,
                    () -> f.authority.material(f.owner, f.session.scope(), f.responseRef));
            assertEquals(SessionAuthorityException.Reason.NOT_FOUND, failure.reason());
            assertEquals(1, f.policyChecks);
            f.assertObservation(0, 1);
        }
    }

    @Test void originalRunBudgetMismatchIsRejectedWithinTheSourceOwner() throws Exception {
        try (var f = new Fixture(16)) {
            f.budget.put("deadline", NOW.plusSeconds(1).toString());
            IllegalStateException failure = assertThrows(IllegalStateException.class, f::work);
            assertEquals("Call differs from original Run budget binding", failure.getMessage());
            f.assertObservation(0, 1);
        }
    }

    @Test void originalRequestBindingMismatchIsNotDisclosed() throws Exception {
        try (var f = new Fixture(16)) {
            f.produceResponse(true);
            IllegalStateException failure = assertThrows(IllegalStateException.class, f::work);
            assertEquals("Original physical-attempt evidence binding conflict", failure.getMessage());
            f.assertObservation(0, 1);
        }
    }

    @Test void currentReadRevocationRejectsBeforeBorrowing() throws Exception {
        try (var f = new Fixture(1)) {
            f.readable = false;
            SessionAuthorityException failure = assertThrows(SessionAuthorityException.class, f::work);
            assertEquals(SessionAuthorityException.Reason.UNAUTHORIZED, failure.reason());
            assertEquals(0, f.loans);
            assertEquals(0, f.active);
            assertEquals(0, f.materialReads);
            assertEquals(0, f.writes);
        }
    }

    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    private static final String DOMAIN = "summary-observation";
    private static final String NAMESPACE = "summary-materials";
    private static final String RUN = "00000000-0000-0000-0000-000000000001";
    private static final String COMMAND = "00000000-0000-0000-0000-000000000002";
    private static final String SUBMIT = "00000000-0000-0000-0000-000000000003";
    private static final ModelAttemptPolicy POLICY = new ModelAttemptPolicy("original",
            ModelAttemptPolicy.CostMode.STRICT, true, Duration.ofSeconds(5), 2, Set.of("retryable"));
    private static final CommandIntentInput.IntentActor ACTOR =
            new CommandIntentInput.IntentActor("users", "owner", CommandIntentInput.ActorKind.HUMAN);

    private static final class Fixture implements AutoCloseable {
        final int capacity;
        final FirstReservationScans scans = new FirstReservationScans(NAMESPACE, RUN);
        final SessionRef session = SessionRef.of("summary-scope", "summary-session");
        final TurnRef turn = TurnRef.of(session, "turn1");
        final RunLimits limits = RunLimits.defaults();
        final TrustedOwner owner = new TrustedOwner(ACTOR, digest('a'), action -> this.readable);
        final TestEvidenceStore evidence = new TestEvidenceStore();
        final EvidenceDocuments documents = new EvidenceDocuments(evidence);
        final CommandTrust trust = CommandTrust.read(resource("trustA"));
        final MaterialEnvelope.KeyMaterial key =
                new MaterialEnvelope.KeyMaterial("keys", "1", new SecretKeySpec(new byte[32], "AES"));
        final MaterialProtection protection = new MaterialProtection(
                new MaterialEnvelope.StorageIdentity(NAMESPACE, trust.scopeContext()), key, MaterialEnvelope.KeyRing.of(key));
        final DataSource database;
        final PostgresModelAttemptStore models;
        final EffectiveProfile profile;
        final PostgresContextSummaryRequest request;
        final CommandReceipt preparation;
        final byte[] preparationBytes, creation;
        final String requestRef, sourceRef;
        final PostgresDurableAgentApplication application;
        final PostgresSessionAuthority authority;
        final Map<String, Object> workRow;
        final List<Map<String, Object>> usageRows = new ArrayList<>();
        Map<String, Object> budget, attempt;
        String responseRef;
        boolean assembling = true, producing, readable = true, summaryAllowed = true;
        int active, maximumActive, loans, closes, refused, commits, rollbacks, writes, materialReads, policyChecks;

        Fixture(int capacity) throws Exception {
            this.capacity = capacity;
            database = proxy(DataSource.class, (instance, method, args) -> {
                if (!method.getName().equals("getConnection")) throw new AssertionError(method);
                if (active == capacity) {
                    refused++;
                    throw new SQLException("Original source transaction still owns the only connection");
                }
                active++; loans++; maximumActive = Math.max(maximumActive, active);
                return connection();
            });
            models = PostgresModelAttemptStore.managed(database, NAMESPACE, 10);
            AgentModel raw = new AgentModel() {
                public String id() { return "model"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest r, ModelCallContext c,
                        Consumer<ModelStreamEvent> progress) { throw new AssertionError("No provider dispatch"); }
            };
            var binding = ManagedAccountedModels.bind(raw, ContributionIdentity.of("harness.agent-model:summary-observer", "1"),
                    "a".repeat(64), POLICY, ignored -> new ModelAttemptCost(BigDecimal.ONE, true), models,
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(100), Duration.ofSeconds(30)));
            var agent = Agent.builder().id("summary-observer").version("1").instructions("Answer")
                    .model(binding.model().model()).build();
            var deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                    List.of(binding), List.of(),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));

            var actions = new DurableAgentProcessActions(ignored -> Optional.of(deployment), evidence,
                    Clock.fixed(NOW, ZoneOffset.UTC));
            var initial = actions.initial(DurableAgentProcess.initialSessionFrame(deployment,
                    AgentRequest.text("Original source"), RunId.of(RUN), NOW, NOW.plusSeconds(60),
                    new DurableAgentInvocationHistory(SessionId.of(session.sessionId()), 0, List.of())));
            var selected = actions.materialize(initial, "original-materialization");
            var observationReceipt = evidence.receipts.get(RUN + "/original-materialization/materialize");
            var observation = documents.read(observationReceipt.result(), DurableAgentProcessActions.Observation.class);
            var source = observation.frame();
            var step = DurableStepEvidence.decode(source.currentStep());
            String sourceFrame = documents.save(source);
            String proof = documents.save(new PostgresContextAdoptions.ResultProof(1, PostgresContextAdoptions.SCHEMA,
                    session.sessionId(), turn.turnId(), RUN, "original-materialization", "materialize",
                    initial.frameRef(), observationReceipt.result(), documents.save(selected), sourceFrame, null, true, null));
            var cut = new PostgresContextSourceCut(1, RUN, source.bindingDigest(), initial.frameRef(), sourceFrame, proof,
                    AgentObservationCodec.encodeMessages(AgentObservationCodec.decodeMessages(actions.frame(initial).agentState().get("messages"))),
                    step.encode(), source.runLimits(), source.deadlineBound());
            profile = EffectiveProfile.withManagedSummaries(EffectiveProfile.withTurnPublication(
                    ProfileReaderV1.readEffective(resource("readonly-profile"), 1_048_576)),
                    EffectiveProfile.ContextLimits.standard(), List.of("summary"));
            request = new PostgresContextSummaryRequest(1, PostgresContextSummaryRequest.SCHEMA,
                    new Origin(1, RUN, initial.frameRef(), source.deadlineBound()), session.scope(), session.sessionId(),
                    turn.turnId(), COMMAND, owner.ownerBindingRef().substring(7), ACTOR, "summary", "1",
                    "Summarize faithfully", "context_" + COMMAND, cut, 256, 0, 0, null,
                    source.deadlineBound(), source.deadlineBound().plusSeconds(60), EffectiveProfile.ContextLimits.standard());
            assertEquals(AgentRunLimitsCodec.encode(limits), request.sourceCut().runLimits());
            requestRef = documents.save(request);
            sourceRef = EvidenceDigests.sha256(PostgresSessionMaterials.canonical(Map.of("schema", "cfa.context-source/1",
                    "operation", MemoryCodec.command(request.command()), "policyId", request.policyId(),
                    "generation", request.policyGeneration(), "sourceMessages", request.sourceCut().prefix().stream()
                            .map(io.github.ohyusu.longo.harness.step.SourceMessageDigests::messageDigest).toList(),
                    "sourceRoots", List.of("sha256:" + proof), "contextRevision", "0",
                    "requestRef", "sha256:" + requestRef, "logicalCallId", request.logicalCallId())));
            var intent = new CommandIntentInput.PrepareContext(session, ACTOR, request.request(), Optional.empty());
            preparation = CommandReceipt.of(request.command(), CommandReceipt.Kind.PREPARE_CONTEXT,
                    IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(intent).digest()), 2, NOW,
                    profile, new CommandReceipt.ContextWorkAccepted(ContextPreparationRequest.Kind.SUMMARY,
                            turn, RunId.of(RUN), Optional.of(TurnId.of(request.logicalCallId())), 0, 0));
            preparationBytes = CommandReceiptCodec.encode(preparation).bytes();
            creation = CommandReceiptCodec.encode(CommandReceipt.of(CommandRef.of("parent-scope", "create"),
                    CommandReceipt.Kind.CREATE_SESSION, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, digest('8')),
                    1, NOW, profile, CommandReceipt.SessionCreated.of(session))).bytes();
            workRow = row("kind", "SUMMARY", "prepare_command_id", COMMAND, "request_ref", requestRef,
                    "origin_run_id", RUN, "accepted_at", Timestamp.from(NOW), "source_manifest_ref", sourceRef,
                    "candidate_source_manifest_ref", null, "candidate_ref", null, "execution", "QUEUED", "revision", 2L,
                    "deadline", Timestamp.from(request.deadline()), "candidate_expires_at", Timestamp.from(request.candidateExpiresAt()),
                    "expected_context_revision", 0L, "cancel_command_id", null, "failure_code", null,
                    "logical_call_id", request.logicalCallId());

            ManagedExecutionHost host = proxy(ManagedExecutionHost.class,
                    (instance, method, args) -> { throw new AssertionError("No external Host execution: " + method); });
            var runtime = new PostgresManagedRuntime(host,
                    new PostgresContextRetrievalBindings(List.of(), ignored -> true, Duration.ofSeconds(60)), models,
                    new PostgresManagedRuntime.SummarySettings(
                            List.of(new ContextOptions.SummaryPolicy("summary", "1", "Summarize faithfully", ignored -> true)),
                            ignored -> { policyChecks++; return summaryAllowed; }, Duration.ofSeconds(60)));
            var settings = new SessionContractSettings(profile, digest('7'), NAMESPACE, 1, 1, 1,
                    ignored -> Optional.empty(), (actor, target, action) -> false, InteractionAuthorization.DENY,
                    InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection), EffectDisclosure.DENY, runtime);
            application = new PostgresDurableAgentApplication(database, DOMAIN, new byte[32],
                    ignored -> Optional.of(deployment), "a".repeat(64), PostgresDurableAgentApplication.Settings.defaults(),
                    builder -> builder.worker(new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(30),
                            Duration.ofMillis(100), Duration.ofSeconds(1), 100, 16, 1, 1, 1)));
            authority = new PostgresSessionAuthority(application, application.protocol(), settings);
            application.protocol().attachSessionAuthority(authority);
            runtime.bind(new PostgresManagedRuntime.Assembly(application.protocol(), authority, settings,
                    new PostgresDurableEvidenceStore(database, NAMESPACE, 10, Optional.of(protection)),
                    ignored -> Optional.of(deployment)), database);
            assembling = false;
            producing = true;
            try (Connection c = database.getConnection()) {
                c.setAutoCommit(false);
                models.bindRun(c, RUN, SUBMIT, limits, source.deadlineBound());
                c.commit();
            }
            producing = false;
            reset();
        }

        void produceResponse(boolean wrongBinding) {
            producing = true;
            String binding = wrongBinding ? "f".repeat(64) :
                    ModelRequestIdentity.digest("model", POLICY.identity(), request.modelRequest());
            var reservation = new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity(RUN, request.logicalCallId(), 1),
                    binding, POLICY, new ModelAttemptCost(BigDecimal.ONE, true), limits.maxCost(), NOW.plusSeconds(5));
            assertTrue(models.reserve(reservation));
            var response = ModelResponse.completed(AgentMessage.assistant(MessageId.of("original-summary"), "Compact source", List.of()));
            assertEquals(ModelAttemptStore.Outcome.KNOWN_RESPONSE, models.respond(reservation.identity(), response).outcome());
            responseRef = PostgresSessionContextViews.responseMaterial(response).digest();
            workRow.put("execution", "RUNNING");
            workRow.put("revision", 3L);
            producing = false;
            reset();
        }

        ContextWorkResponse work() { return authority.contextWork(owner, session, request.command()); }
        void reset() {
            assertEquals(0, active);
            maximumActive = loans = closes = refused = commits = rollbacks = writes = materialReads = policyChecks = 0;
        }
        void assertObservation(int expectedCommits, int expectedRollbacks) {
            assertEquals(0, refused, "Observation must not acquire a nested source connection");
            assertEquals(1, loans, "The original source transaction must own the complete observation");
            assertEquals(1, maximumActive);
            assertEquals(1, closes);
            assertEquals(0, active);
            assertEquals(expectedCommits, commits);
            assertEquals(expectedRollbacks, rollbacks);
            assertEquals(0, writes, "Observation cannot reserve, select, dispatch or mutate business facts");
            assertEquals(1, materialReads);
        }

        Connection connection() {
            boolean[] autoCommit = {true}, closed = {false};
            int[] isolation = {Connection.TRANSACTION_READ_COMMITTED};
            return proxy(Connection.class, (instance, method, args) -> switch (method.getName()) {
                case "getAutoCommit" -> autoCommit[0];
                case "isReadOnly" -> false;
                case "getTransactionIsolation" -> isolation[0];
                case "setTransactionIsolation" -> { isolation[0] = (int) args[0]; yield null; }
                case "setAutoCommit" -> { autoCommit[0] = (boolean) args[0]; yield null; }
                case "createStatement" -> statement(null);
                case "prepareStatement" -> statement((String) args[0]);
                case "commit" -> { commits++; yield null; }
                case "rollback" -> { rollbacks++; yield null; }
                case "close" -> { assertFalse(closed[0]); closed[0] = true; active--; closes++; yield null; }
                default -> throw new AssertionError("Unexpected connection operation " + method);
            });
        }

        Statement statement(String preparedSql) {
            Map<Integer, Object> arguments = new HashMap<>();
            Class<? extends Statement> type = preparedSql == null ? Statement.class : PreparedStatement.class;
            return proxy(type, (instance, method, args) -> switch (method.getName()) {
                case "setObject", "setString", "setBytes", "setTimestamp", "setInt", "setLong", "setBigDecimal" -> {
                    arguments.put((Integer) args[0], args[1]); yield null;
                }
                case "setQueryTimeout", "close" -> null;
                case "setFetchSize" -> {
                    assertTrue(producing, "A context observation must not project the Run budget");
                    scans.fetchSize(preparedSql, (int) args[0]);
                    yield null;
                }
                case "execute" -> {
                    String sql = preparedSql == null ? (String) args[0] : preparedSql;
                    if (!sql.contains("set_config(") && !sql.startsWith("SET LOCAL ")
                            && !sql.equals("SELECT pg_advisory_xact_lock(hashtextextended(?,0))"))
                        throw new AssertionError(sql);
                    yield false;
                }
                case "executeQuery" -> query(preparedSql == null ? (String) args[0] : preparedSql, arguments);
                case "executeUpdate" -> write(preparedSql, arguments);
                default -> throw new AssertionError("Unexpected statement operation " + method);
            });
        }

        int write(String sql, Map<Integer, Object> args) {
            if (assembling && sql.startsWith("INSERT INTO cfa_durable_application_domain")) return 1;
            if (!producing) { writes++; throw new AssertionError("Observation wrote: " + sql); }
            if (sql.startsWith("INSERT INTO cfa_model_run_budget")) {
                budget = row("admission_ref", args.get(3), "limits", args.get(4), "limits_digest", args.get(5), "deadline", args.get(6));
            } else if (sql.startsWith("INSERT INTO cfa_model_attempt")) {
                scans.assertComplete();
                attempt = row("reservation", args.get(5), "outcome", "OPEN", "response", null,
                        "decision_cost", args.get(6), "accepted_at", null, "failure_code", null, "retry_not_before", null,
                        "failure_observed_at", null, "failure_provider_response_id", null, "failure_usage", null, "attempt_no", args.get(4));
            } else if (sql.startsWith("INSERT INTO cfa_model_usage_evidence")) {
                usageRows.add(row("attempt_no", args.get(4), "charge_id", args.get(5), "usage", args.get(7)));
            } else if (sql.startsWith("UPDATE cfa_model_attempt SET")) {
                String[] columns = {"outcome", "response", "decision_cost", "accepted_at", "failure_code",
                        "retry_not_before", "failure_observed_at", "failure_provider_response_id", "failure_usage"};
                for (int i = 0; i < columns.length; i++) attempt.put(columns[i], args.get(i + 1));
            } else throw new AssertionError("Unexpected producer write " + sql);
            return 1;
        }

        ResultSet query(String sql, Map<Integer, Object> args) {
            if (sql.equals("SELECT current_schema()")) return result(row("schema", "public"));
            if (sql.startsWith("WITH required(relation_name, relation_kind)")) return result(row("valid_persistence", true));
            if (sql.endsWith("LIMIT 0")) return result(null);
            if (sql.startsWith("SELECT scope_id,inbox_key_digest"))
                return result(row("scope_id", DOMAIN, "inbox_key_digest", EvidenceDigests.sha256(new byte[32])));
            if (sql.startsWith("SELECT 1 FROM cfa_durable_admission WHERE scope_id<>")
                    || sql.startsWith("SELECT 1 FROM public.cf_durable_run")) return result(null);
            if (sql.startsWith("SELECT * FROM cfa_durable_application_domain")) {
                var pg = (EffectiveProfile.PgExecution) profile.value().execution();
                return result(row("scope_id", DOMAIN, "schema_contract", "cfa.pg-session/1",
                        "transaction_domain_ref", pg.transactionDomainRef(), "deployment_qualification_ref",
                        pg.qualificationRef().substring(7), "content_tenant", NAMESPACE));
            }
            if (sql.startsWith("SELECT * FROM cfa_durable_session_head"))
                return result(row("session_id", session.sessionId(), "command_scope_ref", session.scope(),
                        "owner_binding_ref", owner.ownerBindingRef().substring(7), "create_command_id", "create",
                        "profile_ref", profile.digest().substring(7), "lifecycle", "OPEN", "revision", 3L,
                        "visibility_revision", 0L, "receipt_coverage", "FULL", "context_revision", 0L));
            if (sql.startsWith("SELECT creation_policy")) return result(row("creation_policy_id", null));
            if (sql.startsWith("SELECT scope_kind")) return result(row("scope_kind", "SESSION"));
            if (sql.startsWith("SELECT * FROM cfa_durable_command WHERE command_id="))
                return result(receiptRow("create", "parent-scope", "CREATE_SESSION", creation));
            if (sql.startsWith("SELECT * FROM cfa_durable_command WHERE scope_id="))
                return result(receiptRow(COMMAND, session.scope(), "PREPARE_CONTEXT", preparationBytes));
            if (sql.startsWith("SELECT * FROM cfa_durable_context_work")) return result(workRow);
            if (sql.startsWith("SELECT * FROM cfa_durable_context_adoption")) return result(null);
            if (sql.contains("clock_timestamp()")) return result(row("now", Timestamp.from(NOW)));
            if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                assertEquals(NAMESPACE, args.get(1)); assertEquals(requestRef, args.get(2)); materialReads++;
                return result(row("content", MaterialEnvelope.seal(evidence.get(requestRef), PostgresMaterialStorage.RUNTIME_SCHEMA,
                        protection.identity(), key), "storage_format", PostgresMaterialStorage.ENVELOPE,
                        "plaintext_schema", PostgresMaterialStorage.RUNTIME_SCHEMA));
            }
            if (sql.startsWith("SELECT admission_ref,limits,limits_digest,deadline")) return result(budget);
            if (sql.startsWith("SELECT 1 FROM cfa_model_attempt")) return result(attempt);
            if (sql.startsWith("SELECT reservation,outcome,response")) return result(attempt);
            if (sql.startsWith("SELECT attempt_no,charge_id,usage")) return resultRows(usageRows);
            if (sql.startsWith("SELECT count(DISTINCT call_id),count(*) FILTER")) return result(row("calls", 0L, "attempts", 0L));
            if (sql.startsWith("SELECT count(*), COALESCE(sum(decision_cost),0)"))
                return result(row("count", 0L, "decision", BigDecimal.ZERO, "min", null, "max", null));
            if (sql.startsWith("SELECT count(*),count(DISTINCT charge_id)"))
                return result(row("count", 0L, "charges", 0L, "versions", 0L, "matching", 0L));
            if (scans.matches(sql, args)) {
                assertNull(attempt);
                assertTrue(usageRows.isEmpty());
                return result(null);
            }
            if (sql.startsWith("SELECT call_id,output_characters")) return result(null);
            throw new AssertionError("Unexpected query " + sql);
        }

        @Override public void close() { application.close(); }
    }

    private static Map<String, Object> receiptRow(String command, String scope, String kind, byte[] bytes) {
        var receipt = io.github.ohyusu.longo.protocol.decode.CommandReceiptReader.read(bytes);
        var row = row("receipt_bytes", bytes, "receipt_digest", EvidenceDigests.sha256(bytes), "command_id", command,
                "scope_ref", scope, "kind", kind, "admitted_revision", receipt.admittedRevision(),
                "profile_ref", receipt.effectiveProfile().digest().substring(7), "accepted_at", Timestamp.from(receipt.acceptedAt()),
                "intent_schema", receipt.intentFingerprint().version(), "intent_digest", receipt.intentFingerprint().digest().substring(7));
        if (receipt.result() instanceof CommandReceipt.SessionCreated created)
            row.put("created_session_id", created.sessionRef().sessionId());
        if (receipt.result() instanceof CommandReceipt.ContextWorkAccepted accepted) {
            row.put("owner_session_id", accepted.originTurn().sessionRef().sessionId());
            row.put("target_turn_id", accepted.originTurn().turnId());
            row.put("target_context_command_id", command);
        }
        return row;
    }
    private static Map<String, Object> row(Object... values) {
        var row = new LinkedHashMap<String, Object>();
        for (int i = 0; i < values.length; i += 2) row.put((String) values[i], values[i + 1]);
        return row;
    }
    private static ResultSet result(Map<String, Object> row) { return resultRows(row == null ? List.of() : List.of(row)); }
    private static ResultSet resultRows(List<Map<String, Object>> rows) {
        int[] index = {-1};
        List<String> keys = rows.isEmpty() ? List.of() : List.copyOf(rows.get(0).keySet());
        return proxy(ResultSet.class, (instance, method, args) -> switch (method.getName()) {
            case "next" -> ++index[0] < rows.size();
            case "close" -> null;
            case "getMetaData" -> proxy(ResultSetMetaData.class, (metadata, operation, indexes) -> switch (operation.getName()) {
                case "getColumnCount" -> keys.size();
                case "getColumnLabel" -> keys.get((int) indexes[0] - 1);
                default -> throw new AssertionError(operation);
            });
            case "getObject", "getString", "getBytes", "getTimestamp", "getLong", "getInt", "getBigDecimal", "getBoolean" ->
                    rows.get(index[0]).get(args[0] instanceof Integer i ? keys.get(i - 1) : args[0]);
            default -> throw new AssertionError("Unexpected result operation " + method);
        });
    }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
    private static byte[] resource(String name) {
        try (var input = PostgresContextObservationConnectionTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input, name).readAllBytes();
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
}
