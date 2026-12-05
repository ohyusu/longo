package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.protocol.json.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.*;
import java.io.PrintWriter;
import java.util.logging.Logger;

/**
 * Strict deployment-owned PREVIEW configuration. It is never a publication or qualification.
 */
final class ApplicationConfiguration {
    final Path base;
    final Map<String, RawJsonValue> fields;
    final ScopeContext scope;

    ApplicationConfiguration(Path file) throws IOException {
        base = ManagedFiles.directory(file.toAbsolutePath().normalize().getParent());
        RawJsonValue root = StrictJsonReader.read(ManagedFiles.read(file, 262144), 262144).root();
        if (!(root instanceof RawJsonValue.ObjectValue object)) throw invalid();
        String schema = text(object.members(), "schema");
        if (!schema.equals("cfa.managed-read-host/v1")) throw invalid();
        fields = object(root, Set.of("schema", "mode", "scope", "executionScope", "source",
                "inboxKey", "material", "releases", "defaultReleaseRef", "listen"),
                Set.of("auth", "sessionControls", "sessionForks", "children"));
        if (!text(fields, "mode").equals("PREVIEW")) throw invalid();
        scope = scope(fields.get("scope"));
        opaque(fields, "executionScope");
        WireScalars.digest(text(fields, "defaultReleaseRef"), "defaultReleaseRef");
        sessionControls();
        sessionForks();
    }

    // Each positive bound enables only its corresponding control capability.
    Optional<SessionControls> sessionControls() {
        return sessionControls(fields.get("sessionControls"));
    }

    static Optional<SessionControls> sessionControls(RawJsonValue input) {
        if (input == null) return Optional.empty();
        var value = object(input, Set.of("maxSessionUpdates", "maxSessionPauseCauses"), Set.of());
        long updates = boundedLimit(value, "maxSessionUpdates", 0, 65536);
        long pauses = boundedLimit(value, "maxSessionPauseCauses", 0, 1024);
        if (updates == 0 && pauses == 0) throw invalid();
        return Optional.of(new SessionControls(updates, pauses));
    }

    // Fork bounds are independent of Session controls and preserve the selected launch capabilities.
    Optional<EffectiveProfile.ForkLimits> sessionForks() {
        return sessionForks(fields.get("sessionForks"));
    }

    static Optional<EffectiveProfile.ForkLimits> sessionForks(RawJsonValue input) {
        if (input == null) return Optional.empty();
        var value = object(input, Set.of("maxDepth", "maxSourceFacts", "maxSourceMessages", "maxSourceBytes"), Set.of());
        return Optional.of(new EffectiveProfile.ForkLimits(
                boundedLimit(value, "maxDepth", 1, 16), boundedLimit(value, "maxSourceFacts", 1, 65536),
                boundedLimit(value, "maxSourceMessages", 1, 65536), boundedLimit(value, "maxSourceBytes", 1, 67108864)));
    }

    record SessionControls(long maxSessionUpdates, long maxSessionPauseCauses) {
        EffectiveProfile apply(EffectiveProfile original) {
            var configured = maxSessionUpdates > 0
                    ? EffectiveProfile.withSessionUpdates(original, maxSessionUpdates) : original;
            return maxSessionPauseCauses > 0
                    ? EffectiveProfile.withTurnPauseControls(configured, maxSessionPauseCauses) : configured;
        }
    }

    private static long boundedLimit(Map<String, RawJsonValue> value, String field, long minimum, long maximum) {
        String number = text(value, field);
        if (!number.matches("0|[1-9][0-9]{0,7}")) throw invalid();
        long result = Long.parseLong(number);
        if (result < minimum || result > maximum) throw invalid();
        return result;
    }

    Path path(String value) {
        return base.resolve(value).normalize().toAbsolutePath();
    }

    List<RawJsonValue> releases() {
        return array(fields.get("releases"), 1, 128);
    }

    String secret(RawJsonValue input) throws IOException {
        return secret(input, base);
    }

    Database source() throws IOException {
        return database(fields.get("source"), base);
    }

