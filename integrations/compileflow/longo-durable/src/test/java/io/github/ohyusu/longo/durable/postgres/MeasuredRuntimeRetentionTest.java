package io.github.ohyusu.longo.durable.postgres;

import java.util.zip.ZipEntry;
import static org.assertj.core.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real file retention tests; no qualification or live-runtime claim. */
class MeasuredRuntimeRetentionTest {
    @TempDir Path temporary;

    private Path home() throws IOException {
        Path home = Files.createDirectory(temporary.resolve("home"));
        Files.createDirectories(home.resolve("lib"));
        Files.writeString(home.resolve("release"), "actual release");
        Files.write(home.resolve("lib/modules"), new byte[] {2, 4, 6, 8});
        return home;
    }

    @Test void coldCaptureMeasuresBeforeWritingAndPublishesOnlyTheCompleteArchive() throws Exception {
        Path home = home(), content = Files.createDirectory(temporary.resolve("content"));
        var measurement = MeasuredRuntime.measureDistribution(home);
        try (var files = Files.list(content)) { assertThat(files.count()).isZero(); }
        var retained = MeasuredRuntime.retainDistribution(measurement, content);
        assertThat(retained).isEqualTo(measurement.distribution());
        Path archive = content.resolve(retained.digest().substring(7));
        assertThat(Files.size(archive)).isEqualTo(retained.byteLength());
        assertThat(FileContentSupport.digest(Files.readAllBytes(archive))).isEqualTo(retained.digest());
        try (var zip = new ZipFile(archive.toFile())) {
            assertThat(zip.stream().map(ZipEntry::getName).toList())
                    .containsExactly("lib/", "lib/modules", "release", "META-INF/compileflow-runtime-tree.json");
            try (var in = zip.getInputStream(zip.getEntry("lib/modules"))) {
                assertThat(in.readAllBytes()).containsExactly(Files.readAllBytes(home.resolve("lib/modules")));
            }
            try (var in = zip.getInputStream(zip.getEntry("release"))) {
                assertThat(in.readAllBytes()).containsExactly(Files.readAllBytes(home.resolve("release")));
            }
        }
        try (var files = Files.list(content)) { assertThat(files.toList()).containsExactly(archive); }
    }

    @Test void warmCaptureVerifiesAndReusesTheOriginalArchiveWithoutDirectoryWriteAccess() throws Exception {
        Path home = home(), content = Files.createDirectory(temporary.resolve("content"));
        var first = MeasuredRuntime.captureDistribution(home, content);
        Path archive = content.resolve(first.digest().substring(7));
        byte[] bytes = Files.readAllBytes(archive);
        var before = Files.readAttributes(archive, BasicFileAttributes.class);
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(content);
        try {
            Files.setPosixFilePermissions(content, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
            // Prove this environment would reject the former warm-path temporary archive.
            assertThatThrownBy(() -> Files.createTempFile(content, ".runtime-image-", ".zip"))
                    .isInstanceOf(IOException.class);
            assertThat(MeasuredRuntime.captureDistribution(home, content)).isEqualTo(first);
        } finally { Files.setPosixFilePermissions(content, permissions); }
        var after = Files.readAttributes(archive, BasicFileAttributes.class);
        assertThat(after.fileKey()).isEqualTo(before.fileKey());
        assertThat(after.lastModifiedTime()).isEqualTo(before.lastModifiedTime());
        assertThat(Files.readAllBytes(archive)).containsExactly(bytes);
        try (var files = Files.list(content)) { assertThat(files.toList()).containsExactly(archive); }
    }

    @Test void corruptRetainedArchiveIsRejectedWithoutReplacementOrTemporaryResidue() throws Exception {
        Path home = home(), content = Files.createDirectory(temporary.resolve("content"));
        var first = MeasuredRuntime.captureDistribution(home, content);
        Path archive = content.resolve(first.digest().substring(7));
        byte[] corrupt = Files.readAllBytes(archive); corrupt[0] ^= 1; Files.write(archive, corrupt);
        assertThatThrownBy(() -> MeasuredRuntime.captureDistribution(home, content))
                .isInstanceOf(IOException.class).hasMessage("Retained distribution differs");
        assertThat(Files.readAllBytes(archive)).containsExactly(corrupt);
        try (var files = Files.list(content)) { assertThat(files.toList()).containsExactly(archive); }
    }

    @Test void changedBytesWithRestoredMetadataCannotPublishThePreviouslyMeasuredArchive() throws Exception {
        Path home = home(), content = Files.createDirectory(temporary.resolve("content"));
        Path module = home.resolve("lib/modules");
        var original = Files.readAttributes(module, BasicFileAttributes.class);
        var measurement = MeasuredRuntime.measureDistribution(home);
        Files.write(module, new byte[] {8, 6, 4, 2});
        Files.setLastModifiedTime(module, original.lastModifiedTime());
        assertThat(Files.readAttributes(module, BasicFileAttributes.class).fileKey()).isEqualTo(original.fileKey());
        assertThatThrownBy(() -> MeasuredRuntime.retainDistribution(measurement, content))
                .isInstanceOf(IOException.class).hasMessage("Runtime archive changed between measurement and retention");
        try (var files = Files.list(content)) { assertThat(files.count()).isZero(); }
        var current = MeasuredRuntime.captureDistribution(home, content);
        assertThat(current.digest()).isNotEqualTo(measurement.distribution().digest());
    }

    @Test void warmRetentionRechecksOriginalBytesEvenWhenSourceMetadataWasRestored() throws Exception {
        Path home = home(), content = Files.createDirectory(temporary.resolve("content"));
        var retained = MeasuredRuntime.captureDistribution(home, content);
        Path archive = content.resolve(retained.digest().substring(7));
        byte[] originalArchive = Files.readAllBytes(archive);
        var archiveAttributes = Files.readAttributes(archive, BasicFileAttributes.class);
        Path module = home.resolve("lib/modules");
        var original = Files.readAttributes(module, BasicFileAttributes.class);
        var measurement = MeasuredRuntime.measureDistribution(home);
        Files.write(module, new byte[] {8, 6, 4, 2});
        Files.setLastModifiedTime(module, original.lastModifiedTime());
        assertThat(Files.readAttributes(module, BasicFileAttributes.class).fileKey()).isEqualTo(original.fileKey());
        assertThatThrownBy(() -> MeasuredRuntime.retainDistribution(measurement, content))
                .isInstanceOf(IOException.class).hasMessage("Runtime bytes changed during measurement");
        assertThat(Files.readAllBytes(archive)).containsExactly(originalArchive);
        assertThat(Files.readAttributes(archive, BasicFileAttributes.class).fileKey()).isEqualTo(archiveAttributes.fileKey());
        assertThat(Files.getLastModifiedTime(archive)).isEqualTo(archiveAttributes.lastModifiedTime());
        try (var files = Files.list(content)) { assertThat(files.toList()).containsExactly(archive); }
    }

    @Test void changedTreeFailsBeforeAnyArchiveIsPublished() throws Exception {
        Path home = home(), content = Files.createDirectory(temporary.resolve("content"));
        var measurement = MeasuredRuntime.measureDistribution(home);
        Files.delete(home.resolve("lib/modules"));
        assertThatThrownBy(() -> MeasuredRuntime.retainDistribution(measurement, content))
                .isInstanceOf(IOException.class).hasMessage("Runtime tree changed before retention");
        try (var files = Files.list(content)) { assertThat(files.count()).isZero(); }
    }
}
