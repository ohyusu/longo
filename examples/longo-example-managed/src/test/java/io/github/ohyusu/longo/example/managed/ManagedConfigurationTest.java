package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.IOException;
import java.nio.file.attribute.PosixFilePermissions;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class ManagedConfigurationTest {
    @TempDir
    Path directory;
    private final JsonMapper json = JsonMapper.builder().build();
    private static final String DIGEST = "sha256:" + "1".repeat(64);

    @Test
    void businessAndManagementTokensRemainSeparateAndControlUsesStableOwner() throws Exception {
        var auth = new ManagedAuth(configuration("PREVIEW", false));
        var business = auth.business().authenticate("business-token").orElseThrow();
        assertThat(auth.management().authenticate("business-token")).isEmpty();
        assertThat(auth.business().authenticate("management-token")).isEmpty();
        assertThat(auth.management().authenticate("management-token")).isPresent();
        assertThat(auth
            .controls()
            .permits(business.actor(), business.ownerBindingRef(), TrustedOwner.Action.CANCEL_TURN))
            .isTrue();
        assertThat(auth
            .controls()
            .permits(business.actor(), "sha256:" + "2".repeat(64), TrustedOwner.Action.CANCEL_TURN))
            .isFalse();
        assertThat(auth
            .controls()
            .permits(new IntentActor("issuer", "other", ActorKind.HUMAN), DIGEST, TrustedOwner.Action.CANCEL_TURN))
            .isFalse();
    }

    @Test
    void sharedBusinessManagementTokenIsRejected() throws Exception {
        assertThatThrownBy(() -> new ManagedAuth(configuration("PREVIEW", true))).isInstanceOf(
                IllegalArgumentException.class);
    }

    @Test
    void productionCannotBeEnabledByConfigurationLabel() {
        assertThatThrownBy(() -> configuration("PRODUCTION", false)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void secretFilesAreBoundedPrivateAndStrictUtf8() throws Exception {
        Path file = privateSecret("secret", "value\n");
        var ref = StrictJsonReader
            .read("{\"file\":\"secret\"}".getBytes(), 100)
            .root();
        assertThat(ManagedConfiguration.secret(ref, directory)).isEqualTo("value");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        assertThatThrownBy(() -> ManagedConfiguration.secret(ref, directory)).isInstanceOf(
                IllegalArgumentException.class);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.write(file, new byte[] {(byte) 0xc3, 0x28});
        assertThatThrownBy(() -> ManagedConfiguration.secret(ref, directory)).isInstanceOf(IOException.class);
    }

    @Test
    void secretSymlinkAndUnknownConfigFieldsAreRejected() throws Exception {
        Path target = privateSecret("target", "value");
        Files.createSymbolicLink(directory.resolve("link"), target);
        var ref = StrictJsonReader
            .read("{\"file\":\"link\"}".getBytes(), 100)
            .root();
        assertThatThrownBy(() -> ManagedConfiguration.secret(ref, directory)).isInstanceOf(Exception.class);
        configuration("PREVIEW", false);
        Path file = directory.resolve("config.json");
        var value = json.readValue(Files.readAllBytes(file), Map.class);
        value.put("productionQualified", true);
        Files.write(file, json.writeValueAsBytes(value));
        assertThatThrownBy(() -> new ManagedConfiguration(file)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void completePreviewProfilesRemainDistinctAndNeverGrantRuntimeApproval() throws Exception {
        var read = ManagedPreviewProfile.create("read", "execution");
        var orders = ManagedPreviewProfile.create("orders", "execution");
        assertThat(read.value().id()).isEqualTo("pg-session");
        assertThat(orders.value().id()).isEqualTo("pg-trusted-write");
        assertThat(read.digest()).isNotEqualTo(orders.digest());
    }

    private ManagedConfiguration configuration(String mode, boolean shared) throws Exception {
        privateSecret("business", "business-token");
        privateSecret("management", shared ? "business-token" : "management-token");
        var actor = Map.of("issuer", "issuer", "subject", "owner", "kind", "HUMAN");
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("schema", "cfa.managed-starter/v1");
        config.put("application", "read");
        config.put("mode", mode);
        config.put("scope", Map.of("authorityId", "authority", "tenantId", "tenant", "applicationId", "app"));
        config.put("executionScope", "execution");
        config.put("defaultReleaseRef", DIGEST);
        for (String name : List.of("source", "inboxKey", "material")) {
            config.put(name, Map.of());
        }
        config.put("stateDirectory", ".");
        config.put("releases", List.of());
        config.put("listen", Map.of("host", "127.0.0.1", "port", 0));
        config.put("auth",
                Map.of("business",
                        List.of(Map.of("actor", actor, "ownerBindingRef", DIGEST, "permissions",
                                List.of("READ", "CANCEL_TURN"), "tokens", List.of(Map.of("file", "business")))),
                        "management",
                        List.of(Map.of("actor", actor, "permissions", List.of("READ_OPERATIONS"), "tokens",
                                List.of(Map.of("file", "management")))), "approvers", List.of()));
        Path file = directory.resolve("config.json");
        Files.write(file, json.writeValueAsBytes(config));
        return new ManagedConfiguration(file);
    }

    private Path privateSecret(String name, String value) throws Exception {
        Path file = directory.resolve(name);
        Files.writeString(file, value);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }
}
