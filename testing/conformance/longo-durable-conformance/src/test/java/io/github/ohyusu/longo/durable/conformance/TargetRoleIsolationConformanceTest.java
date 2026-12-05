package io.github.ohyusu.longo.durable.conformance;

import java.lang.reflect.Method;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.business.PostgresRefundDeployment;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * SQL-login confinement only. The complete target Java broker and its material key remain trusted.
 */
@Execution(ExecutionMode.SAME_THREAD)
@EnabledIfEnvironmentVariable(named = "LONGO_TARGET_ROLE_TEST_URL", matches = ".+")
class TargetRoleIsolationConformanceTest {
    private static final ScopeContext TARGET = new ScopeContext("role-target", "role-tenant", "role-app");
    private static final String ACCOUNT = "account";
    private static final ActorRef A = new ActorRef("role-iam", "submitter", ActorRef.Kind.HUMAN);
    private static final ActorRef H = new ActorRef("role-iam", "executor", ActorRef.Kind.SERVICE);
    private static final ActorRef ADMIN = new ActorRef("role-iam", "administrator", ActorRef.Kind.SERVICE);
    private static final List<String> TABLES = List.of("security_guard", "permission_grant", "refund_request",
            "approval_registry", "orders", "refund_receipt", "refund");
    private static ManagedV2Databases db;
    private static Connection sourceExisting, workloadExisting;