    MaterialProtection protection(RawJsonValue input, ScopeContext domain) throws IOException {
        var value = object(input, Set.of("namespace", "keyAuthorityId", "writeKeyId", "keys"), Set.of());
        String authority = opaque(value, "keyAuthorityId"), writeId = opaque(value, "writeKeyId");
        Map<MaterialEnvelope.KeyIdentity, SecretKey> keys = new LinkedHashMap<>();
        SecretKey writer = null;
        for (RawJsonValue element : array(value.get("keys"), 1, 32)) {
            var key = object(element, Set.of("keyId", "secret"), Set.of());
            String id = opaque(key, "keyId");
            byte[] bytes = key(secret(key.get("secret")));
            var loaded = new SecretKeySpec(bytes, "AES");
            Arrays.fill(bytes, (byte) 0);
            if (keys.putIfAbsent(new MaterialEnvelope.KeyIdentity(authority, id), loaded) != null) {
                throw invalid();
            }
            if (writeId.equals(id)) {
                writer = loaded;
            }
        }
        if (writer == null) {
            throw invalid();
        }
        return new MaterialProtection(new MaterialEnvelope.StorageIdentity(opaque(value, "namespace"), domain),
                new MaterialEnvelope.KeyMaterial(authority, writeId, writer), new MaterialEnvelope.KeyRing(keys));
    }

    InetSocketAddress listen() {
        var value = object(fields.get("listen"), Set.of("host", "port"), Set.of());
        String host = text(value, "host");
        // Plain HTTP is confined to loopback. A separately owned TLS gateway can front the process.
        if (!host.equals("127.0.0.1") && !host.equals("::1")) {
            throw invalid();
        }
        return new InetSocketAddress(host, integer(value.get("port"), 0, 65535));
    }

    static Database database(RawJsonValue input, Path base) throws IOException {
        var value = object(input, Set.of("url", "user", "password"), Set.of());
        String url = text(value, "url");
        // Credentials and connection properties belong in explicit settings, never in the JDBC URL.
        if (!url.matches("jdbc:postgresql://[A-Za-z0-9.\\[\\]:_-]+/[A-Za-z0-9_-]+")) {
            throw invalid();
        }
        String user = text(value, "user");
        String password = secret(value.get("password"), base);
        return new Database(new DriverSource(url, user, password));
    }

    /** Host-owned source pool; callers borrow connections and never acquire another database identity. */
    static final class Database implements DataSource, AutoCloseable {
        private final HikariDataSource pool;

        Database(DataSource physical) {
            HikariDataSource configured = new HikariDataSource();
            try {
                configured.setDataSource(Objects.requireNonNull(physical));
                configured.setPoolName("longo-managed-source");
                configured.setMaximumPoolSize(16);
                configured.setMinimumIdle(2);
                configured.setConnectionTimeout(3_000);
                configured.setValidationTimeout(1_000);
                // Start lazily after the launch owns this resource. First borrow remains bounded.
                configured.setInitializationFailTimeout(-1);
                pool = configured;
            } catch (RuntimeException | Error failure) {
                try { configured.close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        @Override public Connection getConnection() throws SQLException { return pool.getConnection(); }
        @Override public Connection getConnection(String user, String password) throws SQLException {
            throw new SQLFeatureNotSupportedException("Explicit host connection identity is required");
        }
        @Override public void close() { pool.close(); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter writer) throws SQLException {
            if (writer != null) throw new SQLFeatureNotSupportedException();
        }
        @Override public void setLoginTimeout(int seconds) throws SQLException { throw new SQLFeatureNotSupportedException(); }
        @Override public int getLoginTimeout() { return 3; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> type) throws SQLException {
            if (type.isInstance(this)) return type.cast(this); throw new SQLException("Not a wrapper");
        }
        @Override public boolean isWrapperFor(Class<?> type) { return type.isInstance(this); }
        @Override public String toString() { return "Database[redacted]"; }
    }

    private record DriverSource(String url, String user, String password) implements DataSource {
        @Override public Connection getConnection() throws SQLException {
            Properties properties = new Properties();
            properties.setProperty("user", user); properties.setProperty("password", password);
            properties.setProperty("connectTimeout", "3"); properties.setProperty("socketTimeout", "20");
            return DriverManager.getConnection(url, properties);
        }
        @Override public Connection getConnection(String user, String password) throws SQLException {
            throw new SQLFeatureNotSupportedException("Explicit host connection identity is required");
        }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter writer) throws SQLException {
            if (writer != null) throw new SQLFeatureNotSupportedException();
        }
        @Override public void setLoginTimeout(int seconds) throws SQLException {
            throw new SQLFeatureNotSupportedException();
        }
        @Override public int getLoginTimeout() { return 3; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
        @Override public <T> T unwrap(Class<T> type) throws SQLException {
            if (type.isInstance(this)) return type.cast(this); throw new SQLException("Not a wrapper");
        }
        @Override public boolean isWrapperFor(Class<?> type) { return type.isInstance(this); }
        @Override public String toString() { return "DriverSource[redacted]"; }
    }

    static String secret(RawJsonValue input, Path base) throws IOException {
        var value = object(input, Set.of(), Set.of("env", "file"));
        if (value.size() != 1) {
            throw invalid();
        }
        String result;
        if (value.containsKey("env")) {
            String name = text(value, "env");
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")) {
                throw invalid();
            }
            result = System.getenv(name);
        } else {
            Path file = base.resolve(text(value, "file")).normalize();
            var permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            if (permissions
                .stream()
                .anyMatch(permission -> permission.name().startsWith("GROUP_")
                        || permission.name().startsWith("OTHERS_"))) {
                throw invalid();
            }
            result = StandardCharsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(ManagedFiles.read(file, 8192)))
                .toString();
            if (result.endsWith("\n")) {
                result = result.substring(0, result.length() - 1);
            }
        }
        if (result == null || result.isEmpty() || result.length() > 8192 || result.indexOf('\0') >= 0
                || result.indexOf('\n') >= 0 || result.indexOf('\r') >= 0) {
            throw invalid();
        }
        return result;
    }

