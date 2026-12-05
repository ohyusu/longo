package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The public Session response entry, original first-party runtime and transaction owner, with
 * controlled retained JDBC rows. No database, provider, native Wait or execution is manufactured.
 * The fixture assembles the same package-owned authority over a stopped public Application.
 */
class PostgresInteractionConnectionOwnershipTest {
    @Test void oneLoanReadsPreparationBeforeRejectingChangedVisibility() throws Exception {
        try (var f = new Fixture(1, true, false)) {
            SessionAuthorityException failure = assertThrows(SessionAuthorityException.class, f::respond);
            assertEquals(SessionAuthorityException.Reason.VIEW_CHANGED, failure.reason());
            f.assertOneOwner(1);
        }
    }

    @Test void preparationAndTrustUseTheOwnerBeforeRejectingAChangedSourceActor() throws Exception {
        try (var f = new Fixture(16, false, false)) {
            SessionAuthorityException failure = assertThrows(SessionAuthorityException.class, f::respond);
            assertEquals(SessionAuthorityException.Reason.INTEGRITY_FAILURE, failure.reason());
            f.assertOneOwner(2);
        }
    }

    @Test void damagedProtectedPreparationFailsBeforeAnyCommandFactOrDispatch() throws Exception {
        try (var f = new Fixture(1, true, true)) {
            assertThrows(RuntimeException.class, f::respond);
            f.assertOneOwner(1);
        }
    }

    @Test void currentPermissionStillRejectsBeforeReadingAnyPreparation() throws Exception {
        try (var f = new Fixture(1, true, false)) {
            f.permitted = false;
            SessionAuthorityException failure = assertThrows(SessionAuthorityException.class, f::respond);
            assertEquals(SessionAuthorityException.Reason.UNAUTHORIZED, failure.reason());
            f.assertOneOwner(0);
        }
    }

    private static final class Fixture implements AutoCloseable {
        static final String DOMAIN = "interaction-owner";
        static final String NAMESPACE = "interaction-materials";
        static final byte[] INBOX_KEY = new byte[32];
        static final CommandIntentInput.IntentActor APPROVER =
                new CommandIntentInput.IntentActor("users", "reviewer", CommandIntentInput.ActorKind.HUMAN);
        final int poolCapacity;
        final boolean changedVisibility;
        final boolean damaged;
        final CommandTrust trust = CommandTrust.read(resource("trustA"));
        final PreparedWorkspaceMutation prepared;
        final EffectiveProfile profile;
        final MaterialProtection protection;
        final MaterialEnvelope.KeyMaterial key;
        final PostgresManagedWorkspaceRuntime runtime;
        final SessionContractSettings settings;
        final PostgresDurableAgentApplication application;
        final PostgresSessionAuthority authority;
        final InteractionRef interaction;
        final byte[] creation;
        final DataSource database;
        boolean assembling = true;
        boolean permitted = true;
        int activeLoans;
        int maximumActive;
        int loans;
        int closes;
        int refusedLoans;
        int materialReads;
        int commandWrites;
        int commits;
        int rollbacks;
        int permissionChecks;
        int targetCalls;

