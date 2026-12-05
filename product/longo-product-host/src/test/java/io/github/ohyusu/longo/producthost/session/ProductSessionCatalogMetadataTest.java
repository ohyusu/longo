package io.github.ohyusu.longo.producthost.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProductSessionCatalogMetadataTest {
    private static final Instant ARCHIVED_AT = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir
    Path root;

    @Test
    void readsThePublishedArchiveVersion() {
        ProductSessionCatalogMetadata.writeArchive(root, ARCHIVED_AT);

        assertThat(ProductSessionCatalogMetadata.isArchived(root)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"4294967297", "-4294967295", "2147483648", "1.0"})
    void rejectsArchiveVersionsThatAreNotAnExactSupportedInteger(String version) throws Exception {
        ProductSessionCatalogMetadata.writeArchive(root, ARCHIVED_AT);
        Files.writeString(root.resolve(ProductSessionCatalogMetadata.ARCHIVE_FILE),
                "{\"formatVersion\":" + version + ",\"archivedAt\":\"" + ARCHIVED_AT + "\"}");

        assertThatThrownBy(() -> ProductSessionCatalogMetadata.isArchived(root))
                .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
                .hasMessage("Session archive metadata has an invalid shape");
    }
}
