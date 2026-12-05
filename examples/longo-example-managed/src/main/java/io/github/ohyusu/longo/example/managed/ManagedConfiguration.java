package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.business.PostgresRefundDeployment;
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
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Strict deployment-owned PREVIEW configuration. It is never a publication or qualification.
 */
final class ManagedConfiguration {
    final Path base;
    final Map<String, RawJsonValue> fields;
    final ScopeContext scope;
    final String application;

    ManagedConfiguration(Path file) throws IOException {
        base = ManagedFiles.directory(file.toAbsolutePath().normalize().getParent());
        fields = object(StrictJsonReader.read(ManagedFiles.read(file, 262144), 262144).root(),
                Set.of("schema", "application", "mode", "scope", "executionScope", "source", "stateDirectory",
                        "inboxKey", "material", "releases", "defaultReleaseRef", "auth", "listen"), Set.of("orders"));
        if (!text(fields, "schema").equals("cfa.managed-starter/v1") || !text(fields, "mode").equals("PREVIEW")) {
            throw invalid();
        }
        application = text(fields, "application");
        if (!Set.of("read", "orders").contains(application)
                || fields.containsKey("orders") != application.equals("orders")) {
            throw invalid();
        }
        scope = scope(fields.get("scope"));
        opaque(fields, "executionScope");
        WireScalars.digest(text(fields, "defaultReleaseRef"), "defaultReleaseRef");
    }

    Path path(String value) {
        return base.resolve(value).normalize().toAbsolutePath();
    }

    Path state() throws IOException {
        return ManagedFiles.directory(path(text(fields, "stateDirectory")));
    }

    List<RawJsonValue> releases() {
        return array(fields.get("releases"), 1, 128);
    }

    String secret(RawJsonValue input) throws IOException {
        return secret(input, base);
    }

    PGSimpleDataSource source() throws IOException {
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

    static PGSimpleDataSource database(RawJsonValue input, Path base) throws IOException {
        var value = object(input, Set.of("url", "user", "password"), Set.of());
        String url = text(value, "url");
        // Credentials and connection properties belong in explicit settings, never in the JDBC URL.
        if (!url.matches("jdbc:postgresql://[A-Za-z0-9.\\[\\]:_-]+/[A-Za-z0-9_-]+")) {
            throw invalid();
        }
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(text(value, "user"));
        source.setPassword(secret(value.get("password"), base));
        source.setConnectTimeout(3);
        source.setSocketTimeout(20);
        return source;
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

    static PostgresRefundDeployment.Binding deployment(RawJsonValue input) {
        var value = object(input, Set.of("database", "roles"), Set.of());
        var roles = object(value.get("roles"), Set.of("owner", "broker", "source", "workload"), Set.of());
        return new PostgresRefundDeployment.Binding(text(value, "database"),
                new PostgresRefundDeployment.Roles(text(roles, "owner"), text(roles, "broker"), text(roles, "source"),
                        text(roles, "workload")));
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
        return "ManagedConfiguration[redacted]";
    }
}