        Fixture(int poolCapacity, boolean changedVisibility, boolean damaged) throws Exception {
            this.poolCapacity = poolCapacity;
            this.changedVisibility = changedVisibility;
            this.damaged = damaged;
            var base = ProfileReaderV1.readEffective(resource("readonly-profile"), 1_048_576);
            profile = EffectiveProfile.withWorkspaceOperations(
                    EffectiveProfile.withSessionForks(base, EffectiveProfile.ForkLimits.standard()), 2);
            var original = PreparedCall.read(resource("prepared"));
            var oldSource = original.source();
            var source = new PreparedOperationSource(oldSource.turnRef(), oldSource.submitCommandRef(),
                    new OccurrenceRef(new RunRef(((EffectiveProfile.PgExecution) profile.value().execution())
                            .transactionDomainRef(), oldSource.occurrenceRef().runRef().runId()),
                            oldSource.occurrenceRef().effectId()), oldSource.stepMaterialRef(), oldSource.commandTrustRef(),
                    oldSource.sessionBindingRef(), oldSource.releaseRef(), oldSource.sourceToolCallId(),
                    oldSource.toolBindingId(), oldSource.sourceInput(), oldSource.resourceBindingId(),
                    oldSource.approvalPolicyRef(), oldSource.preparedAt(), oldSource.expiresAt(),
                    oldSource.sourceVisibilityRevision());
            var target = new WorkspaceTarget(original.source().turnRef().sessionRef(),
                    "00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002",
                    digest('1'), digest('2'));
            prepared = new PreparedWorkspaceMutation(source, target, digest('3'),
                    List.of(new PreparedWorkspaceMutation.FileChange("A.java",
                            new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT,
                                    Optional.empty(), Set.of()),
                            new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR,
                                    Optional.of(new io.github.ohyusu.longo.durable.material.Blob(
                                            digest('4'), 5, "application/octet-stream")), Set.of()))), List.of());
            interaction = InteractionRef.of(prepared.source().turnRef(), "approval1");
            key = new MaterialEnvelope.KeyMaterial("keys", "1", new SecretKeySpec(new byte[32], "AES"));
            protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE, trust.scopeContext()),
                    key, MaterialEnvelope.KeyRing.of(key));
            ManagedWorkspaceHost host = proxy(ManagedWorkspaceHost.class, (instance, method, args) -> {
                return switch (method.getName()) {
                    case "sourceScope" -> trust.scopeContext();
                    case "securityAuthority" -> trust.securityAuthority();
                    case "executor" -> new ActorRef("iam", "worker", ActorRef.Kind.SERVICE);
                    case "supportsCommands" -> false;
                    default -> {
                        targetCalls++;
                        throw new AssertionError("No target or execution before source rejection: " + method.getName());
                    }
                };
            });
            runtime = new PostgresManagedWorkspaceRuntime(host);
            settings = new SessionContractSettings(profile, original.source().releaseRef(), NAMESPACE, 1, 1, 1,
                    ref -> Optional.empty(), (actor, owner, action) -> false,
                    (actor, targetRef, action) -> true, runtime, Optional.of(protection), runtime, runtime);
            creation = CommandReceiptCodec.encode(CommandReceipt.of(CommandRef.of("parent-scope", "create"),
                    CommandReceipt.Kind.CREATE_SESSION,
                    IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, digest('8')), 1, trust.acceptedAt(),
                    profile, CommandReceipt.SessionCreated.of(interaction.turnRef().sessionRef()))).bytes();
            database = proxy(DataSource.class, (instance, method, args) -> {
                if (!method.getName().equals("getConnection")) throw new AssertionError(method);
                if (activeLoans == poolCapacity) {
                    refusedLoans++;
                    throw new SQLException("No second connection while the original Session transaction owns the loan");
                }
                activeLoans++;
                maximumActive = Math.max(maximumActive, activeLoans);
                loans++;
                return connection();
            });
            application = new PostgresDurableAgentApplication(database, DOMAIN, INBOX_KEY,
                    binding -> Optional.empty(), "a".repeat(64), PostgresDurableAgentApplication.Settings.defaults(),
                    builder -> builder.worker(new DurableProcessEngineConfig.Worker(
                            false, null, Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(1),
                            100, 16, 1, 1, 1)));
            authority = new PostgresSessionAuthority(application, application.protocol(), settings);
            application.protocol().attachSessionAuthority(authority);
            runtime.bind(new PostgresManagedRuntime.Assembly(application.protocol(), authority, settings,
                    new PostgresDurableEvidenceStore(database, NAMESPACE, 10, Optional.of(protection)),
                    binding -> Optional.empty()), database);
            assertEquals(0, activeLoans);
            assembling = false;
            maximumActive = loans = closes = refusedLoans = materialReads = commandWrites = commits = rollbacks = 0;
        }

        void respond() {
            var input = new CommandIntentInput.Respond(interaction, APPROVER,
                    new CommandIntentInput.RespondRequest(1, new CommandIntentInput.Approve(prepared.digest())),
                    Optional.empty());
            authority.respond(new TrustedInteractionActor(APPROVER, action -> {
                        permissionChecks++;
                        return permitted;
                    }), "approval-response", StrictJsonReader.read(CommandIntentCodec.encodeRequest(input).bytes(),
                            1_048_576), new CommandReadContext.Respond(interaction, APPROVER, Optional.empty()));
        }

        void assertOneOwner(int expectedMaterialReads) {
            assertEquals(0, refusedLoans, "No nested pool acquisition");
            assertEquals(1, maximumActive, "The original Session transaction is the only connection owner");
            assertEquals(1, loans);
            assertEquals(1, closes);
            assertEquals(0, activeLoans);
            assertEquals(expectedMaterialReads, materialReads);
            assertEquals(0, commandWrites);
            assertEquals(0, commits);
            assertEquals(1, rollbacks);
            assertEquals(1, permissionChecks);
            assertEquals(0, targetCalls);
        }

        Connection connection() {
            boolean[] autoCommit = {true};
            boolean[] closed = {false};
            return proxy(Connection.class, (instance, method, args) -> switch (method.getName()) {
                case "getAutoCommit" -> autoCommit[0];
                case "isReadOnly" -> false;
                case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                case "setAutoCommit" -> { autoCommit[0] = (boolean) args[0]; yield null; }
                case "createStatement" -> statement(null);
                case "prepareStatement" -> statement((String) args[0]);
                case "commit" -> { commits++; yield null; }
                case "rollback" -> { rollbacks++; yield null; }
                case "close" -> {
                    assertFalse(closed[0]);
                    closed[0] = true;
                    activeLoans--;
                    closes++;
                    yield null;
                }
                default -> throw new AssertionError("Unexpected connection call " + method.getName());
            });
        }

        Statement statement(String preparedSql) {
            Map<Integer, Object> arguments = new HashMap<>();
            Class<? extends Statement> type = preparedSql == null ? Statement.class : PreparedStatement.class;
            return proxy(type, (instance, method, args) -> switch (method.getName()) {
                case "setObject", "setString", "setBytes", "setTimestamp", "setInt", "setLong" -> {
                    arguments.put((Integer) args[0], args[1]); yield null;
                }
                case "setQueryTimeout", "close" -> null;
                case "execute" -> {
                    String sql = preparedSql == null ? (String) args[0] : preparedSql;
                    if (!sql.contains("set_config(") && !sql.startsWith("SET LOCAL ")) throw new AssertionError(sql);
                    yield true;
                }
                case "executeUpdate" -> {
                    if (!assembling || !preparedSql.startsWith("INSERT INTO cfa_durable_application_domain")) {
                        commandWrites++;
                        throw new AssertionError("No mutation before the retained-source rejection: " + preparedSql);
                    }
                    yield 1;
                }
                case "executeQuery" -> rows(preparedSql == null ? (String) args[0] : preparedSql, arguments);
                default -> throw new AssertionError("Unexpected statement call " + method.getName());
            });
        }

        ResultSet rows(String sql, Map<Integer, Object> args) {
            if (sql.equals("SELECT current_schema()")) return result(row("schema", "public"));
            if (sql.startsWith("WITH required(relation_name, relation_kind) AS (VALUES\n")) {
                assertTrue(assembling, "Catalog verification belongs to Application assembly");
                assertTrue(sql.contains("actual.relpersistence<>'p'"));
                assertTrue(sql.contains("pg_catalog.to_regclass(expected.relation_name) IS DISTINCT FROM actual.oid"));
                return result(row("permanent_original_relations", true));
            }
            if (sql.endsWith("LIMIT 0")) return result(null);
            if (sql.startsWith("SELECT scope_id,inbox_key_digest"))
                return result(row("scope_id", DOMAIN, "inbox_key_digest", EvidenceDigests.sha256(INBOX_KEY)));
            if (sql.startsWith("SELECT 1 FROM cfa_durable_admission WHERE scope_id<>")
                    || sql.startsWith("SELECT 1 FROM public.cf_durable_run")) return result(null);
            if (sql.startsWith("SELECT * FROM cfa_durable_application_domain")) {
                var pg = (EffectiveProfile.PgExecution) profile.value().execution();
                return result(row("scope_id", DOMAIN, "schema_contract", "cfa.pg-session/1",
                        "transaction_domain_ref", pg.transactionDomainRef(),
                        "deployment_qualification_ref", pg.qualificationRef().substring(7),
                        "content_tenant", NAMESPACE));
            }
            if (sql.startsWith("SELECT * FROM cfa_durable_session_head"))
                return result(row("session_id", interaction.turnRef().sessionRef().sessionId(),
                        "command_scope_ref", interaction.turnRef().sessionRef().scope(), "receipt_coverage", "FULL",
                        "create_command_id", "create", "profile_ref", profile.digest().substring(7),
                        "lifecycle", "OPEN", "visibility_revision", changedVisibility ? 1L : 0L,
                        "release_ref", prepared.source().releaseRef().substring(7)));
            if (sql.startsWith("SELECT scope_kind,retired_at"))
                return result(row("scope_kind", "SESSION", "retired_at", null));
            if (sql.startsWith("SELECT * FROM cfa_durable_command WHERE scope_ref=")) return result(null);
            if (sql.startsWith("SELECT * FROM cfa_durable_command WHERE command_id=")) {
                if ("create".equals(args.get(1))) return result(row("receipt_bytes", creation,
                        "receipt_digest", EvidenceDigests.sha256(creation), "command_id", "create",
                        "scope_ref", "parent-scope", "kind", "CREATE_SESSION"));
                var substituted = new CommandIntentInput.Submit(interaction.turnRef().sessionRef(),
                        new CommandIntentInput.IntentActor("users", "another-source-actor", CommandIntentInput.ActorKind.HUMAN),
                        new CommandIntentInput.SubmitRequest(
                                new CommandIntentInput.UserInput(List.of(MessageContent.text("edit")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
                byte[] intent = CommandIntentCodec.encode(substituted).bytes();
                return result(row("intent_bytes", intent, "intent_digest", EvidenceDigests.sha256(intent),
                        "accepted_at", Timestamp.from(trust.acceptedAt())));
            }
            if (sql.startsWith("SELECT * FROM cfa_durable_submission"))
                return result(row("state", "APPLIED", "run_id", run(),
                        "submit_command_id", prepared.source().submitCommandRef().commandId()));
            if (sql.startsWith("SELECT i.*,c.intent_bytes"))
                return result(row("decided_response_command_id", null, "interaction_state", "OPEN",
                        "request_revision", 1L, "approval_deadline", Timestamp.from(prepared.source().expiresAt()),
                        "binding_run_id", run(), "prepared_call_ref", prepared.digest().substring(7),
                        "source_visibility_revision", changedVisibility ? 1L : 0L));
            if (sql.contains("clock_timestamp()")) return result(row("now", Timestamp.from(trust.acceptedAt().plusSeconds(2))));
            if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                assertEquals(NAMESPACE, args.get(1));
                String ref = "sha256:" + args.get(2);
                Material material = ref.equals(prepared.digest()) ? prepared : trust;
                assertEquals(material.digest(), ref);
                materialReads++;
                byte[] bytes = material.bytes();
                byte[] envelope = MaterialEnvelope.seal(bytes, material.schema(), protection.identity(), key);
                if (damaged && ref.equals(prepared.digest())) envelope[envelope.length - 1] ^= 1;
                return result(row("content", envelope, "storage_format", PostgresMaterialStorage.ENVELOPE,
                        "plaintext_schema", material.schema()));
            }
            throw new AssertionError("Unexpected query " + sql);
        }

        UUID run() { return UUID.fromString(prepared.source().occurrenceRef().runRef().runId()); }
        @Override public void close() { application.close(); }
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        return result;
    }

    private static ResultSet result(Map<String, Object> row) {
        boolean[] first = {row != null};
        List<String> keys = row == null ? List.of() : List.copyOf(row.keySet());
        return proxy(ResultSet.class, (instance, method, args) -> switch (method.getName()) {
            case "next" -> { boolean value = first[0]; first[0] = false; yield value; }
            case "close" -> null;
            case "getMetaData" -> proxy(ResultSetMetaData.class, (metadata, operation, indexes) ->
                    switch (operation.getName()) {
                        case "getColumnCount" -> keys.size();
                        case "getColumnLabel" -> keys.get((int) indexes[0] - 1);
                        default -> throw new AssertionError(operation);
                    });
            case "getObject", "getString", "getBytes", "getTimestamp", "getLong", "getInt", "getBoolean" ->
                    row.get(args[0] instanceof Integer index ? keys.get(index - 1) : args[0]);
            default -> throw new AssertionError("Unexpected row call " + method.getName());
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static byte[] resource(String name) {
        try (var input = PostgresInteractionConnectionOwnershipTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input, name).readAllBytes();
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }

    private static String digest(char value) { return "sha256:" + String.valueOf(value).repeat(64); }
}