    @BeforeAll
    static void setup() throws Exception {
        db = ManagedV2Databases.open("LONGO_TARGET_ROLE_TEST_URL");
        // Actual ordinary logins opened before CONNECT revocation prove existing sessions are still confined.
        sourceExisting = db.targetAsSource().getConnection();
        workloadExisting = db.targetAsWorkload().getConnection();
        db.installTarget();
        try (var c = db.targetAdmin().getConnection();
                var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO cfa_refund.security_guard VALUES('role-target','role-tenant','role-app',0)");
            s.executeUpdate(
                    "INSERT INTO cfa_refund.orders VALUES('role-target','role-tenant','role-app','account','order','CNY',500,7)");
            for (var grant :
                    List.of(new Grant(A, "REFUND_REQUEST", 1000L), new Grant(H, "TARGET_EXECUTE", null),
                            new Grant(H, "TARGET_RECONCILE", null), new Grant(H, "TARGET_REGISTER_APPROVAL", null),
                            new Grant(H, "REFUND_DISCLOSE", null), new Grant(ADMIN, "TARGET_ADMIN", null))) {
                try (var insert =
                        c.prepareStatement("INSERT INTO cfa_refund.permission_grant VALUES(?,?,?,?,?,?,?,?,?,?,true)")) {
                    bind(insert, TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), grant.actor.issuerId(),
                            grant.actor.subjectId(), grant.actor.kind().name(), grant.action, ACCOUNT, "CNY",
                            grant.limit);
                    insert.executeUpdate();
                }
            }
        }
    }

    @AfterAll
    static void close() throws Exception {
        try {
            if (sourceExisting != null) {
                sourceExisting.close();
            }
        } finally {
            if (workloadExisting != null) {
                workloadExisting.close();
            }
        }
    }

    @Test
    void distinctScramLoginsHaveNoOwnershipMembershipOrNewTargetConnection() throws Exception {
        identity(sourceExisting, ManagedV2Databases.required("LONGO_MANAGED_V2_SOURCE_USER"));
        identity(workloadExisting, ManagedV2Databases.required("LONGO_MANAGED_V2_WORKLOAD_USER"));
        try (var c = db.targetBroker().getConnection()) {
            identity(c, ManagedV2Databases.required("LONGO_MANAGED_V2_TARGET_USER"));
        }
        assertDeniedConnection(db.targetAsSource(), "42501");
        assertDeniedConnection(db.targetAsWorkload(), "42501");
        for (String privileged :
                List.of(ManagedV2Databases.required("LONGO_MANAGED_V2_TARGET_USER"),
                        ManagedV2Databases.required("LONGO_MANAGED_V2_ADMIN_USER"))) {
            assertDeniedConnection(ManagedV2Databases.connection(db.targetUrl(), privileged,
                            ManagedV2Databases.required("LONGO_MANAGED_V2_WORKLOAD_PASSWORD")), "28P01");
        }
        assertDeniedConnection(ManagedV2Databases.connection(db.targetUrl(),
                        ManagedV2Databases.required("LONGO_MANAGED_V2_OWNER_ROLE"),
                        ManagedV2Databases.required("LONGO_MANAGED_V2_WORKLOAD_PASSWORD")), "28000", "28P01");
        for (Connection c : List.of(sourceExisting, workloadExisting)) {
            for (String role :
                    List.of(ManagedV2Databases.required("LONGO_MANAGED_V2_OWNER_ROLE"),
                            ManagedV2Databases.required("LONGO_MANAGED_V2_TARGET_USER"),
                            ManagedV2Databases.required("LONGO_MANAGED_V2_ADMIN_USER"))) {
                try (var q =
                        c.prepareStatement(
                                "SELECT pg_has_role(session_user,?,'SET'),pg_has_role(session_user,?,'USAGE')")) {
                    bind(q, role, role);
                    try (var r = q.executeQuery()) {
                        assertThat(r.next()).isTrue();
                        assertThat(r.getBoolean(1)).isFalse();
                        assertThat(r.getBoolean(2)).isFalse();
                    }
                }
                denied(c, "SET ROLE " + identifier(role));
                denied(c, "SET SESSION AUTHORIZATION " + identifier(role));
            }
        }
        try (var c = db.targetAdmin().getConnection();
                var q = c.prepareStatement("SELECT rolcanlogin FROM pg_roles WHERE rolname=?")) {
            q.setString(1, ManagedV2Databases.required("LONGO_MANAGED_V2_OWNER_ROLE"));
            try (var r = q.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getBoolean(1)).isFalse();
            }
        }
        try (var c = db.targetAdmin().getConnection();
                var q = c.prepareStatement(
                        "SELECT count(*) FROM pg_class t JOIN pg_namespace n ON n.oid=t.relnamespace "
                        + "WHERE n.nspname='cfa_refund' AND t.relowner<>?::regrole")) {
            q.setString(1, ManagedV2Databases.required("LONGO_MANAGED_V2_OWNER_ROLE"));
            try (var r = q.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isZero();
            }
        }
    }

    @Test
    void survivingOrdinarySessionsCannotReadForgeMutateOrReplaceTargetObjects() throws Exception {
        Map<String, String> original = fingerprint();
        String digest = "sha256:" + "a".repeat(64);
        String fakeReceipt = "INSERT INTO cfa_refund.refund_receipt(authority_id,tenant_id,application_id,operation_namespace,business_key,"
                + "account_id,resource_id,resource_namespace,intent_ref,state,prepared_ref,approval_ref,dispatch_ref,dispatch_bytes,"
                + "result_ref,result_bytes,receipt_ref,receipt_bytes) VALUES('role-target','role-tenant','role-app','refund','forged',"
                + "'account','order','orders','" + digest + "','COMMITTED','" + digest + "','" + digest + "','" + digest
                + "',decode(repeat('ab',32),'hex'),'" + digest + "',decode(repeat('ab',32),'hex'),'" + digest
                + "',decode(repeat('ab',32),'hex'))";
        for (Connection c : List.of(sourceExisting, workloadExisting)) {
            for (String table : TABLES) {
                denied(c, "SELECT * FROM cfa_refund." + table);
                denied(c, "DELETE FROM cfa_refund." + table);
                denied(c, "TRUNCATE cfa_refund." + table);
                denied(c, "ALTER TABLE cfa_refund." + table + " DISABLE TRIGGER ALL");
            }
            for (String sql :
                    List.of("UPDATE cfa_refund.orders SET refundable_minor=499,version=8 WHERE order_id='order'",
                            "UPDATE cfa_refund.security_guard SET security_revision=999",
                            "UPDATE cfa_refund.permission_grant SET enabled=true,amount_limit=999999",
                            "UPDATE cfa_refund.approval_registry SET revoked_at=NULL",
                            "INSERT INTO cfa_refund.refund_request VALUES('role-target','role-tenant','role-app',"
                            + "'refund','forged','role-iam','submitter','HUMAN','account','order',100,'CNY',7)",
                            "INSERT INTO cfa_refund.approval_registry(authority_id,tenant_id,application_id,approval_ref,prepared_ref,approver_issuer,approver_subject,approver_kind,wait_observed_at,expires_at,source_authority_id,source_scope,source_command_id,approval_bytes) "
                            + "VALUES('role-target','role-tenant','role-app','" + digest + "','" + digest
                            + "','role-iam','forged','HUMAN',clock_timestamp(),clock_timestamp()+interval '1 hour','role-cfa','forged-scope','forged-command',decode(repeat('ab',32),'hex'))",
                            fakeReceipt, "CREATE TABLE cfa_refund.injected(id integer)",
                            "CREATE TABLE public.injected(id integer)", "CREATE SCHEMA injected",
                            "CREATE OR REPLACE FUNCTION cfa_refund.reject_changes() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END'",
                            "DROP FUNCTION cfa_refund.reject_changes() CASCADE",
                            "SELECT cfa_refund.require_committed_receipt()")) {
                denied(c, sql);
            }
            // Caller-controlled names/actors do not grant any SQL authority.
            try (var s = c.createStatement()) {
                s.execute("SET search_path=pg_temp,public,cfa_refund,pg_catalog");
                s.execute("SET cfa.actor='administrator'");
            }
            denied(c, "SELECT * FROM cfa_refund.orders");
            denied(c, fakeReceipt);
            try (var s = c.createStatement()) {
                s.execute("RESET search_path");
                s.execute("RESET cfa.actor");
            }
        }
        assertThat(fingerprint()).isEqualTo(original);
        try (var c = db.targetBroker().getConnection()) {
            denied(c, "CREATE TABLE cfa_refund.broker_ddl(id integer)");
            denied(c, "ALTER TABLE cfa_refund.orders DISABLE TRIGGER ALL");
            denied(c, "SET ROLE " + identifier(ManagedV2Databases.required("LONGO_MANAGED_V2_OWNER_ROLE")));
        }
        assertThat(fingerprint()).isEqualTo(original);
    }

    @Test
    void trustedBrokerStillUsesRealGuardOrderingAndCurrentPermissions() throws Exception {
        var target = authority(db.targetBroker());
        target.verifyManagedDeployment(db.source());
        var resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), ACCOUNT,
                "orders", "order");
        var params = new RefundParameters("order", 100, 7);
        for (TargetResource other :
                List.of(TargetResource.order("other", TARGET.tenantId(), TARGET.applicationId(), ACCOUNT, "orders",
                                "order"),
                        TargetResource.order(TARGET.authorityId(), "other", TARGET.applicationId(), ACCOUNT, "orders",
                                "order"),
                        TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), "other", ACCOUNT, "orders", "order"),
                        TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "other",
                                "orders", "order"),
                        TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), ACCOUNT,
                                "other", "order"))) {
            assertThatThrownBy(() -> target.authorizeReadDisclosure(other, H)).isInstanceOf(
                    IllegalArgumentException.class);
        }
        var workers = Executors.newFixedThreadPool(2);
        try (var exclusive = db.targetBroker().getConnection()) {
            exclusive.setAutoCommit(false);
            try (var s = exclusive.createStatement()) {
                s.executeQuery("SELECT security_revision FROM cfa_refund.security_guard FOR UPDATE").close();
                s.executeUpdate("UPDATE cfa_refund.permission_grant SET enabled=false WHERE action='REFUND_REQUEST'");
                s.executeUpdate("UPDATE cfa_refund.security_guard SET security_revision=security_revision+1");
            }
            var tracked = new TrackedConnections();
            var attempt = workers.submit(() -> authority(tracked.wrap(db.targetBroker()))
                .createRefundRequest(A, key("revocation-won"), resource, params));
            await(tracked.borrowed);
            awaitBlocked(tracked.pid.get());
            exclusive.commit();
            assertThat(attempt.get(10, TimeUnit.SECONDS).status()).isEqualTo(PostgresRefundAuthority.Status.DENIED);
            assertThat(scalar("SELECT count(*) FROM cfa_refund.refund_request WHERE request_id='revocation-won'")).isZero();
            assertThat(target
                .setPermission(ADMIN, A, PostgresRefundAuthority.Action.REFUND_REQUEST, 1000L, true, 1)
                .value())
                .contains(2L);
            var gate = new SharedGuardGate();
            var request = workers.submit(() -> authority(gate.wrap(db.targetBroker()))
                .createRefundRequest(A, key("dispatch-won"), resource, params));
            await(gate.acquired);
            var adminTracked = new TrackedConnections();
            var revoke = workers.submit(() -> authority(adminTracked.wrap(db.targetBroker()))
                .setPermission(ADMIN, A, PostgresRefundAuthority.Action.REFUND_REQUEST, 1000L, false, 2));
            try {
                await(adminTracked.borrowed);
                awaitBlocked(adminTracked.pid.get());
            } finally {
                gate.release.countDown();
            }
            assertThat(request.get(10, TimeUnit.SECONDS).status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
            assertThat(revoke.get(10, TimeUnit.SECONDS).value()).contains(3L);
            assertThat(target.createRefundRequest(A, key("after-revocation"), resource, params).status())
                .isEqualTo(PostgresRefundAuthority.Status.DENIED);
            assertThat(scalar("SELECT count(*) FROM cfa_refund.refund_request WHERE request_id='dispatch-won'")).isOne();
            assertThat(scalar("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(500);
            assertThat(scalar("SELECT count(*) FROM cfa_refund.refund")).isZero();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void managedPreflightRejectsActualIdentityAndCommittedPrivilegeDrift() throws Exception {
        var target = authority(db.targetBroker());
        target.verifyManagedDeployment(db.source());
        Map<String, String> installedFacts = fingerprint();
        PostgresRefundDeployment.install(db.targetAdmin(), db.binding());
        target.verifyManagedDeployment(db.source());
        assertThat(fingerprint()).isEqualTo(installedFacts);
        rejectedPreflight(authority(db.targetAdmin()), db.source(), "TARGET_CONNECTION_IDENTITY");
        rejectedPreflight(target, db.targetBroker(), "SOURCE_IDENTITY");
        var key = new MaterialEnvelope.KeyMaterial("role-fixture-key", "v1", new SecretKeySpec(new byte[32], "AES"));
        var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("role-target-material", TARGET),
                key, MaterialEnvelope.KeyRing.of(key));
        var unqualified = new PostgresRefundAuthority(db.targetBroker(), TARGET, ACCOUNT, "role-cfa",
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), protection, 10);
        assertThatThrownBy(() -> unqualified.verifyManagedDeployment(db.source()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Managed refund requires an explicit target SQL deployment");
        String broker = identifier(db.binding().roles().broker()), workload =
                identifier(db.binding().roles().workload());
        String owner = identifier(db.binding().roles().owner()), database = identifier(db.binding().database());
        for (var drift :
                List.of(new DeploymentDrift("PUBLIC CONNECT", "GRANT CONNECT ON DATABASE " + database + " TO PUBLIC",
                                "REVOKE CONNECT ON DATABASE " + database + " FROM PUBLIC", "TARGET_DATABASE_DISCLOSURE"),
                        new DeploymentDrift("workload column",
                                "GRANT SELECT(currency) ON cfa_refund.orders TO " + workload,
                                "REVOKE SELECT(currency) ON cfa_refund.orders FROM " + workload, "COLUMN_GRANTEE"),
                        new DeploymentDrift("workload table", "GRANT SELECT ON cfa_refund.orders TO " + workload,
                                "REVOKE SELECT ON cfa_refund.orders FROM " + workload, "OBJECT_GRANTEE"),
                        new DeploymentDrift("broker extra table right", "GRANT DELETE ON cfa_refund.orders TO " + broker,
                                "REVOKE DELETE ON cfa_refund.orders FROM " + broker, "OBJECT_PRIVILEGES"),
                        new DeploymentDrift("broker extra column right",
                                "GRANT UPDATE(currency) ON cfa_refund.orders TO " + broker,
                                "REVOKE UPDATE(currency) ON cfa_refund.orders FROM " + broker, "COLUMN_PRIVILEGES"),
                        new DeploymentDrift("owner membership", "GRANT " + owner + " TO " + broker,
                                "REVOKE " + owner + " FROM " + broker, "ROLE_PRIVILEGES"),
                        new DeploymentDrift("non-system SECURITY DEFINER",
                                "CREATE FUNCTION public.cfa_role_preflight_probe() RETURNS integer LANGUAGE sql SECURITY DEFINER AS 'SELECT 1'",
                                "DROP FUNCTION IF EXISTS public.cfa_role_preflight_probe()",
                                "UNEXPECTED_SECURITY_DEFINER"),
                        new DeploymentDrift("broker trigger parameter",
                                "GRANT SET ON PARAMETER session_replication_role TO " + broker,
                                "REVOKE SET ON PARAMETER session_replication_role FROM " + broker, "ROLE_PRIVILEGES"),
                        new DeploymentDrift("NOLOGIN owner trigger parameter",
                                "GRANT SET ON PARAMETER session_replication_role TO " + owner,
                                "REVOKE SET ON PARAMETER session_replication_role FROM " + owner, "ROLE_PRIVILEGES"),
                        new DeploymentDrift("NOLOGIN owner ALTER SYSTEM",
                                "GRANT ALTER SYSTEM ON PARAMETER session_replication_role TO " + owner,
                                "REVOKE ALTER SYSTEM ON PARAMETER session_replication_role FROM " + owner,
                                "ROLE_PRIVILEGES"),
                        new DeploymentDrift("broker ALTER SYSTEM",
                                "GRANT ALTER SYSTEM ON PARAMETER session_replication_role TO " + broker,
                                "REVOKE ALTER SYSTEM ON PARAMETER session_replication_role FROM " + broker,
                                "ROLE_PRIVILEGES"),
                        new DeploymentDrift("PUBLIC trigger parameter",
                                "GRANT SET ON PARAMETER session_replication_role TO PUBLIC",
                                "REVOKE SET ON PARAMETER session_replication_role FROM PUBLIC", "ROLE_PRIVILEGES"))) {
            try {
                committed(db.targetAdmin(), drift.grant());
                rejectedPreflight(target, db.source(), drift.reason());
            } finally {
                committed(db.targetAdmin(), drift.restore());
                // Restoration is observed through fresh real source and broker LOGIN connections.
                target.verifyManagedDeployment(db.source());
            }
        }
        String unrelated = identifier("cfa_unrelated_role_probe");
        assertThat(scalar("SELECT count(*) FROM pg_catalog.pg_roles WHERE rolname='cfa_unrelated_role_probe'")).isZero();
        try {
            committed(db.targetAdmin(),
                    "CREATE ROLE " + unrelated + " LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS",
                    "GRANT CONNECT ON DATABASE " + database + " TO " + unrelated);
            try (var c = db.targetAdmin().getConnection();
                    var query = c.prepareStatement(
                            "SELECT r.rolcanlogin,pg_catalog.has_database_privilege(r.oid,?,'CONNECT'),"
                            + "EXISTS(SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid) "
                            + "FROM pg_catalog.pg_roles r WHERE r.rolname='cfa_unrelated_role_probe'")) {
                query.setString(1, db.binding().database());
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getBoolean(1)).isTrue();
                    assertThat(rows.getBoolean(2)).isTrue();
                    assertThat(rows.getBoolean(3)).isFalse();
                }
            }
            rejectedPreflight(target, db.source(), "TARGET_DATABASE_DISCLOSURE");
        } finally {
            committed(db.targetAdmin(), "REVOKE CONNECT ON DATABASE " + database + " FROM " + unrelated,
                    "DROP ROLE " + unrelated);
            target.verifyManagedDeployment(db.source());
        }
        var resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), ACCOUNT,
                "orders", "order");
        assertThat(target.authorizeReadDisclosure(resource, H).status()).isEqualTo(
                PostgresRefundAuthority.Status.CONFIRMED);
        try {
            committed(db.targetAdmin(), "ALTER ROLE " + broker + " SET session_replication_role=replica");
            try (var c = db.targetBroker().getConnection();
                    var s = c.createStatement();
                    var r = s.executeQuery("SELECT pg_catalog.current_setting('session_replication_role')")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getString(1)).isEqualTo("replica");
            }
            rejectedPreflight(target, db.source(), "TARGET_TRIGGER_MODE");
            assertThat(target.authorizeReadDisclosure(resource, H).status()).isEqualTo(
                    PostgresRefundAuthority.Status.UNKNOWN);
        } finally {
            committed(db.targetAdmin(), "ALTER ROLE " + broker + " RESET session_replication_role");
            target.verifyManagedDeployment(db.source());
            assertThat(target.authorizeReadDisclosure(resource, H).status()).isEqualTo(
                    PostgresRefundAuthority.Status.CONFIRMED);
        }
        // A caller-writable source schema can shadow an unqualified builtin, but not actual DB identity.
        var disguised = ManagedV2Databases.connection(ManagedV2Databases.required("LONGO_TARGET_ROLE_TEST_URL"),
                ManagedV2Databases.required("LONGO_MANAGED_V2_TARGET_USER"),
                ManagedV2Databases.required("LONGO_MANAGED_V2_TARGET_PASSWORD"));
        disguised.setOptions("-csearch_path=public,pg_catalog");
        String targetName = db.binding().database().replace("'", "''");
        try {
            committed(db.source(),
                    "CREATE FUNCTION public.current_database() RETURNS pg_catalog.name LANGUAGE sql AS 'SELECT ''"
                    + targetName + "''::pg_catalog.name'");
            try (var c = disguised.getConnection();
                    var s = c.createStatement();
                    var r = s.executeQuery("SELECT current_database(),pg_catalog.current_database(),session_user")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getString(1)).isEqualTo(db.binding().database());
                assertThat(r.getString(2)).isNotEqualTo(db.binding().database());
                assertThat(r.getString(3)).isEqualTo(db.binding().roles().broker());
            }
            rejectedPreflight(authority(disguised), db.source(), "TARGET_CONNECTION_IDENTITY");
            assertThat(authority(disguised).authorizeReadDisclosure(resource, H).status())
                .isEqualTo(PostgresRefundAuthority.Status.UNKNOWN);
        } finally {
            committed(db.source(), "DROP FUNCTION IF EXISTS public.current_database()");
            target.verifyManagedDeployment(db.source());
        }
    }

    @Test
    void unregisteredLoginAndInheritedObjectOwnerCannotPassManagedPreflight() throws Exception {
        var target = authority(db.targetBroker());
        String outsider = "cfa_unlisted_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String password = UUID.randomUUID().toString().replace("-", "");
        String owner = identifier(db.binding().roles().owner());
        String database = identifier(db.binding().database());
        String role = identifier(outsider);
        committed(db.targetAdmin(),
                "CREATE ROLE " + role
                + " LOGIN INHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD '" + password
                + "'");
        try {
            // A brand-new principal with only CONNECT cannot read the target objects,
            // but still violates the fixed database-entrypoint allowlist.
            committed(db.targetAdmin(), "GRANT CONNECT ON DATABASE " + database + " TO " + role);
            try (var c = ManagedV2Databases.connection(db.targetUrl(), outsider, password).getConnection()) {
                try (var s = c.createStatement();
                        var r = s.executeQuery("SELECT session_user")) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getString(1)).isEqualTo(outsider);
                }
            }
            rejectedPreflight(target, db.source(), "TARGET_DATABASE_DISCLOSURE");
            // Membership gives an unlisted login effective owner rights, without
            // changing any direct table ACL. The original owner role must reject it.
            committed(db.targetAdmin(), "GRANT " + owner + " TO " + role);
            try (var c = ManagedV2Databases.connection(db.targetUrl(), outsider, password).getConnection();
                    var s = c.createStatement();
                    var r = s.executeQuery("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(500);
                assertThat(r.next()).isFalse();
            }
            rejectedPreflight(target, db.source(), "ROLE_PRIVILEGES");
        } finally {
            committed(db.targetAdmin(), "REVOKE " + owner + " FROM " + role);
            committed(db.targetAdmin(), "REVOKE CONNECT ON DATABASE " + database + " FROM " + role);
            committed(db.targetAdmin(), "DROP ROLE " + role);
            target.verifyManagedDeployment(db.source());
        }
    }

    private record DeploymentDrift(String name, String grant, String restore, String reason) {}

    private static void rejectedPreflight(PostgresRefundAuthority target, DataSource source, String reason) {
        assertThatThrownBy(() -> target.verifyManagedDeployment(source))
            .as(reason)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Refund database deployment rejected: " + reason)
            .hasNoCause();
    }

    private static void committed(DataSource administrator, String... statements) throws SQLException {
        try (var c = administrator.getConnection()) {
            c.setAutoCommit(false);
            try (var s = c.createStatement()) {
                s.setQueryTimeout(5);
                for (String sql : statements) {
                    s.execute(sql);
                }
                c.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    private static PostgresRefundAuthority authority(DataSource source) {
        var key = new MaterialEnvelope.KeyMaterial("role-fixture-key", "v1", new SecretKeySpec(new byte[32], "AES"));
        var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("role-target-material", TARGET),
                key, MaterialEnvelope.KeyRing.of(key));
        return new PostgresRefundAuthority(source, TARGET, ACCOUNT, "role-cfa",
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), protection, 10, db.binding());
    }

    private static BusinessKey key(String id) {
        return new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund", id);
    }

    private static void identity(Connection c, String expected) throws SQLException {
        try (var s = c.createStatement();
                var r = s.executeQuery(
                        "SELECT session_user,current_user,rolsuper,rolcreaterole,rolcreatedb,rolreplication,"
                        + "rolbypassrls FROM pg_roles WHERE rolname=session_user")) {
            assertThat(r.next()).isTrue();
            assertThat(r.getString(1)).isEqualTo(expected);
            assertThat(r.getString(2)).isEqualTo(expected);
            for (int i = 3; i <= 7; i++) {
                assertThat(r.getBoolean(i)).isFalse();
            }
        }
    }

    private static void assertDeniedConnection(DataSource source, String... states) {
        assertThatThrownBy(() -> {
            try (var ignored = source.getConnection()) {
                throw new AssertionError("Unexpected authenticated target connection");
            }
        })
            .isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getSQLState()).isIn(states));
    }

    private static void denied(Connection c, String sql) throws SQLException {
        c.setAutoCommit(false);
        try (var s = c.createStatement()) {
            s.setQueryTimeout(5);
            assertThatThrownBy(() -> s.execute(sql))
                .as(sql)
                .isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
    }

    private static Map<String, String> fingerprint() throws SQLException {
        Map<String, String> result = new TreeMap<>();
        try (var c = db.targetAdmin().getConnection();
                var s = c.createStatement()) {
            for (String table : TABLES) {
                try (var r = s.executeQuery(
                        "SELECT COALESCE(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]')::text FROM cfa_refund." + table + " t")) {
                    assertThat(r.next()).isTrue();
                    result.put(table, EvidenceDigests.sha256(r.getString(1).getBytes(StandardCharsets.UTF_8)));
                }
            }
        }
        return Map.copyOf(result);
    }

    private static long scalar(String sql) throws SQLException {
        try (var c = db.targetAdmin().getConnection();
                var s = c.createStatement();
                var r = s.executeQuery(sql)) {
            assertThat(r.next()).isTrue();
            return r.getLong(1);
        }
    }

    private static String identifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static void bind(PreparedStatement s, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            s.setObject(i + 1, args[i]);
        }
    }

    private record Grant(ActorRef actor, String action, Long limit) {}

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private static void awaitBlocked(int pid) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        try (var c = db.targetAdmin().getConnection();
                var s = c.prepareStatement("SELECT cardinality(pg_blocking_pids(?))")) {
            s.setInt(1, pid);
            while (System.nanoTime() < until) {
                try (var r = s.executeQuery()) {
                    r.next();
                    if (r.getInt(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(10);
            }
        }
        throw new AssertionError("Expected real PostgreSQL guard contention");
    }

    private static class TrackedConnections {
        final AtomicInteger pid = new AtomicInteger();
        final CountDownLatch borrowed = new CountDownLatch(1);

        Connection wrapConnection(Connection c) throws Exception {
            return c;
        }

        DataSource wrap(DataSource source) {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                Object value = invoke(source, method, args);
                if (!method.getName().equals("getConnection")) {
                    return value;
                }
                Connection c = (Connection) value;
                try {
                    try (var s = c.createStatement();
                            var r = s.executeQuery("SELECT pg_backend_pid()")) {
                        r.next();
                        pid.set(r.getInt(1));
                    }
                    borrowed.countDown();
                    return wrapConnection(c);
                } catch (Exception | Error failure) {
                    try {
                        c.close();
                    } catch (Exception | Error cleanup) {
                        if (cleanup != failure) {
                            failure.addSuppressed(cleanup);
                        }
                    }
                    throw failure;
                }
            });
        }
    }

    private static final class SharedGuardGate extends TrackedConnections {
        final CountDownLatch acquired = new CountDownLatch(1), release = new CountDownLatch(1);

        @Override
        Connection wrapConnection(Connection c) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                Object value = invoke(c, method, args);
                if (method.getName().equals("prepareStatement")
                        && ((String) args[0]).startsWith("SELECT security_revision FROM cfa_refund.security_guard")
                        && ((String) args[0]).endsWith("FOR SHARE")) {
                    PreparedStatement nativeStatement = (PreparedStatement) value;
                    return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                              p,
                                                                                                                                              action,
                                                                                                                                              arguments
                                                                                                                                      ) -> {
                        Object answer = invoke(nativeStatement, action, arguments);
                        if (action.getName().equals("executeQuery")) {
                            acquired.countDown();
                            await(release);
                        }
                        return answer;
                    });
                }
                return value;
            });
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