    static byte[] key(String encoded) {
        byte[] result = Base64.getDecoder().decode(encoded);
        if (result.length != 32 || !Base64.getEncoder().encodeToString(result).equals(encoded)) {
            throw invalid();
        }
        return result;
    }

    static ScopeContext scope(RawJsonValue input) {
        var value = object(input, Set.of("authorityId", "tenantId", "applicationId"), Set.of());
        return new ScopeContext(text(value, "authorityId"), text(value, "tenantId"), text(value, "applicationId"));
    }

    static IntentActor actor(RawJsonValue input) {
        var value = object(input, Set.of("issuer", "subject", "kind"), Set.of());
        return new IntentActor(text(value, "issuer"), text(value, "subject"), ActorKind.valueOf(text(value, "kind")));
    }

    static ActorRef materialActor(RawJsonValue input) {
        var actor = actor(input);
        return new ActorRef(actor.issuerId(), actor.subjectId(), ActorRef.Kind.valueOf(actor.kind().name()));
    }

    static Map<String, RawJsonValue> object(RawJsonValue input, Set<String> required, Set<String> optional) {
        if (!(input instanceof RawJsonValue.ObjectValue value)) {
            throw invalid();
        }
        var fields = value.members();
        var allowed = new HashSet<>(required);
        allowed.addAll(optional);
        if (!fields.keySet().containsAll(required) || !allowed.containsAll(fields.keySet())) {
            throw invalid();
        }
        return fields;
    }

    static String text(Map<String, RawJsonValue> fields, String key) {
        if (!(fields.get(key) instanceof RawJsonValue.StringValue value) || value.value().isBlank()
                || value.value().indexOf('\0') >= 0) {
            throw invalid();
        }
        return value.value();
    }

    static String opaque(Map<String, RawJsonValue> fields, String key) {
        return WireScalars.opaqueRef(text(fields, key), key);
    }

    static List<RawJsonValue> array(RawJsonValue input, int min, int max) {
        if (!(input instanceof RawJsonValue.ArrayValue value) || value.elements().size() < min
                || value.elements().size() > max) {
            throw invalid();
        }
        return value.elements();
    }

    static int integer(RawJsonValue input, int min, int max) {
        if (!(input instanceof RawJsonValue.NumberValue value) || !value.lexeme().matches("0|[1-9][0-9]{0,8}")) {
            throw invalid();
        }
        int result = Integer.parseInt(value.lexeme());
        if (result < min || result > max) {
            throw invalid();
        }
        return result;
    }

    static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Managed starter configuration");
    }

    @Override
    public String toString() {
        return "ApplicationConfiguration[redacted]";
    }
}
