package example.enterprise;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.http.ManagementPrincipal.Permission;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.ManagedAgentService;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import io.github.ohyusu.longo.service.application.ManagedApplications;
import io.github.ohyusu.longo.service.operations.DurableAgentOperations;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import java.net.URI;
import java.nio.file.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Actual Managed Session -> committed READ receipt -> native UNKNOWN -> original recovery -> Session adoption.
 * The business table is only read. The receipt transaction writes bookkeeping, not a business mutation.
 * This fixture does not qualify a generic Managed WRITE publication or create a second runtime Host.
 */
public final class ManagedOperationsVerification {
    private static final DomainKey DOMAIN = DomainKey.of("merchant-a", "report-agent");
    private static final String RECEIPT_SCOPE = "managed-ops-read";
    private static final String RESULT = "{\"reportId\":\"daily-sales\",\"value\":\"original-sql-report\"}";
    private static final ManagementPrincipal PRINCIPAL = new ManagementPrincipal(DOMAIN.tenant(), DOMAIN.application(),
            EnterpriseReadAccess.ALICE, Set.of(Permission.READ_OPERATIONS, Permission.INSPECT_RECOVERY_PAYLOAD,
                    Permission.RECONCILE_TOOL_RESULT));
    private static final Predicate<Permission> CURRENT = permission -> PRINCIPAL.permissions().contains(permission);
    private ManagedOperationsVerification() { }

