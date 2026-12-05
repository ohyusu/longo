package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProductGitRemoteTransportBoundaryTest {
    @Test
    void rejectsExplicitRemoteHelperSyntaxBeforeTreatingItAsScp() {
        for (String endpoint : List.of("cfa-review-helper::fixture", "9helper::fixture",
                "helper+v2.1-test::fixture", "ext::fixture")) {
            assertThatThrownBy(() -> ProductGitDeliveryService.safeRemoteLocation(endpoint))
                .as(endpoint)
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("not a safe remote URL");
        }
    }

    @Test
    void preservesColonPathsAndIpv6WithoutConfusingThemWithHelperNames() {
        Map<String, String> locations = Map.of(
                "git@example.test:namespace::repository.git", "example.test:namespace::repository.git",
                "git@example.test::repository.git", "example.test::repository.git",
                "git@[::1]:repository.git", "[::1]:repository.git",
                "git@[2001:db8::1]:repository.git", "[2001:db8::1]:repository.git",
                "ssh://git@[::1]/repository.git", "ssh://[::1]/repository.git");
        locations.forEach((endpoint, expected) ->
            assertThat(ProductGitDeliveryService.safeRemoteLocation(endpoint)).as(endpoint).isEqualTo(expected));
        String local = Path.of("/tmp/namespace::repository.git").toAbsolutePath().normalize().toString();
        assertThat(ProductGitDeliveryService.safeRemoteLocation(local)).isEqualTo(local.replace('\\', '/'));
    }
}
