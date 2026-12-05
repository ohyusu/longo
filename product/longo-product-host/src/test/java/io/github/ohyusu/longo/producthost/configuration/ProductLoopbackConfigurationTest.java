package io.github.ohyusu.longo.producthost.configuration;

import java.net.URI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductLoopbackConfigurationTest {
    @TempDir
    Path workspace;

    @Test
    void acceptsCompressedAndExpandedIpv6LoopbackTestEndpoints() {
        for (String host : new String[] {"[::1]", "[0:0:0:0:0:0:0:1]"}) {
            String endpoint = "http://" + host + ":8123/v1";
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment(endpoint),
                    workspace);
            assertThat(configuration.baseUrl()).hasValue(URI.create(endpoint));
        }
    }

    @Test
    void rejectsPlainHttpForNonLoopbackIpv6Endpoints() {
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(
                environment("http://[2001:db8::1]:8123/v1"), workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("HTTPS");
    }

    private Map<String, String> environment(String endpoint) {
        return Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "fixture",
                "DEEPSEEK_API_KEY", "fixture-secret", "LONGO_BASE_URL", endpoint,
                "LONGO_SESSION_DIRECTORY", workspace.resolveSibling("sessions").toString(),
                "LONGO_PRODUCT_STATE_FILE", workspace.resolveSibling("state/ui.json").toString());
    }
}
