package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Real recovery participants with controlled JDBC. This checks isolation, original terminal
 * closure and visible diagnostics; it is not PostgreSQL qualification or a live-Run cancel test.
 */
class PostgresSessionControlIsolationTest {
    private static final String DOMAIN = "control-isolation-domain";
    private static final String SCOPE = "control-isolation-scope";
    private static final String SESSION = "control-isolation-session";
    private static final String NAMESPACE = "control-isolation-content";
    private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");
    private static final UUID RUN = UUID.fromString("c55dac87-af73-4fbb-bdae-7bf5936cc99d");
    private static final UUID POISON = UUID.fromString("24cfaf55-12ea-4d81-b23d-5ea7a6ae42fa");
    private static final IntentActor ACTOR = new IntentActor("test-iam", "owner", ActorKind.HUMAN);

    @Test
    void recurringPoisonContextCannotStarveIndependentCancelClosure() throws Exception {
        try (Fixture f = new Fixture(true)) {
            for (int pass = 1; pass <= 3; pass++) {
                f.pendingCancel(pass);
                var failure = assertThrows(SessionAuthorityException.class, () -> f.authority.deliverControls(8));
                assertSame(f.lastContextFailure, failure);
                assertEquals(pass, f.contextSelections, "The same poison row is retried once per traversal");
                assertEquals(pass, f.cancelClosures, "Independent CANCEL reaches its original terminal proof");
                assertEquals("NOT_APPLIED", f.command.get("application"));
                assertEquals(true, f.command.get("claim_closed"));
                assertEquals(0L, f.command.get("delivery_seq"), "A sealed target never gains a new dispatch");
                assertTrue(f.command.containsKey("ack_evidence_ref"), "Closure retains original evidence");
            }
            assertEquals(5, f.contextScans, "Later traversals exhaust the cursor and revisit the one original row");
        }
    }

    @Test
    void contextOwnershipMoveDoesNotDuplicateAnOrdinaryScan() throws Exception {
        try (Fixture f = new Fixture(false)) {
            for (int pass = 1; pass <= 3; pass++) {
                f.pendingCancel(pass);
                assertDoesNotThrow(() -> f.authority.deliverControls(8));
            }
            assertEquals(3, f.contextScans, "One empty Context traversal per authority recovery call");
            assertEquals(0, f.contextSelections);
            assertEquals(3, f.cancelClosures);
        }
    }

