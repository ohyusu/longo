package io.github.ohyusu.longo.durable.conformance;

import java.sql.SQLException;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.material.MaterialEnvelope;
import io.github.ohyusu.longo.durable.material.MaterialProtection;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Actual PostgreSQL encrypted-CAS checks. These do not qualify Managed approval or target writes.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MATERIAL_STORAGE_TEST_URL", matches = ".+")
class AuthenticatedMaterialStorageConformanceTest {
    private static DataSource database;

    @BeforeAll
    static void schema() {
        database = DurablePostgresFixture.fromEnvironment("LONGO_MATERIAL_STORAGE_TEST_URL");
        DurablePostgresFixture.migrate(database);
    }

    @Test
    void runtimeDocumentsRemainReadableWithoutStoringTheOriginalPrivateText() throws Exception {
        var p = protection(namespace(), 1);
        var store = store(p);
        String privateText = "private-original-invocation-" + UUID.randomUUID();
        String root = new EvidenceDocuments(store).save(privateText);
        assertThat(new EvidenceDocuments(store).read(root, String.class)).isEqualTo(privateText);
        try (var c = database.getConnection();
                var q =
                c.prepareStatement(
                        "SELECT storage_format,plaintext_schema,content FROM cfa_durable_content WHERE tenant=?")) {
            q.setString(1, p.identity().storageNamespaceRef());
            try (var rows = q.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    count++;
                    assertThat(rows.getString(1)).isEqualTo("AEAD_V1");
                    assertThat(rows.getString(2)).isEqualTo(PostgresMaterialStorage.RUNTIME_SCHEMA);
                    assertThat(new String(rows.getBytes(3), StandardCharsets.ISO_8859_1)).doesNotContain(privateText);
                }
                assertThat(count).isPositive();
            }
        }
        var plaintext = new PostgresDurableEvidenceStore(database, p.identity().storageNamespaceRef(), 5);
        assertThatThrownBy(() -> plaintext.get(root))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("requires configured protection");
    }

    @Test
    void eightConcurrentReplaysRetainOneOriginalEnvelopeAndOnePlaintextIdentity() throws Exception {
        var p = protection(namespace(), 2);
        byte[] plain = "same original private bytes".getBytes(StandardCharsets.UTF_8);
        String digest = EvidenceDigests.sha256(plain);
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(8);
        try {
            var futures = IntStream
                .range(0, 8)
                .mapToObj(i -> workers.submit(() -> {
                    start.await();
                    store(p).put(digest, plain);
                    return store(p).get(digest);
                }))
                .toList();
            start.countDown();
            for (var f : futures) {
                assertThat(f.get(10, TimeUnit.SECONDS)).containsExactly(plain);
            }
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
        byte[] original = envelope(p, digest);
        store(p).put(digest, plain);
        assertThat(envelope(p, digest)).containsExactly(original).isNotEqualTo(plain);
        assertThat(count(p.identity().storageNamespaceRef())).isOne();
    }

    @Test
    void namespaceCannotMixFormatsEvenForDifferentDigestsOrByDirectSql() throws Exception {
        String rawNamespace = namespace();
        var raw = new PostgresDurableEvidenceStore(database, rawNamespace, 5);
        byte[] old = "original plaintext".getBytes(StandardCharsets.UTF_8);
        raw.put(EvidenceDigests.sha256(old), old);
        byte[] next = "different evidence".getBytes(StandardCharsets.UTF_8);
        String digest = EvidenceDigests.sha256(next);
        assertThatThrownBy(() -> store(protection(rawNamespace, 3)).put(digest, next))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cannot be changed");
        var protectedNamespace = protection(namespace(), 4);
        store(protectedNamespace).put(digest, next);
        var plaintext = new PostgresDurableEvidenceStore(database, protectedNamespace.identity().storageNamespaceRef(), 5);
        assertThatThrownBy(() -> plaintext.put(EvidenceDigests.sha256(old), old))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cannot be changed");
        try (var c = database.getConnection();
                var s = c.prepareStatement("INSERT INTO cfa_durable_content(tenant,digest,content,storage_format) VALUES(?,?,?,'PLAINTEXT')")) {
            s.setString(1, protectedNamespace.identity().storageNamespaceRef());
            s.setString(2, EvidenceDigests.sha256(old));
            s.setBytes(3, old);
            assertThatThrownBy(s::executeUpdate).isInstanceOf(SQLException.class).hasMessageContaining(
                    "incompatible");
        }
        assertThat(count(rawNamespace)).isOne();
        assertThat(count(protectedNamespace.identity().storageNamespaceRef())).isOne();
    }

    @Test
    void materialRequiresExplicitFormatAndRegisteredNamespace() throws Exception {
        String namespace = namespace();
        byte[] bytes = "original material".getBytes(StandardCharsets.UTF_8);
        String digest = EvidenceDigests.sha256(bytes);
        try (var c = database.getConnection();
                var write = c.prepareStatement(
                        "INSERT INTO cfa_durable_content(tenant,digest,content,storage_format) VALUES(?,?,?,?)")) {
            write.setString(1, namespace);
            write.setString(2, digest);
            write.setBytes(3, bytes);
            write.setString(4, "PLAINTEXT");
            assertThatThrownBy(write::executeUpdate).isInstanceOf(SQLException.class)
                    .hasMessageContaining("namespace format is missing or incompatible");
            try (var register = c.prepareStatement(
                    "INSERT INTO cfa_material_storage_namespace(tenant,storage_format) VALUES(?,'PLAINTEXT')")) {
                register.setString(1, namespace);
                assertThat(register.executeUpdate()).isOne();
            }
            try (var unspecified = c.prepareStatement(
                    "INSERT INTO cfa_durable_content(tenant,digest,content) VALUES(?,?,?)")) {
                unspecified.setString(1, namespace);
                unspecified.setString(2, digest);
                unspecified.setBytes(3, bytes);
                assertThatThrownBy(unspecified::executeUpdate).isInstanceOf(SQLException.class);
            }
            write.setString(4, "LEGACY_RAW");
            assertThatThrownBy(write::executeUpdate).isInstanceOf(SQLException.class);
            write.setString(4, "PLAINTEXT");
            assertThat(write.executeUpdate()).isOne();
        }
        assertThat(count(namespace)).isOne();
        assertThat(new PostgresDurableEvidenceStore(database, namespace, 5).get(digest))
                .containsExactly(bytes);
    }

    @Test
    void schemaDomainAndAuthenticationAreCheckedBeforeReturningAnyBytes() throws Exception {
        var p = protection(namespace(), 5);
        byte[] plain = "strict typed material".getBytes(StandardCharsets.UTF_8);
        String digest = EvidenceDigests.sha256(plain);
        try (var c = database.getConnection()) {
            PostgresMaterialStorage.put(c, p.identity().storageNamespaceRef(), Optional.of(p), digest, "typed/v1", plain);
            assertThatThrownBy(() -> PostgresMaterialStorage.read(c, p.identity().storageNamespaceRef(), Optional.of(p),
                    digest, "other/v1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("schema differs");
            var otherDomain = new MaterialProtection(new MaterialEnvelope.StorageIdentity(p
                                .identity()
                                .storageNamespaceRef(), new ScopeContext("other", "tenant", "app")), p.writeKey(),
                    p.readKeys());
            assertThatThrownBy(() -> PostgresMaterialStorage.read(c, p.identity().storageNamespaceRef(),
                    Optional.of(otherDomain), digest, "typed/v1"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PostgresMaterialStorage.put(c, p.identity().storageNamespaceRef(),
                    Optional.of(otherDomain), digest, "typed/v1", plain))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be changed");
        }
        byte[] altered = envelope(p, digest);
        altered[altered.length - 1] ^= 1;
        try (var c = database.getConnection();
                var s = c.prepareStatement("UPDATE cfa_durable_content SET content=? WHERE tenant=? AND digest=?")) {
            s.setBytes(1, altered);
            s.setString(2, p.identity().storageNamespaceRef());
            s.setString(3, digest);
            assertThat(s.executeUpdate()).isOne();
            assertThatThrownBy(() -> PostgresMaterialStorage.read(c, p.identity().storageNamespaceRef(), Optional.of(p),
                    digest, "typed/v1"))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void keyRotationReadsOriginalEnvelopeAndNeverReencryptsAReplay() throws Exception {
        var old = protection(namespace(), 6);
        var next = protection(old.identity().storageNamespaceRef(), 7);
        var rotated = new MaterialProtection(old.identity(), next.writeKey(),
                MaterialEnvelope.KeyRing.of(old.writeKey(), next.writeKey()));
        byte[] plain = "retained historical evidence".getBytes(StandardCharsets.UTF_8);
        String digest = EvidenceDigests.sha256(plain);
        store(old).put(digest, plain);
        byte[] original = envelope(old, digest);
        store(rotated).put(digest, plain);
        assertThat(store(rotated).get(digest)).containsExactly(plain);
        assertThat(envelope(old, digest)).containsExactly(original);
        assertThatThrownBy(() -> store(next).get(digest)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void materialAndNamespaceClaimRollbackWithTheOwningTransaction() throws Exception {
        var p = protection(namespace(), 8);
        byte[] plain = "uncommitted exact evidence".getBytes(StandardCharsets.UTF_8);
        String digest = EvidenceDigests.sha256(plain);
        try (var c = database.getConnection()) {
            c.setAutoCommit(false);
            PostgresMaterialStorage.put(c, p.identity().storageNamespaceRef(), Optional.of(p), digest, "typed/v1", plain);
            assertThat(PostgresMaterialStorage.read(c, p.identity().storageNamespaceRef(), Optional.of(p), digest,
                    "typed/v1"))
                .containsExactly(plain);
            c.rollback();
        }
        assertThat(count(p.identity().storageNamespaceRef())).isZero();
        try (var c = database.getConnection();
                var q = c.prepareStatement("SELECT count(*) FROM cfa_material_storage_namespace WHERE tenant=?")) {
            q.setString(1, p.identity().storageNamespaceRef());
            try (var r = q.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isZero();
            }
        }
    }

    private static String namespace() {
        return "aead-" + UUID.randomUUID();
    }

    private static MaterialProtection protection(String namespace, int value) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) value);
        var material =
                new MaterialEnvelope.KeyMaterial("test-key-authority", "key-" + value, new SecretKeySpec(key, "AES"));
        return new MaterialProtection(new MaterialEnvelope.StorageIdentity(namespace,
                        new ScopeContext("authority", "tenant", "app")), material, MaterialEnvelope.KeyRing.of(material));
    }

    private static PostgresDurableEvidenceStore store(MaterialProtection p) {
        return new PostgresDurableEvidenceStore(database, p.identity().storageNamespaceRef(), 5, Optional.of(p));
    }

    private static byte[] envelope(MaterialProtection p, String digest) throws Exception {
        try (var c = database.getConnection();
                var q = c.prepareStatement("SELECT content FROM cfa_durable_content WHERE tenant=? AND digest=?")) {
            q.setString(1, p.identity().storageNamespaceRef());
            q.setString(2, digest);
            try (var r = q.executeQuery()) {
                assertThat(r.next()).isTrue();
                return r.getBytes(1);
            }
        }
    }

    private static long count(String namespace) throws Exception {
        try (var c = database.getConnection();
                var q = c.prepareStatement("SELECT count(*) FROM cfa_durable_content WHERE tenant=?")) {
            q.setString(1, namespace);
            try (var r = q.executeQuery()) {
                assertThat(r.next()).isTrue();
                return r.getLong(1);
            }
        }
    }
}
