package io.github.ohyusu.longo.producthost.statefile;

import java.io.IOException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OwnerPrivateStateFilesTest {
    @TempDir
    Path root;

    @Test
    void atomicallyPublishesOwnerPrivateStateUnderOneLock() throws Exception {
        Path directory = OwnerPrivateStateFiles.privateDirectory(root.resolve("state"), "Test state");
        Path lock = directory.resolve("state.lock");
        Path state = directory.resolve("state.json");

        OwnerPrivateStateFiles.withLock(lock, "Test lock", () -> {
            try {
                OwnerPrivateStateFiles.atomicReplace(state, "Test state", output -> output.write("one"
                    .getBytes(StandardCharsets.UTF_8)));
            } catch (IOException cause) {
                throw new IllegalStateException(cause);
            }
            return null;
        });

        assertThat(Files.readString(state)).isEqualTo("one");
        OwnerPrivateStateFiles.requirePrivateRegularFile(state, "Test state");
    }

    @Test
    void existingDirectoryUsesTheSameCanonicalIdentityWithoutCreatingAuthority() throws Exception {
        Path realParent = Files.createDirectory(root.resolve("real"));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), realParent.toAbsolutePath());
        Path requested = alias.resolve("authority");
        assertThatThrownBy(() -> OwnerPrivateStateFiles.existingPrivateDirectory(requested, "Authority"))
            .isInstanceOf(IOException.class);
        assertThat(requested).doesNotExist();
        Path created = OwnerPrivateStateFiles.privateDirectory(requested, "Authority");
        assertThat(created).isEqualTo(realParent.resolve("authority").toRealPath());
        assertThat(OwnerPrivateStateFiles.existingPrivateDirectory(requested, "Authority")).isEqualTo(created);
        Path link = Files.createSymbolicLink(root.resolve("leaf-link"), created);
        assertThatThrownBy(() -> OwnerPrivateStateFiles.existingPrivateDirectory(link, "Authority"))
            .hasMessageContaining("non-link");
        if (Files.getFileStore(created).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(created, Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ));
            assertThatThrownBy(() -> OwnerPrivateStateFiles.existingPrivateDirectory(requested, "Authority"))
                .hasMessageContaining("owner-only");
            OwnerPrivateStateFiles.ownerOnlyDirectory(created);
        }
    }

    @Test
    void rejectsLinksAndPermissiveFiles() throws Exception {
        Path directory = OwnerPrivateStateFiles.privateDirectory(root.resolve("state"), "Test state");
        Path target = directory.resolve("target");
        Files.writeString(target, "value");
        OwnerPrivateStateFiles.ownerOnlyFile(target);
        Path link = directory.resolve("link");
        Files.createSymbolicLink(link, target);

        assertThatThrownBy(() -> OwnerPrivateStateFiles.requirePrivateRegularFile(link, "Test state"))
            .hasMessageContaining("symbolic link");

        if (target.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(target,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.GROUP_READ));
            assertThatThrownBy(() -> OwnerPrivateStateFiles.requirePrivateRegularFile(target, "Test state"))
                .hasMessageContaining("owner-only");
        }
    }
}