    @Test
    void contextAndControlFailuresRemainVisibleTogether() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.controlFailure = new SessionAuthorityException(SessionAuthorityException.Reason.STORE_UNAVAILABLE);
            var failure = assertThrows(SessionAuthorityException.class, () -> f.authority.deliverControls(8));
            assertSame(f.lastContextFailure, failure);
            assertArrayEquals(new Throwable[] {f.controlFailure}, failure.getSuppressed());
            assertEquals(1, f.controlScans, "Independent control traversal is attempted despite the Context error");
        }
    }

    @Test
    void sharedParticipantFailureRemainsTheOriginalDiagnostic() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.contextFailure = new SessionAuthorityException(SessionAuthorityException.Reason.STORE_UNAVAILABLE);
            f.controlFailure = f.contextFailure;
            var failure = assertThrows(SessionAuthorityException.class, () -> f.authority.deliverControls(8));
            assertSame(f.contextFailure, failure);
            assertEquals(0, failure.getSuppressed().length, "The same failure must not suppress itself");
            assertEquals(1, f.controlScans, "Independent control traversal still ran");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final EffectiveProfile profile;
        final PostgresDurableAgentApplication application;
        final PostgresSessionAuthority authority;
        final boolean poison;
        boolean assembling = true;
        final Map<String, byte[]> content = new HashMap<>();
        Map<String, Object> command = new LinkedHashMap<>();
        int contextScans, contextSelections, controlScans, cancelClosures;
        SessionAuthorityException lastContextFailure, controlFailure, contextFailure;

        Fixture(boolean poison) throws IOException {
            this.poison = poison;
            try (var stream = getClass().getResourceAsStream("/profile-contract/effective-pg-session.json")) {
                if (stream == null) throw new IOException("Missing base PostgreSQL profile fixture");
                var base = ProfileReaderV1.readEffective(stream.readAllBytes(), 1_048_576);
                var publication = EffectiveProfile.withTurnPublication(base);
                var context = EffectiveProfile.withManagedRetrieval(publication,
                        EffectiveProfile.ContextLimits.standard(), List.of("a-policy", "z-policy"));
                profile = EffectiveProfile.withManagedSummaries(context, List.of("a", "z"));
            }
            DataSource source = proxy(DataSource.class, (instance, method, args) -> switch (method.getName()) {
                case "getConnection" -> connection();
                default -> throw unexpected(method.getName());
            });
            application = new PostgresDurableAgentApplication(source, DOMAIN, new byte[32],
                    binding -> Optional.empty(), "a".repeat(64), PostgresDurableAgentApplication.Settings.defaults(),
                    builder -> builder.worker(new DurableProcessEngineConfig.Worker(false, null,
                            Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(1),
                            100, 16, 1, 1, 1)));
            assembling = false;
            var settings = new SessionContractSettings(profile, "sha256:" + "a".repeat(64), NAMESPACE,
                    1, 1, 1, release -> Optional.empty(), (actor, owner, action) -> true);
            authority = new PostgresSessionAuthority(application, application.protocol(), settings);
            application.protocol().attachSessionAuthority(authority);
            var sourceBinding = new ContextRetrievalBinding("source", "generation", query -> true,
                    query -> { throw new AssertionError("Recovery never starts retrieval"); },
                    (query, document) -> true, (query, document) -> 1);
            var retrieval = new PostgresContextRetrievalBindings(
                    List.of(new ContextOptions.RetrievalPolicy("a-policy", "generation", List.of(sourceBinding), c -> true),
                            new ContextOptions.RetrievalPolicy("z-policy", "generation", List.of(sourceBinding), c -> true)),
                    request -> true, Duration.ofMinutes(5));
            var summaries = new PostgresContextSummaryBindings(
                    List.of(new ContextOptions.SummaryPolicy("a", "generation", "Summarize", c -> true),
                            new ContextOptions.SummaryPolicy("z", "generation", "Summarize", c -> true)),
                    request -> true, Duration.ofMinutes(5), new PostgresContextSummaryBindings.ModelAccess() {
                        public void bind(Connection c, DurableAgentFrame frame) {
                            throw new AssertionError("Recovery never starts summary preparation");
                        }
                        public DurableModelBinding resolve(String binding, DurableStepEvidence step) {
                            throw new AssertionError("Recovery never calls a model");
                        }
                    });
            authority.installContextOperations(retrieval, Optional.of(summaries));
        }

        void pendingCancel(int sequence) {
            String id = "cancel-" + sequence;
            var target = TurnRef.of(SessionRef.of(SCOPE, SESSION), "turn-" + sequence);
            var intent = CommandIntentCodec.encode(new CancelTurn(target, ACTOR, Optional.empty()));
            var receipt = CommandReceipt.of(CommandRef.of(SCOPE, id), CommandReceipt.Kind.CANCEL_TURN,
                    IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.digest()), 1, NOW, profile,
                    CommandReceipt.TurnTargeted.of(target));
            var encoded = CommandReceiptCodec.encode(receipt);
            command = new LinkedHashMap<>();
            command.put("command_id", id); command.put("scope_ref", SCOPE);
            command.put("owner_session_id", SESSION); command.put("target_turn_id", target.turnId());
            command.put("kind", "CANCEL_TURN"); command.put("accepted_at", Timestamp.from(NOW));
            command.put("intent_schema", CommandIntentCodec.INTENT_VERSION);
            command.put("intent_bytes", intent.bytes()); command.put("intent_digest", intent.digest().substring(7));
            command.put("receipt_bytes", encoded.bytes()); command.put("receipt_digest", encoded.digest().substring(7));
            command.put("owner_binding_ref", "b".repeat(64)); command.put("session_revision", (long) sequence);
            command.put("visibility_revision", 0L); command.put("accepted_visibility_revision", 0L);
            command.put("claim_closed", false); command.put("application", "PENDING"); command.put("delivery_seq", 0L);
            command.put("delivery_run_id", RUN); command.put("binding_run", RUN);
            command.put("turn_state", "TERMINAL"); command.put("barrier_evidence_ref", "c".repeat(64));
        }

        private Connection connection() {
            AtomicBoolean autoCommit = new AtomicBoolean(true);
            return proxy(Connection.class, (instance, method, args) -> switch (method.getName()) {
                case "getAutoCommit" -> autoCommit.get();
                case "setAutoCommit" -> { autoCommit.set((Boolean) args[0]); yield null; }
                case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                case "isReadOnly" -> false;
                case "setTransactionIsolation", "setReadOnly", "commit", "rollback", "close" -> null;
                case "createStatement" -> statement(null);
                case "prepareStatement" -> statement((String) args[0]);
                default -> throw unexpected(method.getName());
            });
        }

        private Statement statement(String prepared) {
            Class<? extends Statement> type = prepared == null ? Statement.class : PreparedStatement.class;
            Map<Integer, Object> args = new HashMap<>();
            return proxy(type, (instance, method, values) -> switch (method.getName()) {
                case "setString", "setObject", "setBytes", "setTimestamp", "setLong", "setInt" -> {
                    args.put((Integer) values[0], values[1]); yield null;
                }
                case "close", "setQueryTimeout" -> null;
                case "execute" -> {
                    String sql = prepared == null ? (String) values[0] : prepared;
                    if (!sql.contains("set_config") && !sql.startsWith("SET LOCAL"))
                        throw unexpected(sql);
                    yield false;
                }
                case "executeQuery" -> query(prepared == null ? (String) values[0] : prepared, args);
                case "executeUpdate" -> update(prepared, args);
                default -> throw unexpected(method.getName());
            });
        }

        private ResultSet query(String sql, Map<Integer, Object> args) {
            if (sql.equals("SELECT current_schema()")) return rows(row("schema", "public"));
            if (sql.startsWith("WITH required(relation_name, relation_kind) AS (VALUES\n")) {
                assertTrue(assembling, "Catalog verification belongs to Application assembly");
                assertTrue(sql.contains("actual.relpersistence<>'p'"));
                assertTrue(sql.contains("pg_catalog.to_regclass(expected.relation_name) IS DISTINCT FROM actual.oid"));
                return rows(row("permanent_original_relations", true));
            }
            if (sql.contains("current_setting('synchronous_commit'")) return rows(row("synchronous_commit", "on"));
            if (sql.startsWith("SELECT 1 FROM cfa_durable_admission,")
                    || sql.startsWith("SELECT 1 FROM cfa_durable_session_effect_revision,")
                    || sql.startsWith("SELECT 1 FROM cfa_durable_admission WHERE scope_id<>")
                    || sql.startsWith("SELECT 1 FROM public.cf_durable_run")) return rows();
            if (sql.startsWith("SELECT scope_id,inbox_key_digest"))
                return rows(row("scope_id", DOMAIN, "inbox_key_digest", EvidenceDigests.sha256(new byte[32])));
            if (sql.startsWith("SELECT * FROM cfa_durable_application_domain"))
                return rows(row("scope_id", DOMAIN, "schema_contract", "cfa.pg-session/1",
                        "transaction_domain_ref", "design-pg-domain", "deployment_qualification_ref", "1".repeat(64),
                        "content_tenant", NAMESPACE));
            if (sql.equals("SELECT clock_timestamp()")) return rows(row("now", Timestamp.from(NOW.plusSeconds(3600))));
            if (sql.startsWith("SELECT event_id FROM cfa_durable_inbox i")) {
                contextScans++;
                return poison && !sql.contains("event_id>?") ? rows(row("event_id", POISON)) : rows();
            }
            if (sql.startsWith("SELECT context_run_id FROM cfa_durable_inbox")) {
                contextSelections++;
                lastContextFailure = contextFailure != null ? contextFailure
                        : new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
                throw lastContextFailure;
            }
            if (sql.startsWith("SELECT accepted_at,command_id FROM cfa_durable_command control")) {
                controlScans++;
                if (controlFailure != null) throw controlFailure;
                if (command.isEmpty() || Boolean.TRUE.equals(command.get("claim_closed"))) return rows();
                String id = command.get("command_id").toString();
                if (!sql.contains(" DESC") && (id.compareTo(args.get(5).toString()) > 0
                        || args.containsKey(7) && id.compareTo(args.get(7).toString()) <= 0)) return rows();
                return rows(row("accepted_at", Timestamp.from(NOW), "command_id", id));
            }
            if (sql.startsWith("SELECT owner_session_id FROM cfa_durable_command"))
                return rows(row("owner_session_id", SESSION));
            if (sql.startsWith("SELECT head_position FROM cfa_durable_session_head"))
                return rows(row("head_position", 0L));
            if (sql.startsWith("SELECT c.*,h.owner_binding_ref")) return rows(new LinkedHashMap<>(command));
            if (sql.startsWith("SELECT execution_requirement_ref FROM cfa_durable_session_head"))
                return rows(row("execution_requirement_ref", null));
            if (sql.startsWith("SELECT storage_format,authority_id,tenant_id,application_id"))
                return rows(row("storage_format", "PLAINTEXT", "authority_id", null, "tenant_id", null, "application_id", null));
            if (sql.startsWith("SELECT content,storage_format,plaintext_schema"))
                return rows(row("content", content.get(args.get(2)), "storage_format", "PLAINTEXT", "plaintext_schema", null));
            throw unexpected(sql);
        }

        private int update(String sql, Map<Integer, Object> args) {
            if (sql.startsWith("INSERT INTO cfa_durable_application_domain")
                    || sql.startsWith("INSERT INTO cfa_material_storage_namespace")
                    || sql.startsWith("INSERT INTO cfa_durable_material_root")
                    || sql.startsWith("UPDATE cfa_durable_session_head SET revision")
                    || sql.startsWith("INSERT INTO cfa_durable_session_revision_fact")) return 1;
            if (sql.startsWith("INSERT INTO cfa_durable_content")) {
                content.put((String) args.get(2), ((byte[]) args.get(3)).clone()); return 1;
            }
            if (sql.startsWith("UPDATE cfa_durable_command SET application='NOT_APPLIED'")) {
                assertEquals(command.get("command_id"), args.get(4));
                assertEquals(0L, command.get("delivery_seq"));
                cancelClosures++;
                command.put("application", "NOT_APPLIED"); command.put("claim_closed", true);
                command.put("ack_evidence_ref", args.get(3));
                return 1;
            }
            throw unexpected(sql);
        }

        @Override public void close() { application.close(); }
    }

    private static Map<String, Object> row(Object... fields) {
        var row = new LinkedHashMap<String, Object>();
        for (int i = 0; i < fields.length; i += 2) row.put((String) fields[i], fields[i + 1]);
        return row;
    }

    @SafeVarargs
    private static ResultSet rows(Map<String, Object>... rows) {
        AtomicInteger index = new AtomicInteger(-1);
        return proxy(ResultSet.class, (instance, method, args) -> {
            if (method.getName().equals("next")) return index.incrementAndGet() < rows.length;
            if (method.getName().equals("close")) return null;
            var row = rows[index.get()];
            var names = new ArrayList<>(row.keySet());
            if (method.getName().equals("getMetaData"))
                return proxy(ResultSetMetaData.class, (metadata, operation, parameters) -> switch (operation.getName()) {
                    case "getColumnCount" -> names.size();
                    case "getColumnLabel" -> names.get((Integer) parameters[0] - 1);
                    default -> throw unexpected(operation.getName());
                });
            Object value = row.get(args[0] instanceof Integer i ? names.get(i - 1) : args[0]);
            return switch (method.getName()) {
                case "getString", "getBytes", "getObject", "getTimestamp", "getBoolean" -> value;
                case "getLong" -> ((Number) value).longValue();
                default -> throw unexpected(method.getName());
            };
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static AssertionError unexpected(String operation) {
        return new AssertionError("Unexpected JDBC operation: " + operation);
    }
}
