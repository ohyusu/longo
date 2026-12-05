package io.github.ohyusu.longo.producthost.state;

import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductProjectApprovalGrantStoreTest {
    @TempDir
    Path root;

    @Test
    void persistsWorkspaceBoundReceiptsAcrossStoreInstances() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path state = root.resolve("private-state");
        ProductProjectApprovalGrantStore first = new ProductProjectApprovalGrantStore(state, workspace);
        ProjectApprovalGrantStore.Grant firstGrant =
                grant(first, "tool/apply_patch", "1".repeat(32), ProjectApprovalGrantStore.Kind.TOOL);
        first.grant(firstGrant);

        Path stateFile = state.resolve("approval-grants-v2").resolve(first.namespace()).resolve("grants.json");
        assertThat(stateFile).isRegularFile();
        assertThat(Files.readString(stateFile, StandardCharsets.UTF_8))
            .contains(firstGrant.key())
            .doesNotContain("mvn test")
            .doesNotContain("rawArguments");
        if (supportsPosix(stateFile)) {
            assertThat(Files.getPosixFilePermissions(stateFile))
                .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            assertThat(Files.getPosixFilePermissions(stateFile.getParent()))
                .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE);
        }

        ProductProjectApprovalGrantStore restarted = new ProductProjectApprovalGrantStore(state, workspace);
        assertThat(restarted.namespace()).isEqualTo(first.namespace());
        assertThat(restarted.contains(firstGrant.key())).isTrue();
        assertThat(restarted.list()).containsExactly(firstGrant);
        assertThat(restarted.revoke(firstGrant.scopeId())).isTrue();
        assertThat(new ProductProjectApprovalGrantStore(state, workspace).list()).isEmpty();
    }

    @Test
    void serializesMutationsFromIndependentStoreInstances() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path state = root.resolve("private-state");
        ProductProjectApprovalGrantStore first = new ProductProjectApprovalGrantStore(state, workspace);
        ProductProjectApprovalGrantStore second = new ProductProjectApprovalGrantStore(state, workspace);
        ProjectApprovalGrantStore.Grant patch =
                grant(first, "tool/apply_patch", "2".repeat(32), ProjectApprovalGrantStore.Kind.TOOL);
        ProjectApprovalGrantStore.Grant command = grant(first, "exact/run_command/" + "b".repeat(64), "3".repeat(32),
                ProjectApprovalGrantStore.Kind.EXACT_CALL);

        first.grant(patch);
        second.grant(command);

        assertThat(first.list()).containsExactly(patch, command);
        assertThat(second.list()).containsExactly(patch, command);
    }

    @Test
    void refusesWorkspaceControlledOrTamperedAuthorizationState() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        assertThatThrownBy(() -> new ProductProjectApprovalGrantStore(workspace.resolve(".compileflow-state"), workspace))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("outside the workspace");
        assertThat(workspace.resolve(".compileflow-state")).doesNotExist();

        Path state = root.resolve("private-state");
        ProductProjectApprovalGrantStore store = new ProductProjectApprovalGrantStore(state, workspace);
        store.grant(grant(store, "tool/apply_patch", "4".repeat(32), ProjectApprovalGrantStore.Kind.TOOL));
        Path stateFile = state.resolve("approval-grants-v2").resolve(store.namespace()).resolve("grants.json");
        String tampered = Files.readString(stateFile).replace(workspace.toRealPath().toString(), root.toString());
        Files.writeString(stateFile, tampered, StandardCharsets.UTF_8);

        assertThatThrownBy(store::list).isInstanceOf(IllegalStateException.class).hasMessageContaining(
                "workspace binding");
    }

    @Test
    void rejectsUnsafePermissionsAndSymbolicLinks() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path state = root.resolve("private-state");
        ProductProjectApprovalGrantStore store = new ProductProjectApprovalGrantStore(state, workspace);
        store.grant(grant(store, "tool/apply_patch", "5".repeat(32), ProjectApprovalGrantStore.Kind.TOOL));
        Path directory = state.resolve("approval-grants-v2").resolve(store.namespace());
        Path stateFile = directory.resolve("grants.json");

        if (supportsPosix(stateFile)) {
            Files.setPosixFilePermissions(stateFile,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.GROUP_READ));
            assertThatThrownBy(store::list).isInstanceOf(IllegalStateException.class).hasMessageContaining("owner-only");
            Files.setPosixFilePermissions(stateFile,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        }

        Path target = root.resolve("attacker-state.json");
        Files.writeString(target, "{}", StandardCharsets.UTF_8);
        Files.delete(stateFile);
        Files.createSymbolicLink(stateFile, target);
        assertThatThrownBy(store::list).isInstanceOf(IllegalStateException.class).hasMessageContaining("symbolic link");
    }

    private static ProjectApprovalGrantStore.Grant grant(ProductProjectApprovalGrantStore store, String suffix,
            String scopeSuffix, ProjectApprovalGrantStore.Kind kind) {
        return new ProjectApprovalGrantStore.Grant("compileflow/project-grant/v2/" + store.namespace() + "/" + suffix,
                "grant_" + scopeSuffix, kind, "Display-safe project approval", "test-owner",
                Instant.parse("2026-08-11T00:00:00Z"));
    }

    private static boolean supportsPosix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }
}