    /** Arguments: new output directory, explicitly owned loopback database, fixture user, password environment name. */
    public static void main(String[] args) throws Exception {
        require(EnterpriseReadVerification.hasFixtureArguments(args, "longo_operations_"), "OWNED_OPERATIONS_FIXTURE_REQUIRED");
        String password = Objects.requireNonNull(System.getenv(args[3]), "Fixture password environment required");
        Path directory = Path.of(args[0]).toAbsolutePath(); Files.createDirectory(directory);
        PGSimpleDataSource database = new PGSimpleDataSource();
        database.setURL(args[1]); database.setUser(args[2]); database.setPassword(password);
        database.setConnectTimeout(3); database.setSocketTimeout(15);
        ReceiptReadFactory factory = new ReceiptReadFactory(database);
        EnterpriseReadAccess access = new EnterpriseReadAccess();
        byte[] definition = EnterpriseReadFactory.definition(URI.create("http://127.0.0.1:1"));
        var prepared = ManagedApplications.prepare(factory, definition);
        prepared.write(directory.resolve("bundle"));
        EnterpriseReadVerification.writeHostFiles(directory, args[1], args[2], args[3], prepared.releaseRef());
        ManagedApplications.adminInstall(directory.resolve("install.json"));
        Flyway.configure().dataSource(database).table("cfa_business_schema_history").baselineOnMigrate(true)
                .baselineVersion("0").locations("classpath:db/longo-business/postgres").load().migrate();
        try (Connection c = database.getConnection(); Statement statement = c.createStatement()) {
            statement.setQueryTimeout(5);
            statement.execute("CREATE TABLE ops_business_report (report_id text PRIMARY KEY, value text NOT NULL)");
            statement.execute("INSERT INTO ops_business_report VALUES ('daily-sales','original-sql-report')");
        }
        // Only an independently opened, validated original Release supplies the trusted recovery key.
        // An inspection's unknown digest is never dynamically registered or redirected to the latest code.
        final String originalBinding;
        try (var original = ManagedApplications.open(prepared, factory, credential -> "controlled-fixture-secret",
                new ScopeContext("enterprise-host", "merchant-a", "report-agent"))) {
            originalBinding = original.publication().binding().value();
        }
        var launch = ManagedApplications.launch(factory, directory.resolve("host.json"), access);
        List<String> passed = new ArrayList<>();
        List<String> audits = new CopyOnWriteArrayList<>();
        DurableAgentOperations gate;
        RunId lastRun;
        ManagedAgentService serviceOwner = null;
        try {
            ManagedAgentService service = ManagedAgentService.assemble(launch.domains(), launch.maximumDomains());
            serviceOwner = service;
            DurableAgentOperations.AccessPolicy ownership = new DurableAgentOperations.AccessPolicy() {
                public boolean mayAccessRun(ManagementPrincipal principal, DomainKey domain, RunId run, Permission permission) {
                    // This test's actual callback records original Runs before any operator request can use them.
                    // An enterprise host instead joins its existing admission/ownership records here.
                    return DOMAIN.equals(domain) && principal.sameIdentity(PRINCIPAL) && factory.invocations.containsKey(run.value());
                }
                public boolean mayAccessTool(ManagementPrincipal principal, DomainKey domain,
                        io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection original, Permission permission) {
                    return mayAccessRun(principal, domain, original.invocation().runId(), permission)
                            && originalBinding.equals(original.bindingDigest())
                            && original.invocation().toolName().equals(EnterpriseReadFactory.SPEC.name());
                }
            };
            gate = service.operations(DOMAIN, ownership, (domain, original) -> {
                if (!DOMAIN.equals(domain) || !originalBinding.equals(original.bindingDigest())) return null;
                var operation = operation(original.invocation());
                return new DurableAgentOperations.BoundProofQuery(originalBinding, operation,
                        () -> factory.proof(operation));
            }, event -> audits.add(event.stage().name()));
            expectFailure(() -> service.operations(DomainKey.of("another-tenant", "report-agent"), ownership,
                    (domain, original) -> null, event -> {}), "UNREGISTERED_DOMAIN_MUST_NOT_CREATE_OPERATIONS");
            service.start();
            try (SessionHttpServer server = new SessionHttpServer(service, launch.authenticator(), launch.bindAddress(), 8, 32);
                    AgentClient client = AgentClient.open(ClientOptions.of(server.uri(), access.currentToken::get,
                            "enterprise-idp", "alice", ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(15), 4_194_304, 16_777_216))) {
                normal(client, service, gate, factory, database, passed);
                lastRun = revoked(client, gate, factory, access, database, passed);
            }
            service.drain();
            require(gate.getRun(PRINCIPAL, lastRun, CURRENT).isPresent(), "DRAIN_MUST_ALLOW_EXISTING_FACT_READ");
        } finally {
            // Do not release the original source and application while their workers may still use them.
            if (serviceOwner != null) serviceOwner.close();
            launch.resources().close();
        }
        try {
            gate.getRun(PRINCIPAL, lastRun, CURRENT);
            throw new IllegalStateException("CLOSED_OWNER_MUST_REJECT_BORROWED_GATE");
        } catch (ManagedAgentService.LifecycleException closed) {
            require("SERVICE_UNAVAILABLE".equals(closed.getMessage()), "CLOSED_OWNER_MUST_REJECT_BEFORE_SOURCE_ACCESS");
        }
        passed.add("same-owner-lifecycle-allows-drained-inspection-and-rejects-after-close");
        require(factory.dispatches.get() == 2 && factory.sqlReads.get() == 2, "ONE_ORIGINAL_READ_PER_RUN_REQUIRED");
        require(audits.contains("RESULT_SUBMITTED"), "EXISTING_ENTERPRISE_AUDIT_SINK_REQUIRED");
        var report = Map.of("passed", true, "scenarios", passed, "originalBindingDigest", originalBinding,
                "businessReadDispatches", Integer.toString(factory.dispatches.get()), "businessSqlReads", Integer.toString(factory.sqlReads.get()),
                "receiptKind", "READ_RESULT_BOOKKEEPING", "publicManagedWriteQualification", "NOT_CLAIMED",
                "scope", "native-postgresql-original-managed-session-and-recovery");
        byte[] output = InternalMaterialCodec.encode(report, 16384).bytes();
        Files.write(directory.resolve("operations-result.json"), output);
        System.out.println(new String(output, java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void normal(AgentClient client, ManagedAgentService service, DurableAgentOperations gate,
            ReceiptReadFactory factory, PGSimpleDataSource database, List<String> passed) throws Exception {
        var accepted = start(client, "normal");
        try (SessionHandle session = client.session(accepted.turn.sessionRef())) {
            RunId run = originalRun(database, accepted.turn);
            ActiveEffect effect = review(gate, run);
            require(factory.receipts.canonicalReceipt(operation(factory.invocations.get(run.value()))).orElseThrow().equals(RESULT),
                    "BUSINESS_RECEIPT_MUST_HAVE_COMMITTED_BEFORE_RECOVERY");
            require(factory.dispatches.get() == 1 && factory.sqlReads.get() == 1, "LOST_ACK_MUST_NOT_REDISPATCH_READ");
            require(await(session.turn(accepted.turn)).turn().progress().state() != TurnView.Progress.State.TERMINAL,
                    "UNKNOWN_MUST_NOT_PRETEND_TO_COMPLETE");
            var request = new DurableAgentOperations.ReconcileCommand(run, effect.effectId(), effect.reviewRevision(),
                    "核验原业务读取回执", "managed-ops-normal");
            var readOnly = new ManagementPrincipal(DOMAIN.tenant(), DOMAIN.application(), PRINCIPAL.actor(), Set.of(Permission.READ_OPERATIONS));
            expectFailure(() -> gate.inspectTool(readOnly, run, effect.effectId(), permission -> true), "PAYLOAD_AUTHORITY_REQUIRED");
            var original = gate.inspectTool(PRINCIPAL, run, effect.effectId(), CURRENT);
            require(original.invocation().equals(factory.invocations.get(run.value())), "ORIGINAL_FINAL_INVOCATION_REQUIRED");
            var submitted = gate.reconcile(PRINCIPAL, request, CURRENT);
            require(submitted.resultSubmitted() && submitted.toolOutcome().orElseThrow() == ToolResult.Outcome.SUCCEEDED,
                    "ORIGINAL_KNOWN_RESULT_MUST_BE_SUBMITTED");
            var completed = terminal(session, accepted.turn);
            require(completed.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED,
                    "MANAGED_SESSION_MUST_ADOPT_ORIGINAL_RECOVERY: " + completed.turn().progress().termination().orElseThrow().reason());
            var outputs = await(session.outputs(OutputCursor.first(completed), PageReadLimits.maximum()));
            boolean tool = false, answer = false;
            for (OutputRef output : outputs.items()) {
                var material = await(session.content(PublicMaterialRef.from(output), ContentReadOptions.of(65536)));
                if (material instanceof PublicContent.ToolResult result) {
                    require(result.payload().structuredJson().orElseThrow().equals(RESULT), "HISTORY_MUST_CONTAIN_EXACT_ORIGINAL_RECEIPT");
                    tool = true;
                }
                if (material instanceof PublicContent.Message message) {
                    answer |= message.content().stream().anyMatch(part -> part instanceof io.github.ohyusu.longo.api.content.MessageContent.Text text
                            && text.value().equals("The bound report was read."));
                }
            }
            require(tool && answer && factory.modelCalls.get(run.value()).get() == 2, "ORIGINAL_TOOL_AND_FINAL_ANSWER_MUST_BE_ADOPTED_ONCE");
            var lookup = await(session.command(accepted.key));
            require(Arrays.equals(CommandReceiptCodec.encode(accepted.receipt).bytes(),
                    CommandReceiptCodec.encode(lookup.commandView().orElseThrow().receipt()).bytes()), "ORIGINAL_ADMISSION_MUST_REMAIN_EXACT");
            require(gate.listActiveWork(PRINCIPAL, ActiveWorkQuery.firstPage(new ProcessRunId(run.value()), 200), CURRENT).items()
                    .stream().noneMatch(item -> item instanceof ActiveEffect active && active.effectId().equals(effect.effectId())),
                    "SETTLED_EFFECT_MUST_NOT_BE_ACTIVE");
            Map<String,String> before = receipts(database, run);
            var replay = gate.reconcile(PRINCIPAL, request, CURRENT);
            require(replay.resultSubmitted() && before.equals(receipts(database, run)) && factory.dispatches.get() == 1,
                    "REPLAY_AFTER_SELECTION_MUST_USE_ORIGINAL_NATIVE_IDEMPOTENCE");
            passed.add("native-callback-ack-loss-leaves-committed-business-read-receipt-and-original-unknown");
            passed.add("same-managed-host-recovery-adopts-exact-tool-receipt-and-final-session-history");
            passed.add("resolved-original-request-replays-without-active-work-or-new-dispatch");
        }
    }

    private static RunId revoked(AgentClient client, DurableAgentOperations gate, ReceiptReadFactory factory,
            EnterpriseReadAccess access, PGSimpleDataSource database, List<String> passed) throws Exception {
        var accepted = start(client, "revoked");
        try (SessionHandle session = client.session(accepted.turn.sessionRef())) {
            RunId run = originalRun(database, accepted.turn); ActiveEffect effect = review(gate, run);
            access.resourceAllowed.set(false);
            var request = new DurableAgentOperations.ReconcileCommand(run, effect.effectId(), effect.reviewRevision(),
                    "记录原事实但保留当前资源撤权", "managed-ops-revoked");
            var result = gate.reconcile(PRINCIPAL, request, CURRENT);
            require(result.resultSubmitted() && result.toolOutcome().orElseThrow() == ToolResult.Outcome.SUCCEEDED,
                    "KNOWN_BUSINESS_FACT_REMAINS_DISTINCT_FROM_CURRENT_ADOPTION");
            var stopped = terminal(session, accepted.turn);
            require(stopped.turn().progress().termination().orElseThrow().reason() != TurnView.Termination.Reason.COMPLETED,
                    "CURRENT_RESOURCE_REVOCATION_MUST_PREVENT_RECOVERED_RESULT_ADOPTION");
            require(factory.modelCalls.get(run.value()).get() == 1, "RECOVERY_MUST_NOT_BYPASS_CURRENT_RESOURCE_GATE");
            Map<String,String> original = receipts(database, run);
            require(original.keySet().stream().filter(key -> key.endsWith("/tool")).count() == 1
                    && original.keySet().stream().filter(key -> key.endsWith("/tool:result")).count() == 1,
                    "ORIGINAL_FACT_AND_CURRENT_STOP_SELECTION_MUST_BOTH_BE_RETAINED");
            access.resourceAllowed.set(true);
            var reread = terminal(session, accepted.turn);
            require(reread.turn().progress().termination().orElseThrow().reason() != TurnView.Termination.Reason.COMPLETED
                    && original.equals(receipts(database, run)) && factory.modelCalls.get(run.value()).get() == 1,
                    "RESTORED_PERMISSION_MUST_NOT_REWRITE_ORIGINAL_STOP_SELECTION");
            passed.add("recovery-records-known-fact-but-original-managed-current-resource-gate-selects-stop");
            passed.add("restored-access-does-not-reopen-or-rewrite-the-original-selected-result");
            return run;
        } finally { access.resourceAllowed.set(true); }
    }

    private record Accepted(TurnRef turn, CommandKey key, CommandReceipt receipt) {}
    private static Accepted start(AgentClient client, String name) throws Exception {
        ParentScopeRef parent = ParentScopeRef.of(await(client.creationScope()).scope());
        var created = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("ops-create-" + name))));
        SessionRef ref = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
        try (SessionHandle session = client.session(ref)) {
            var key = CommandKey.of("ops-submit-" + name);
            var receipt = accepted(await(session.submit(SubmitRequest.text("Read the original daily-sales report"), key)));
            return new Accepted(((CommandReceipt.TurnAccepted) receipt.result()).turnRef(), key, receipt);
        }
    }

