package io.github.ohyusu.longo.producthost.configuration;

import io.github.ohyusu.longo.producthost.configuration.ProductConfigurationStore.ProductConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductConfigurationStoreTest {
    @TempDir
    Path temporary;

    @Test
    void publishesAndReadsOneClosedNonSecretConfiguration() throws Exception {
        Path path = temporary.resolve("config/config.json");
        ProductConfigurationStore store = new ProductConfigurationStore(path, Set.of("deepseek", "openai"));

        ProductConfiguration written =
                store.write(new ProductConfiguration(1, "deepseek", "deepseek-v4-flash", "max", null, null));

        assertThat(store.read()).contains(written);
        assertThat(store.json(written))
            .contains("\"deepseekReasoningEffort\" : \"max\"")
            .doesNotContain("API_KEY", "credential", "secret");
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(path))
                .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            assertThat(Files.getPosixFilePermissions(path.getParent()))
                .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE);
        }
    }

    @Test
    void rejectsUnknownFieldsDuplicateFieldsAndInvalidPortableProfiles() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve("config"));
        privateDirectory(directory);
        Path path = directory.resolve("config.json");
        ProductConfigurationStore store = new ProductConfigurationStore(path, Set.of("deepseek", "openai"));

        writePrivate(path,
                """
                {"schemaVersion":1,"provider":"deepseek","provider":"openai",
                 "model":"deepseek-v4-flash","deepseekReasoningEffort":"high"}
                """);
        assertThatThrownBy(store::read).hasMessageContaining("Could not read Product configuration");

        writePrivate(path,
                """
                {"schemaVersion":1,"provider":"deepseek","model":"deepseek-v4-flash",
                 "deepseekReasoningEffort":"high","credential":"never"}
                """);
        assertThatThrownBy(store::read).hasMessageContaining("unknown or missing fields");
        assertThat(store.write(new ProductConfiguration(1, "deepseek", "deepseek-custom", "high", null, null)).model())
            .isEqualTo("deepseek-custom");
        assertThat(store.write(new ProductConfiguration(1, "openai", "gpt-future", null, null, null)).model())
            .isEqualTo("gpt-future");
        assertThatThrownBy(() -> store.write(new ProductConfiguration(1, "openai", "invalid model", null, null, null)))
            .hasMessageContaining("portable Product identifier");
        assertThatThrownBy(() -> store.write(new ProductConfiguration(1, "openai", "gpt-5.6-terra", "high", null, null)))
            .hasMessageContaining("requires the deepseek provider");
    }

    @Test
    void persistedEffortIsExplicitAndCannotBeDefaultedFromMalformedJson() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve("strict-config"));
        privateDirectory(directory);
        Path path = directory.resolve("config.json");
        ProductConfigurationStore store = new ProductConfigurationStore(path, Set.of("deepseek"));
        String prefix = "{\"schemaVersion\":1,\"provider\":\"deepseek\",\"model\":\"deepseek-flash\","
                + "\"deepseekReasoningEffort\":";
        for (String value : List.of("null", "false", "1", "[]", "{}")) {
            writePrivate(path, prefix + value + "}");
            assertThatThrownBy(store::read).hasMessageContaining("reasoning effort must be text");
        }
        writePrivate(path, prefix + "\"high\"} {}");
        assertThatThrownBy(store::read).hasMessageContaining("Could not read Product configuration");
        var written = store.write(new ProductConfiguration(1, "deepseek", "deepseek-flash", null, null, null));
        assertThat(written.deepseekReasoningEffort()).isEqualTo("auto");
        assertThat(store.read()).contains(written);
    }

    @Test
    void acceptsZhipuCatalogAndCustomModelIdsWithoutProviderSpecificEffort() throws Exception {
        Path path = temporary.resolve("zhipu/config.json");
        ProductConfigurationStore store = new ProductConfigurationStore(path, Set.of("deepseek", "openai", "zhipu"));

        ProductConfiguration configuration =
                store.write(new ProductConfiguration(1, "zhipu", "glm-5.2", null, null, null));

        assertThat(store.read()).contains(configuration);
        assertThat(store.write(new ProductConfiguration(1, "zhipu", "glm-private", null, null, null)).model())
            .isEqualTo("glm-private");
        assertThatThrownBy(() -> store.write(new ProductConfiguration(1, "zhipu", "glm-5.2", "high", null, null)))
            .hasMessageContaining("requires the deepseek provider");
    }

    @Test
    void storesAClosedOpenAiCompatibleResponsesConnectionWithoutItsCredential() {
        Path path = temporary.resolve("compatible/config.json");
        ProductConfigurationStore store = new ProductConfigurationStore(path, Set.of("openai", "openai-compatible"));

        ProductConfiguration configuration = store.write(
                new ProductConfiguration(1, "openai-compatible", "gateway-model", null, "https://gateway.example/v1/",
                        "responses"));

        assertThat(configuration.baseUrl()).isEqualTo("https://gateway.example/v1");
        assertThat(store.read()).contains(configuration);
        assertThat(store.json(configuration))
            .contains("\"wireApi\" : \"responses\"")
            .doesNotContain("API_KEY", "credential", "secret");
        assertThatThrownBy(() -> store.write(
                new ProductConfiguration(1, "openai-compatible", "gateway-model", null, "http://gateway.example/v1",
                        "responses")))
            .hasMessageContaining("credential-free HTTPS URL");
        assertThatThrownBy(() -> store.write(
                new ProductConfiguration(1, "openai-compatible", "gateway-model", null, "https://gateway.example/v1",
                        "chat-completions")))
            .hasMessageContaining("must be responses");
    }

    @Test
    void refusesPublicAndSymlinkedConfigurationState() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve("config"));
        privateDirectory(directory);
        Path path = directory.resolve("config.json");
        writePrivate(path, """
                {"schemaVersion":1,"provider":"openai","model":"gpt-5.6-terra"}
                """);
        ProductConfigurationStore store = new ProductConfigurationStore(path, Set.of("deepseek", "openai"));
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.GROUP_READ));
            assertThatThrownBy(store::read).hasMessageContaining("owner-only");
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        }
        Path target = temporary.resolve("target.json");
        Files.move(path, target);
        try {
            Files.createSymbolicLink(path, target);
            assertThatThrownBy(store::read).hasMessageContaining("regular non-link file");
            assertThatThrownBy(() -> store.write(
                    new ProductConfiguration(1, "deepseek", "deepseek-v4-pro", "high", null, null)))
                .hasMessageContaining("symbolic links");
        } catch (UnsupportedOperationException ignored) {
            // The permission assertions retain the security contract on filesystems without links.
        }
    }

    @Test
    void exposesOneBoundedManagementCommandWithoutCredentialOutput() {
        Path root = temporary.resolve("managed");
        Map<String, String> environment = Map.of("LONGO_CONFIG_DIRECTORY", root.toString(),
                "LONGO_AVAILABLE_PROVIDERS", "deepseek,openai", "DEEPSEEK_API_KEY",
                "credential-canary-never-print");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();

        assertThat(ProductConfigurationMain.run(new String[] {"show"}, stream(output), stream(error), environment)).isZero();
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("Longo product is not configured.\n");
        output.reset();
        assertThat(ProductConfigurationMain.run(new String[] {"validate", "--provider", "deepseek", "--model",
                "deepseek-v4-flash",
                "--reasoning-effort", "max"}, stream(output), stream(error), environment))
            .isZero();
        assertThat(output.toString(StandardCharsets.UTF_8))
            .contains("deepseek-v4-flash")
            .doesNotContain("credential-canary-never-print");
        assertThat(Files.exists(root.resolve("config.json"))).isFalse();
        output.reset();
        assertThat(ProductConfigurationMain.run(new String[] {"write", "--provider", "deepseek", "--model",
                "deepseek-v4-pro",
                "--reasoning-effort", "high"}, stream(output), stream(error), environment))
            .isZero();
        assertThat(output.toString(StandardCharsets.UTF_8))
            .contains("deepseek-v4-pro")
            .doesNotContain("credential-canary-never-print");
        output.reset();
        assertThat(ProductConfigurationMain.run(new String[] {"show"}, stream(output), stream(error), environment)).isZero();
        assertThat(output.toString(StandardCharsets.UTF_8))
            .contains("deepseek-v4-pro")
            .doesNotContain("credential-canary-never-print");
        assertThat(error.toString(StandardCharsets.UTF_8)).isEmpty();
    }


    @Test
    void usesTheLongoDirectoryForANewXdgProfile() {
        ProductConfigurationStore store = ProductConfigurationStore.fromEnvironment(
                Map.of("XDG_CONFIG_HOME", temporary.toString()));
        assertThat(store.read()).isEmpty();
        assertThat(Files.exists(temporary.resolve("longo"))).isFalse();

        ProductConfiguration configured =
                store.write(new ProductConfiguration(1, "deepseek", "deepseek-flash", "high", null, null));

        assertThat(store.read()).contains(configured);
        assertThat(Files.exists(temporary.resolve("longo/config.json"))).isTrue();
        assertThat(Files.exists(temporary.resolve("compileflow"))).isFalse();
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void usesTheLongoDirectoryBelowTheHomeConfigRootWithoutXdg() {
        String originalHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", temporary.toString());
            ProductConfigurationStore.fromEnvironment(Map.of()).write(
                    new ProductConfiguration(1, "deepseek", "deepseek-flash", "high", null, null));

            assertThat(Files.exists(temporary.resolve(".config/longo/config.json"))).isTrue();
            assertThat(Files.exists(temporary.resolve(".config/compileflow"))).isFalse();
        } finally {
            if (originalHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", originalHome);
            }
        }
    }

    @Test
    void ignoresUnrelatedConfigurationAndWritesOnlyToLongo() throws Exception {
        Path other = temporary.resolve("other-product/config.json");
        ProductConfiguration original = new ProductConfiguration(1, "deepseek", "deepseek-flash", "high", null, null);
        new ProductConfigurationStore(other, Set.of("deepseek")).write(original);
        String originalBytes = Files.readString(other);
        ProductConfigurationStore store = ProductConfigurationStore.fromEnvironment(
                Map.of("XDG_CONFIG_HOME", temporary.toString()));
        assertThat(store.read()).isEmpty();
        store.write(original);
        assertThat(Files.exists(temporary.resolve("longo/config.json"))).isTrue();
        assertThat(Files.readString(other)).isEqualTo(originalBytes);
    }

    private static PrintStream stream(ByteArrayOutputStream output) {
        return new PrintStream(output, true, StandardCharsets.UTF_8);
    }

    private static void writePrivate(Path path, String body) throws Exception {
        Files.writeString(path, body, StandardCharsets.UTF_8);
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        }
    }

    private static void privateDirectory(Path directory) throws Exception {
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(directory,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
        }
    }
}
