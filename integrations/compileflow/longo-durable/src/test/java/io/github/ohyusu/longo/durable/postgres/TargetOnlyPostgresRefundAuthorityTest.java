package io.github.ohyusu.longo.durable.postgres;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.stream.IntStream;
import javax.crypto.spec.SecretKeySpec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority.Action;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority.Receipt;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority.Result;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority.Status;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority.TargetAccess;
import io.github.ohyusu.longo.durable.business.TrustedRefundAttempt;
import io.github.ohyusu.longo.durable.material.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Target-only PostgreSQL contract tests. Synthetic verified inputs are constructed in this package
 * solely to isolate the target transaction. They are NOT evidence of native CF adoption, Managed
 * Session/RESPOND integration, credential authenticity, or pg-trusted-write/1 qualification.
 * Each fixture uses a distinct target domain; this class never cleans a database or drops schemas.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class TargetOnlyPostgresRefundAuthorityTest {
    private static DataSource database;
    private static final ActorRef A = new ActorRef("identity", "submitter", ActorRef.Kind.HUMAN);
    private static final ActorRef B = new ActorRef("identity", "approver", ActorRef.Kind.HUMAN);
    private static final ActorRef H = new ActorRef("identity", "executor", ActorRef.Kind.SERVICE);
    private static final ActorRef ADMIN = new ActorRef("identity", "administrator", ActorRef.Kind.HUMAN);
    private static final String ACCOUNT = "account";
    private static final String SOURCE = "trusted-cfa";
    private static final TargetAccess ACCESS =
            new TargetAccess("orders", "refund-slot", "credentials", "refund-logical", "refund-target");

    @BeforeAll
    static void schema() {
        var pg = new PGSimpleDataSource();
        pg.setURL(System.getenv("LONGO_DURABLE_TEST_URL"));
        pg.setUser(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        pg.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        pg.setConnectTimeout(3);
        pg.setSocketTimeout(15);
        database = pg;
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_refund_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo-refund/postgres")
            .load()
            .migrate();
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "remote_apply"})
    void refundMutationCommitsWithSynchronousDurabilityAndRestoresInheritedMode(String inherited) throws Exception {
        Fixture f = new Fixture();
        CommitModes modes = new CommitModes(inherited);

        Receipt receipt = confirmed(f.authority(modes.wrap(database)).executeRefund(f.verified, f.attempt()));

        String required = "remote_apply".equals(inherited) ? "remote_apply" : "on";
        assertThat(modes.atMutation).isEqualTo(required);
        assertThat(modes.atCommit).isEqualTo(required);
        assertThat(modes.commits).hasValue(1);
        assertThat(modes.atRelease).isEqualTo(inherited);
        assertThat(modes.releasedAutoCommit).isTrue();
        assertThat(modes.releasedIsolation).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
        f.assertCommittedOnce(receipt.receipt().bytes());
    }

    @Test
    void failureToEstablishCommitDurabilityCannotExecuteRefund() throws Exception {
        Fixture f = new Fixture();
        CommitModes modes = new CommitModes("off");
        modes.failConfiguration = true;

        Result<Receipt> result = f.authority(modes.wrap(database)).executeRefund(f.verified, f.attempt());

        assertThat(result.status()).isEqualTo(Status.ATTEMPT_ROLLED_BACK);
        assertThat(modes.atMutation).isNull();
        assertThat(modes.commits).hasValue(0);
        assertThat(modes.atRelease).isEqualTo("off");
        assertThat(modes.releasedAutoCommit).isTrue();
        assertThat(modes.releasedIsolation).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
        f.assertUnchanged();
    }

    @Test
    void eightConcurrentSameKeyCallsCommitOneMutationAndReturnOriginalReceiptBytes() throws Exception {
        Fixture f = new Fixture();
        var workers = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        try {
            var futures = IntStream
                .range(0, 8)
                .mapToObj(i -> workers.submit(() -> {
                    await(start);
                    return f.authority.executeRefund(f.verified, f.attempt());
                }))
                .toList();
            start.countDown();
            byte[] original = null;
            for (var future : futures) {
                Receipt receipt = confirmed(future.get(12, TimeUnit.SECONDS));
                if (original == null) {
                    original = receipt.receipt().bytes();
                }
                assertThat(receipt.receipt().bytes()).containsExactly(original);
            }
            f.assertCommittedOnce(original);
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void committedButLostAcknowledgementStillAbortsAfterSuccessfulRollbackAndQueriesOriginalResult() throws Exception {
        Fixture f = new Fixture();
        var faults = new ConnectionFaults();
        faults.loseCommitAck.set(true);
        var result = f.authority(faults.wrap(database)).executeRefund(f.verified, f.attempt());
        assertThat(result.status()).isEqualTo(Status.UNCONFIRMED);
        assertThat(result.reason()).isEqualTo("COMMIT_UNCONFIRMED");
        assertThat(faults.commits).hasValue(1);
        assertThat(faults.rollbacks).hasValue(1);
        assertThat(faults.aborts).hasValue(1);
        assertThat(faults.restores).hasValue(0);
        assertThat(faults.closes).hasValue(1);
        DataSource unavailable = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                                   proxy,
                                                                                                                                                   method,
                                                                                                                                                   args
                                                                                                                                           ) -> {
            if (method.getName().equals("getConnection")) {
                throw new SQLException("injected temporary query outage");
            }
            return method.invoke(database, args);
        });
        assertThat(f.authority(unavailable).queryRefund(f.operation, f.resource, H).status()).isEqualTo(Status.UNKNOWN);
        Receipt original = confirmed(f.authority.queryRefund(f.operation, f.resource, H));
        f.assertCommittedOnce(original.receipt().bytes());
        assertThat(confirmed(f.authority.queryRefund(f.operation, f.resource, H)).receipt().bytes())
            .containsExactly(original.receipt().bytes());
    }

    @Test
    void expiredApprovalAllowsOnlyExactRegistrationReplayAndNeverNewDispatch() throws Exception {
        // Move only the authority's database clock forward. Registry reads and mutations use actual PG.
        DataSource later = proxyDataSource(database, c -> (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName()) && "SELECT clock_timestamp()".equals(args[0]))
                        return c.prepareStatement("SELECT clock_timestamp() + interval '1 hour'");
                    return invoke(c, method, args);
                }));
        var existing = new Fixture();
        var authority = existing.authority(later);
        assertThat(confirmed(authority.registerAppliedApproval(H, existing.verified)))
                .isEqualTo(existing.verified.approvalFact().digest());
        assertThat(authority.executeRefund(existing.verified, existing.attempt()).status()).isEqualTo(Status.DENIED);
        assertThat(existing.count("approval_registry")).isOne();
        existing.assertUnchanged();
        var fresh = new Fixture(false);
        assertThat(fresh.authority(later).registerAppliedApproval(H, fresh.verified).status()).isEqualTo(Status.DENIED);
        assertThat(fresh.count("approval_registry")).isZero();
        fresh.assertUnchanged();
    }

    @Test
    void approvalRegistrationCommitAckLossRetainsExactlyTheOriginalApproval() throws Exception {
        Fixture f = new Fixture(false);
        var faults = new ConnectionFaults();
        faults.loseCommitAck.set(true);
        var uncertain = f.authority(faults.wrap(database)).registerAppliedApproval(H, f.verified);
        assertThat(uncertain.status()).isEqualTo(Status.UNCONFIRMED);
        assertThat(faults.aborts).hasValue(1);
        assertThat(confirmed(f.authority.registerAppliedApproval(H, f.verified))).isEqualTo(f.verified
            .approvalFact()
            .digest());
        assertThat(f.count("approval_registry")).isOne();
        f.assertUnchanged();
        Receipt original = confirmed(f.authority.executeRefund(f.verified, f.attempt()));
        f.assertCommittedOnce(original.receipt().bytes());
    }

    @Test
    void confirmedCommitSurvivesConnectionRestorationAndCloseFailures() throws Exception {
        Fixture f = new Fixture();
        var faults = new ConnectionFaults();
        faults.failRestore = true;
        faults.failClose = true;
        Receipt original = confirmed(f.authority(faults.wrap(database)).executeRefund(f.verified, f.attempt()));
        assertThat(faults.commits).hasValue(1);
        assertThat(faults.aborts).hasValue(1);
        assertThat(faults.closes).hasValue(1);
        f.assertCommittedOnce(original.receipt().bytes());
    }

    @Test
    void failureAfterMutationRollsBackMutationRefundAndPreparingReceiptTogether() throws Exception {
        Fixture f = new Fixture();
        var faults = new ConnectionFaults();
        faults.failAfterRefundInsert = true;
        var result = f.authority(faults.wrap(database)).executeRefund(f.verified, f.attempt());
        assertThat(result.status()).isEqualTo(Status.ATTEMPT_ROLLED_BACK);
        assertThat(faults.rollbacks).hasValue(1);
        f.assertUnchanged();
        Receipt original = confirmed(f.authority.executeRefund(f.verified, f.attempt()));
        f.assertCommittedOnce(original.receipt().bytes());
    }

    @ParameterizedTest
    @EnumSource(RevokedActor.class)
    void revocationGuardWinsBeforeDispatchSoCurrentPermissionDeniesMutation(RevokedActor revoked) throws Exception {
        Fixture f = new Fixture();
        var revokeGate = new GuardGate("FOR UPDATE", true);
        var executeGate = new GuardGate("FOR SHARE", false);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var revocation = workers.submit(() -> f
                .authority(revokeGate.wrap(database))
                .setPermission(ADMIN, revoked.actor, revoked.action, revoked.limit, false, 0));
            await(revokeGate.acquired);
            var dispatch =
                    workers.submit(() -> f
                .authority(executeGate.wrap(database))
                .executeRefund(f.verified, f.attempt()));
            await(executeGate.requested);
            awaitDatabaseBlocked(executeGate.backendPid.get());
            revokeGate.release.countDown();
            assertThat(confirmed(revocation.get(12, TimeUnit.SECONDS))).isEqualTo(1L);
            assertThat(dispatch.get(12, TimeUnit.SECONDS).status()).isEqualTo(Status.DENIED);
            f.assertUnchanged();
        } finally {
            revokeGate.release.countDown();
            executeGate.release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void dispatchGuardWinsThenRevocationWaitsForCommittedOriginalReceipt() throws Exception {
        Fixture f = new Fixture();
        var executeGate = new GuardGate("FOR SHARE", true);
        var revokeGate = new GuardGate("FOR UPDATE", false);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var dispatch =
                    workers.submit(() -> f
                .authority(executeGate.wrap(database))
                .executeRefund(f.verified, f.attempt()));
            await(executeGate.acquired);
            var revocation = workers.submit(() -> f
                .authority(revokeGate.wrap(database))
                .setPermission(ADMIN, B, Action.REFUND_APPROVE, 1000L, false, 0));
            await(revokeGate.requested);
            awaitDatabaseBlocked(revokeGate.backendPid.get());
            executeGate.release.countDown();
            Receipt original = confirmed(dispatch.get(12, TimeUnit.SECONDS));
            assertThat(confirmed(revocation.get(12, TimeUnit.SECONDS))).isEqualTo(1L);
            assertThat(f.authority.executeRefund(f.verified, f.attempt()).status()).isEqualTo(Status.DENIED);
            f.assertCommittedOnce(original.receipt().bytes());
        } finally {
            executeGate.release.countDown();
            revokeGate.release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void revokedApprovalDeniesNewDispatchButKeepsOriginalReceiptQueryable() throws Exception {
        Fixture f = new Fixture();
        Receipt original = confirmed(f.authority.executeRefund(f.verified, f.attempt()));
        assertThat(confirmed(f.authority.revokeApproval(ADMIN, f.verified.approvalFact().digest(), 0))).isEqualTo(1L);
        var rejected = f.authority.executeRefund(f.verified, f.attempt());
        assertThat(rejected.status()).isEqualTo(Status.DENIED);
        assertThat(rejected.reason()).isEqualTo("APPROVAL_REVOKED");
        f.assertCommittedOnce(original.receipt().bytes());
    }

    @Test
    void expiredAttemptCannotRedispatchButOriginalReceiptQueryRemainsAvailable() throws Exception {
        Fixture f = new Fixture();
        Receipt original = confirmed(f.authority.executeRefund(f.verified, f.attempt()));
        var prior = f.attempt();
        var expired = new TrustedRefundAttempt(prior.executor(), prior.invocation(), prior.credential(), prior.budget(),
                prior.runtimeAttestationRef(), prior.preparedCallRef(), prior.sourceToolCallId(), prior.toolBindingId(),
                f.now.minusSeconds(1));
        var rejected = f.authority.executeRefund(f.verified, expired);
        assertThat(rejected.status()).isEqualTo(Status.DENIED);
        assertThat(rejected.reason()).isEqualTo("AUTHORIZATION_DEADLINE_ELAPSED");
        f.assertCommittedOnce(original.receipt().bytes());
    }

    @Test
    void namespaceAccountAndEveryCredentialBindingMismatchRejectBeforeMutation() throws Exception {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> f.authority.queryRefund(f.operation, f.resource("wrong-account", "orders"), H))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> f.authority.queryRefund(f.operation, f.resource(ACCOUNT, "wrong-namespace"), H))
            .isInstanceOf(IllegalArgumentException.class);
        for (int field = 0; field < 6; field++) {
            String[] values = {ACCESS.credentialSlot(), ACCESS.credentialAuthorityId(), ACCESS.logicalCredentialId(),
                    ACCOUNT,
                    f.domain.authorityId(), ACCESS.audience()};
            values[field] = "wrong-binding";
            var wrongCredential =
                    new CredentialResolutionEvidence(values[0], values[1], values[2], values[3], values[4], values[5],
                            f.now);
            var original = f.attempt();
            var wrong = new TrustedRefundAttempt(H, original.invocation(), wrongCredential, original.budget(),
                    original.runtimeAttestationRef(), original.preparedCallRef(), original.sourceToolCallId(),
                    original.toolBindingId(), original.deadline());
            assertThatThrownBy(() -> f.authority.executeRefund(f.verified, wrong)).isInstanceOf(
                    IllegalArgumentException.class);
        }
        f.assertUnchanged();
    }

    @Test
    void distinctPreparationAndDispatchEffectsAreValidButAnotherRunCannotBorrowApproval() throws Exception {
        Fixture f = new Fixture();
        var original = f.attempt();
        var otherRun = new InvocationAuthority(new OccurrenceRef(new RunRef("cf-domain", UUID.randomUUID().toString()),
                        original.invocation().occurrenceRef().effectId()), digest('d'), 1, f.now, f.now.plusSeconds(30),
                f.now);
        var wrong = new TrustedRefundAttempt(H, otherRun, original.credential(), original.budget(),
                original.runtimeAttestationRef(), original.preparedCallRef(), original.sourceToolCallId(),
                original.toolBindingId(), original.deadline());
        assertThatThrownBy(() -> f.authority.executeRefund(f.verified, wrong)).isInstanceOf(
                IllegalArgumentException.class);
        f.assertUnchanged();
        Receipt receipt = confirmed(f.authority.executeRefund(f.verified, original));
        assertThat(receipt.dispatch().occurrenceRef()).isEqualTo(original.invocation().occurrenceRef());
        assertThat(receipt.dispatch().occurrenceRef().effectId())
            .isNotEqualTo(f.verified.preparedCall().source().occurrenceRef().effectId());
        f.assertCommittedOnce(receipt.receipt().bytes());
    }

    @Test
    void differentIntentUnderOriginalBusinessKeyConflictsAndCannotReplaceReceiptBytes() throws Exception {
        Fixture f = new Fixture();
        Receipt original = confirmed(f.authority.executeRefund(f.verified, f.attempt()));
        var changed = new BusinessOperationIdentity(f.operation.identity(), digest('e'));
        assertThat(f.authority.queryRefund(changed, f.resource, H).status()).isEqualTo(Status.CONFLICT);
        f.assertCommittedOnce(original.receipt().bytes());
        try (var c = database.getConnection();
                var s = c.prepareStatement("UPDATE cfa_refund.refund_receipt SET receipt_bytes=? WHERE authority_id=?")) {
            s.setBytes(1, new byte[] {1});
            s.setString(2, f.domain.authorityId());
            assertThatThrownBy(s::executeUpdate).isInstanceOf(SQLException.class);
        }
        f.assertCommittedOnce(original.receipt().bytes());
    }

    @Test
    void deferredSchemaConstraintCannotCommitPreparingReceipt() throws Exception {
        Fixture f = new Fixture();
        try (var c = database.getConnection()) {
            c.setAutoCommit(false);
            try (var s = c.prepareStatement(
                    "INSERT INTO cfa_refund.refund_receipt(authority_id,tenant_id,application_id,operation_namespace,"
                    + "business_key,account_id,resource_id,resource_namespace,intent_ref,state) VALUES (?,?,?,?,?,?,?,?,?,'PREPARING')")) {
                bind(s, f.domain.authorityId(), f.domain.tenantId(), f.domain.applicationId(),
                        f.operation.identity().namespace(), f.operation.identity().businessKey(), ACCOUNT, "order",
                        "orders", f.operation.intentRef());
                assertThat(s.executeUpdate()).isOne();
            }
            assertThatThrownBy(c::commit)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("PREPARING receipt may not survive");
            c.rollback();
        }
        f.assertUnchanged();
    }

    enum RevokedActor {
        EXECUTOR(H, Action.TARGET_EXECUTE, null),
        SUBMITTER(A, Action.REFUND_REQUEST, 1000L),
        APPROVER(B, Action.REFUND_APPROVE, 1000L);
        final ActorRef actor;
        final Action action;
        final Long limit;

        RevokedActor(ActorRef actor, Action action, Long limit) {
            this.actor = actor;
            this.action = action;
            this.limit = limit;
        }
    }

    private static final class Fixture {
        final ScopeContext domain = new ScopeContext("target-" + UUID.randomUUID(), "tenant", "application");
        final PostgresRefundAuthority authority = authority(database);
        final Instant now;
        final Instant expires;
        final TargetResource resource = resource(ACCOUNT, "orders");
        final RefundParameters parameters = new RefundParameters("order", 100, 0);
        final BusinessOperationIdentity operation;
        final VerifiedAppliedApproval verified;
        byte[] firstPersistedReceiptBytes;

        Fixture() throws Exception {
            this(true);
        }

        Fixture(boolean register) throws Exception {
            try (var c = database.getConnection();
                    var s = c.createStatement();
                    var r = s.executeQuery("SELECT clock_timestamp()")) {
                r.next();
                now = r.getTimestamp(1).toInstant().truncatedTo(ChronoUnit.MICROS);
            }
            expires = now.plusSeconds(300);
            BusinessKey key = new BusinessKey(domain.authorityId(), domain.tenantId(), domain.applicationId(), "refund",
                    "original-request");
            operation = new BusinessOperationIdentity(key, new RefundIntent(key, resource, parameters, digest('a')).digest());
            bootstrap();
            assertThat(confirmed(authority.createRefundRequest(A, key, resource, parameters))).isEqualTo(key.businessKey());
            verified = syntheticTargetOnlyApproval();
            if (register) {
                assertThat(confirmed(authority.registerAppliedApproval(H, verified))).isEqualTo(verified
                    .approvalFact()
                    .digest());
            }
        }

        PostgresRefundAuthority authority(DataSource source) {
            var key = new MaterialEnvelope.KeyMaterial("test-key-authority", "test-key-v1",
                    new SecretKeySpec(new byte[32], "AES"));
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("target-test-storage", domain),
                    key, MaterialEnvelope.KeyRing.of(key));
            return new PostgresRefundAuthority(source, domain, ACCOUNT, SOURCE, ACCESS, protection, 10);
        }

        TargetResource resource(String account, String namespace) {
            return TargetResource.order(domain.authorityId(), domain.tenantId(), domain.applicationId(), account,
                    namespace, "order");
        }

        void bootstrap() throws Exception {
            try (var c = database.getConnection()) {
                try (var s = c.prepareStatement("INSERT INTO cfa_refund.security_guard VALUES (?,?,?,0)")) {
                    bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId());
                    s.executeUpdate();
                }
                for (var grant :
                        List.of(new Grant(ADMIN, Action.TARGET_ADMIN, null), new Grant(H, Action.TARGET_EXECUTE, null),
                                new Grant(H, Action.TARGET_RECONCILE, null),
                                new Grant(H, Action.TARGET_REGISTER_APPROVAL, null),
                                new Grant(A, Action.REFUND_REQUEST, 1000L), new Grant(B, Action.REFUND_APPROVE, 1000L))) {
                    try (var s =
                            c.prepareStatement(
                                    "INSERT INTO cfa_refund.permission_grant VALUES (?,?,?,?,?,?,?,?,?,?,true)")) {
                        bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), grant.actor.issuerId(),
                                grant.actor.subjectId(), grant.actor.kind().name(), grant.action.name(), ACCOUNT, "CNY",
                                grant.limit);
                        s.executeUpdate();
                    }
                }
                try (var s = c.prepareStatement("INSERT INTO cfa_refund.orders VALUES (?,?,?,?,?,'CNY',500,0)")) {
                    bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), ACCOUNT, "order");
                    s.executeUpdate();
                }
            }
        }

        /**
         * Deliberately synthetic trust chain: only the target authority is under test here.
         */
        VerifiedAppliedApproval syntheticTargetOnlyApproval() {
            var session = SessionRef.of("source-scope", "session");
            var turn = TurnRef.of(session, "turn");
            var interaction = InteractionRef.of(turn, "interaction");
            var submit = CommandRef.of(session.scope(), "submit");
            var response = CommandRef.of(session.scope(), "respond");
            var scope = new ScopeContext(SOURCE, domain.tenantId(), domain.applicationId());
            var security = new SecurityAuthority("security", "realm");
            var submitTrust = new CommandTrust(session.scope(), scope, submit, A, A, security, now.minusSeconds(3));
            var approverTrust = new CommandTrust(session.scope(), scope, response, B, B, security, now.minusSeconds(1));
            var run = new RunRef("cf-domain", UUID.randomUUID().toString());
            var source = new PreparedOperationSource(turn, submit, new OccurrenceRef(run, UUID.randomUUID().toString()),
                    digest('1'), submitTrust.digest(), digest('2'), digest('3'), "source-call", "refund-tool",
                    new SchemaContent("json", 1, "jcs", new Blob(digest('4'), 2, "application/json")),
                    "refund-resource", digest('5'), now.minusSeconds(2), expires, 0);
            var p = new PreparedCall(source, parameters, resource, operation, PostgresRefundAuthority.sqlTemplateRef());
            var decision = new ApprovalDecision.Approve(p.digest());
            var nativeEvidence = new NativeAdoptionEvidence(response, interaction, run, digest('7'), digest('8'),
                    p.digest(), digest('9'), "wait", 4, digest('a'),
                    now.minusSeconds(1), digest('b'), 1,
                    new AuthorityCut(session.scope(), 4, now), now);
            var af = new ApprovalFact(interaction, 1, p.digest(), response, digest('c'), approverTrust.digest(),
                    decision, p.source().approvalPolicyRef(), nativeEvidence.digest(), 4, nativeEvidence.observedAt(),
                    now, expires, 0);
            return new VerifiedAppliedApproval(p, af, submitTrust, approverTrust, nativeEvidence);
        }

        TrustedRefundAttempt attempt() {
            PreparedCall p = verified.preparedCall();
            var invocation = new InvocationAuthority(new OccurrenceRef(p.source().occurrenceRef().runRef(),
                            UUID.randomUUID().toString()), digest('d'), 1, now, now.plusSeconds(30), now);
            var credential = new CredentialResolutionEvidence(ACCESS.credentialSlot(), ACCESS.credentialAuthorityId(),
                    ACCESS.logicalCredentialId(), ACCOUNT, domain.authorityId(), ACCESS.audience(), now);
            return new TrustedRefundAttempt(H, invocation, credential,
                    new BudgetEvidence("budget", "root", "reservation", expires), digest('f'), p.digest(),
                    p.source().sourceToolCallId(), p.source().toolBindingId(), expires);
        }

        void assertCommittedOnce(byte[] original) throws Exception {
            assertThat(count("refund")).isOne();
            assertThat(count("refund_receipt")).isOne();
            assertOrder(400, 1);
            Receipt receipt = confirmed(authority.queryRefund(operation, resource, H));
            assertThat(receipt.receipt().bytes()).containsExactly(original);
            try (var c = database.getConnection();
                    var s =
                    c.prepareStatement("SELECT state,receipt_bytes FROM cfa_refund.refund_receipt WHERE authority_id=?")) {
                s.setString(1, domain.authorityId());
                try (var r = s.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getString(1)).isEqualTo("COMMITTED");
                    byte[] stored = r.getBytes(2);
                    assertThat(stored).isNotEmpty().isNotEqualTo(original);
                    int headerLength = ByteBuffer.wrap(stored).getInt();
                    assertThat(headerLength).isBetween(1, 4076);
                    StorageHeader header = StorageHeader.read(Arrays.copyOfRange(stored, 4, 4 + headerLength));
                    assertThat(header.plaintextDigest()).isEqualTo(receipt.receipt().digest());
                    assertThat(header.plaintextSchema()).isEqualTo(TargetReceipt.SCHEMA);
                    assertThat(header.scopeContext()).isEqualTo(domain);
                    if (firstPersistedReceiptBytes == null) {
                        firstPersistedReceiptBytes = stored.clone();
                    }
                    assertThat(stored).containsExactly(firstPersistedReceiptBytes);
                }
            }
        }

        void assertUnchanged() throws Exception {
            assertThat(count("refund")).isZero();
            assertThat(count("refund_receipt")).isZero();
            assertOrder(500, 0);
        }

        long count(String table) throws Exception {
            if (!List.of("refund", "refund_receipt", "approval_registry").contains(table)) {
                throw new IllegalArgumentException();
            }
            try (var c = database.getConnection();
                    var s = c.prepareStatement("SELECT count(*) FROM cfa_refund." + table + " WHERE authority_id=?")) {
                s.setString(1, domain.authorityId());
                try (var r = s.executeQuery()) {
                    r.next();
                    return r.getLong(1);
                }
            }
        }

        void assertOrder(long amount, long version) throws Exception {
            try (var c = database.getConnection();
                    var s =
                    c.prepareStatement("SELECT refundable_minor,version FROM cfa_refund.orders WHERE authority_id=?")) {
                s.setString(1, domain.authorityId());
                try (var r = s.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getLong(1)).isEqualTo(amount);
                    assertThat(r.getLong(2)).isEqualTo(version);
                }
            }
        }
    }

    private record Grant(ActorRef actor, Action action, Long limit) {}

    private static final class CommitModes {
        final String inherited;
        final AtomicInteger commits = new AtomicInteger();
        String atMutation, atCommit, atRelease;
        boolean failConfiguration, releasedAutoCommit;
        int releasedIsolation;

        CommitModes(String inherited) {
            if (!List.of("off", "remote_apply").contains(inherited)) throw new IllegalArgumentException();
            this.inherited = inherited;
        }

        DataSource wrap(DataSource original) {
            return proxyDataSource(original, c -> {
                try (var s = c.createStatement()) {
                    s.execute("SET SESSION synchronous_commit = " + inherited);
                }
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                    String name = method.getName();
                    String sql = name.equals("prepareStatement") ? (String) args[0] : "";
                    if (failConfiguration && sql.contains("synchronous_commit")) {
                        throw new SQLException("injected durability configuration failure");
                    }
                    if (name.equals("commit")) {
                        atCommit = setting(c);
                        commits.incrementAndGet();
                    } else if (name.equals("close")) {
                        atRelease = setting(c);
                        releasedAutoCommit = c.getAutoCommit();
                        releasedIsolation = c.getTransactionIsolation();
                    }
                    Object value = invoke(c, method, args);
                    if (sql.startsWith("UPDATE cfa_refund.orders SET refundable_minor")) {
                        PreparedStatement statement = (PreparedStatement) value;
                        return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class},
                                (p, action, arguments) -> {
                            if (action.getName().equals("executeUpdate")) atMutation = setting(c);
                            return invoke(statement, action, arguments);
                        });
                    }
                    return value;
                });
            });
        }

        private static String setting(Connection c) throws SQLException {
            try (var s = c.createStatement(); var rows = s.executeQuery("SHOW synchronous_commit")) {
                if (!rows.next()) throw new SQLException("Missing synchronous_commit");
                return rows.getString(1);
            }
        }
    }

    /**
     * Injects transport/cleanup faults while retaining a real PostgreSQL transaction.
     */
    private static final class ConnectionFaults {
        final AtomicBoolean loseCommitAck = new AtomicBoolean();
        final AtomicInteger commits = new AtomicInteger(), rollbacks = new AtomicInteger(), aborts = new AtomicInteger(), restores =
                new AtomicInteger(), closes = new AtomicInteger();
        boolean failRestore, failClose, failAfterRefundInsert;

        DataSource wrap(DataSource original) {
            return proxyDataSource(original, nativeConnection -> (Connection) Proxy.newProxyInstance(Connection.class
                .getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                String name = method.getName();
                if (name.equals("setAutoCommit") && Boolean.TRUE.equals(args[0])) {
                    restores.incrementAndGet();
                    if (failRestore) {
                        throw new SQLException("injected restoration failure");
                    }
                }
                if (name.equals("abort")) {
                    aborts.incrementAndGet();
                }
                if (name.equals("rollback")) {
                    rollbacks.incrementAndGet();
                }
                if (name.equals("close")) {
                    closes.incrementAndGet();
                }
                Object value = invoke(nativeConnection, method, args);
                if (name.equals("commit")) {
                    commits.incrementAndGet();
                    if (loseCommitAck.compareAndSet(true, false)) {
                        throw new SQLException("injected commit ACK loss after actual commit");
                    }
                }
                if (name.equals("close") && failClose) {
                    throw new SQLException("injected close failure");
                }
                if (name.equals("prepareStatement") && failAfterRefundInsert
                        && ((String) args[0]).startsWith("INSERT INTO cfa_refund.refund(")) {
                    PreparedStatement nativeStatement = (PreparedStatement) value;
                    return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                              p,
                                                                                                                                              action,
                                                                                                                                              arguments
                                                                                                                                      ) -> {
                        Object answer = invoke(nativeStatement, action, arguments);
                        if (action.getName().equals("executeUpdate")) {
                            throw new SQLException("injected after mutation and refund insert");
                        }
                        return answer;
                    });
                }
                return value;
            }));
        }
    }

    /**
     * Pauses only after the chosen native guard lock is acquired; contenders are checked through pg_blocking_pids.
     */
    private static final class GuardGate {
        final String lock;
        final boolean pause;
        final CountDownLatch requested = new CountDownLatch(1), acquired = new CountDownLatch(1), release =
                new CountDownLatch(1);
        final AtomicInteger backendPid = new AtomicInteger();

        GuardGate(String lock, boolean pause) {
            this.lock = lock;
            this.pause = pause;
        }

        DataSource wrap(DataSource original) {
            return proxyDataSource(original, c -> {
                try (var s = c.createStatement();
                        var r = s.executeQuery("SELECT pg_backend_pid()")) {
                    r.next();
                    backendPid.set(r.getInt(1));
                }
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                         proxy,
                                                                                                                                         method,
                                                                                                                                         args
                                                                                                                                 ) -> {
                    Object value = invoke(c, method, args);
                    if (method.getName().equals("prepareStatement")
                            && ((String) args[0])
                                .startsWith("SELECT security_revision FROM cfa_refund.security_guard")
                            && ((String) args[0]).endsWith(lock)) {
                        PreparedStatement statement = (PreparedStatement) value;
                        return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                                  p,
                                                                                                                                                  action,
                                                                                                                                                  arguments
                                                                                                                                          ) -> {
                            if (action.getName().equals("executeQuery")) {
                                requested.countDown();
                                Object answer = invoke(statement, action, arguments);
                                acquired.countDown();
                                if (pause) {
                                    await(release);
                                }
                                return answer;
                            }
                            return invoke(statement, action, arguments);
                        });
                    }
                    return value;
                });
            });
        }
    }

    @FunctionalInterface
    private interface WrapConnection {
        Connection wrap(Connection connection) throws Exception;
    }

    private static DataSource proxyDataSource(DataSource original, WrapConnection wrapper) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                 proxy,
                                                                                                                                 method,
                                                                                                                                 args
                                                                                                                         ) -> {
            Object result = invoke(original, method, args);
            if (!method.getName().equals("getConnection")) {
                return result;
            }
            Connection connection = (Connection) result;
            try {
                return wrapper.wrap(connection);
            } catch (Exception | Error failure) {
                try {
                    connection.close();
                } catch (Exception | Error cleanup) {
                    if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
                throw failure;
            }
        });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(10, TimeUnit.SECONDS)).as("deterministic transaction schedule latch").isTrue();
    }

    private static void awaitDatabaseBlocked(int pid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (var c = database.getConnection();
                var s = c.prepareStatement("SELECT cardinality(pg_blocking_pids(?))")) {
            s.setInt(1, pid);
            while (System.nanoTime() < deadline) {
                try (var r = s.executeQuery()) {
                    r.next();
                    if (r.getInt(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(10);
            }
        }
        throw new AssertionError("PostgreSQL did not observe the scheduled guard lock contender");
    }

    private static <T> T confirmed(Result<T> result) {
        assertThat(result.status()).as(result.reason()).isEqualTo(Status.CONFIRMED);
        return result.value().orElseThrow();
    }

    private static String digest(char hex) {
        return "sha256:" + String.valueOf(hex).repeat(64);
    }

    private static void bind(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            statement.setObject(i + 1, values[i]);
        }
    }
}