    private static ActiveEffect review(DurableAgentOperations gate, RunId run) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        do {
            try {
                var page = gate.listActiveWork(PRINCIPAL, ActiveWorkQuery.firstPage(new ProcessRunId(run.value()), 200), CURRENT);
                for (var item : page.items()) if (item instanceof ActiveEffect effect && effect.reviewRequired()) return effect;
            } catch (SecurityException beforeCallback) { /* ownership becomes known only at the original trusted callback */ }
            Thread.sleep(20);
        } while (System.nanoTime() < end);
        throw new IllegalStateException("ORIGINAL_CALLBACK_DID_NOT_REACH_NATIVE_REVIEW");
    }

    private static RunId originalRun(PGSimpleDataSource database, TurnRef turn) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        do {
            try (Connection c = database.getConnection(); var query = c.prepareStatement(
                    "SELECT run_id::text FROM cfa_durable_submission WHERE session_id=? AND turn_id=?")) {
                query.setQueryTimeout(5); query.setString(1, turn.sessionRef().sessionId()); query.setString(2, turn.turnId());
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) {
                        String value = rows.getString(1);
                        require(!rows.next(), "UNIQUE_ORIGINAL_RUN_REQUIRED");
                        // Original accepted submission can still be queued before its native Run is bound.
                        if (value != null) return new RunId(value);
                    }
                }
            }
            Thread.sleep(20);
        } while (System.nanoTime() < end);
        throw new IllegalStateException("ORIGINAL_SESSION_EXECUTION_ID_REQUIRED");
    }

    private static Map<String,String> receipts(PGSimpleDataSource database, RunId run) throws Exception {
        Map<String,String> result = new TreeMap<>();
        try (Connection c = database.getConnection(); var query = c.prepareStatement(
                "SELECT effect_id,operation,result_digest FROM cfa_durable_receipt WHERE run_id=? ORDER BY effect_id,operation")) {
            query.setQueryTimeout(5); query.setString(1, run.value());
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) result.put(rows.getString(1) + "/" + rows.getString(2), rows.getString(3)); }
        }
        return result;
    }

    private static BusinessOperation operation(ToolInvocation invocation) {
        require(invocation.toolName().equals(EnterpriseReadFactory.SPEC.name())
                && invocation.input().raw().equals("{\"period\":\"today\"}"), "EXACT_READ_OPERATION_REQUIRED");
        return BusinessOperation.of(RECEIPT_SCOPE, "daily-sales", invocation.runId().value() + ":" + invocation.callId().value(), invocation);
    }

    /** Original application-owned business read plus permanent receipt; callback always loses its result after commit. */
    public static final class ReceiptReadFactory implements ManagedApplicationFactory {
        private final EnterpriseReadFactory declaration = new EnterpriseReadFactory();
        private final PostgresBusinessReceipts receipts;
        final ConcurrentMap<String, ToolInvocation> invocations = new ConcurrentHashMap<>();
        final ConcurrentMap<String, AtomicInteger> modelCalls = new ConcurrentHashMap<>();
        final AtomicInteger dispatches = new AtomicInteger(), sqlReads = new AtomicInteger();
        ReceiptReadFactory(PGSimpleDataSource database) { receipts = new PostgresBusinessReceipts(database, RECEIPT_SCOPE, 5); }
        BusinessProof proof(BusinessOperation operation) {
            BusinessProof proof = receipts.query(operation);
            if (proof.kind() != BusinessProof.Kind.OPERATION_RESULT) return proof;
            // The original application version owns its receipt-to-tool schema mapping. The generic
            // receipt authority preserves text; this declared READ requires the exact JSON as structured output.
            // UNKNOWN and conflicting proof never acquire a fabricated success payload.
            return BusinessProof.result(proof.operation(), ToolResult.successJson(proof.result().orElseThrow().requireTextOnly()));
        }
        public String definitionSchema() { return EnterpriseReadFactory.SCHEMA; }
        public Description describe(byte[] original) { return declaration.describe(original); }
        public Instance open(byte[] original, Credentials credentials) {
            var d = describe(original);
            Agent agent = Agent.builder().id(d.agentId()).version(d.version()).instructions(d.instructions())
                    .model(new EnterpriseReadFactory.ControlledModel(modelCalls))
                    .tools(List.of(ManagedApplicationFactory.onlineTool(d.tools().get(0)))).build();
            return new Instance(agent, () -> {}, Map.of(EnterpriseReadFactory.SPEC.name(), (request, execution) -> {
                require(EnterpriseReadAccess.REPORT.equals(request.resource()), "ORIGINAL_TRUSTED_RESOURCE_REQUIRED");
                ToolInvocation invocation = request.invocation(); invocations.putIfAbsent(invocation.runId().value(), invocation);
                dispatches.incrementAndGet();
                receipts.execute(operation(invocation), connection -> {
                    sqlReads.incrementAndGet();
                    try (var query = connection.prepareStatement("SELECT value FROM ops_business_report WHERE report_id=?")) {
                        query.setQueryTimeout(5); query.setString(1, "daily-sales");
                        try (ResultSet rows = query.executeQuery()) {
                            require(rows.next() && rows.getString(1).equals("original-sql-report"), "ORIGINAL_SQL_REPORT_REQUIRED");
                        }
                    }
                    return RESULT;
                });
                // Original transaction has returned after commit. No engine table or evidence is edited by the fixture.
                throw new IllegalStateException("Owned read response loss after business receipt commit");
            }));
        }
    }

    private static TurnResponse terminal(SessionHandle session, TurnRef turn) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            var response = await(session.turn(turn));
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) return response;
            Thread.sleep(20);
        } while (System.nanoTime() < end);
        throw new IllegalStateException("ORIGINAL_MANAGED_TURN_DID_NOT_SETTLE");
    }
    private static CommandReceipt accepted(CommandReply<?> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "ACCEPTANCE_UNCONFIRMED_KEEP_ORIGINAL_KEY");
        return ((CommandReply.Accepted<?>) reply).receipt();
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(15, TimeUnit.SECONDS); }
    private static void expectFailure(Runnable action, String code) {
        try { action.run(); } catch (RuntimeException expected) { return; }
        throw new IllegalStateException(code);
    }
    private static void require(boolean value, String code) { if (!value) throw new IllegalStateException(code); }
}
