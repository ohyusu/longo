package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.producthost.statefile.RetainedStateJson;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceOccupancyTest {
    @TempDir
    Path root;

    @Test
    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    void usesOneLongoWorkspaceAuthorityNamespace() throws Exception {
        Path home = Files.createDirectory(root.resolve("isolated-home")).toRealPath();
        Path workspace = Files.createDirectory(root.resolve("isolated-workspace")).toRealPath();
        String previous = System.getProperty("user.home");
        try {
            System.setProperty("user.home", home.toString());

            Path authority = ProductWorkspaceOccupancy.authorityDirectory();

            assertThat(authority).isEqualTo(home.resolve(".longo/workspace-ownership-v1"));
            assertThat(ProductWorkspaceOccupancy.existingAuthorityDirectory()).isEqualTo(authority);
            assertThat(ProductWorkspaceOccupancy.lockPath(workspace).getParent()).isEqualTo(authority);
        } finally {
            if (previous == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previous);
            }
        }
    }

    @Test
    void movedRetainedWorkspaceDoesNotBlockDisjointLeaseOrCatalogInventory() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("offline-workspace")).toRealPath();
        Path catalog = root.resolve("offline-catalog");
        ProductSessionStore owner = store(catalog, workspace);
        UUID occurrence = UUID.randomUUID();
        try (var lease = WorkspaceRunLeases.acquireRunLease(workspace)) {
            lease.retainAdmission(
                    new ProductWorkspaceOccupancy.Admission(occurrence, workspace, catalog.toRealPath(),
                            root.resolve("control"), "generation", "{}"));
        }
        Path moved = root.resolve("moved-workspace");
        Files.move(workspace, moved);
        try {
            Path independent = Files.createDirectory(root.resolve("independent"));
            store(root.resolve("other-catalog"), independent);
            try (var lease = WorkspaceRunLeases.acquireRunLease(independent)) {
                assertThat(lease).isNotNull();
            }
            assertThat(ProductWorkspaceOccupancy.retainedForCatalog(catalog))
                .singleElement()
                .satisfies(claim -> assertThat(claim.workspace()).isEqualTo(workspace));
            assertThat(WorkspaceOccupancyIndex
                .load(ProductWorkspaceOccupancy.authorityDirectory(), Set.of())
                .overlaps(workspace.resolve("child")))
                .isTrue();
            assertThatThrownBy(() -> WorkspaceRunLeases.resumeRunLease(workspace, occurrence)).isInstanceOf(RuntimeException.class);
        } finally {
            Files.move(moved, workspace);
            try (var lease = WorkspaceRunLeases.resumeRunLease(workspace, occurrence)) {
                lease.releaseAdmission(occurrence);
            }
        }
    }

    @Test
    void retainedAdmissionIsAnExactImmutableRecord() throws Exception {
        Path workspace=Files.createDirectory(root.resolve("frozen-workspace")).toRealPath();
        Path catalog=Files.createDirectory(root.resolve("frozen-catalog")).toRealPath();
        UUID occurrence=UUID.randomUUID();
        var admission=new ProductWorkspaceOccupancy.Admission(occurrence,workspace,catalog,
                root.resolve("control").toAbsolutePath().normalize(),"generation","{}");
        Path lock;
        try(var lease=WorkspaceRunLeases.acquireRunLease(workspace)){
            lease.retainAdmission(admission);
            lock=ProductWorkspaceOccupancy.lockPath(workspace);
        }
        Path claim=lock.resolveSibling(lock.getFileName()+".admission.json");
        byte[] original=Files.readAllBytes(claim);
        try{
            String json=new String(original,java.nio.charset.StandardCharsets.UTF_8);
            for(String invalid:List.of(json+" {}",json.replace("\"document\":\"{}\"","\"document\":null"),
                    json.replace("\"document\":\"{}\"","\"document\":1"),
                    json.replace("\"document\":\"{}\"","\"document\":\"{}\",\"unknown\":true"))){
                assertThat(invalid).isNotEqualTo(json);
                Files.writeString(claim,invalid);
                assertThatThrownBy(()->ProductWorkspaceOccupancy.read(lock)).isInstanceOf(Exception.class);
                assertThatThrownBy(()->WorkspaceRunLeases.resumeRunLease(workspace,occurrence)).isInstanceOf(Exception.class);
                assertThat(Files.readString(claim)).isEqualTo(invalid);
            }
        }finally{
            Files.write(claim,original);
            try(var lease=WorkspaceRunLeases.resumeRunLease(workspace,occurrence)){lease.releaseAdmission(occurrence);}
        }
    }

    @Test
    void parentAndChildExcludeEachOtherWhileSiblingsRemainIndependent() throws Exception {
        Path parent = Files.createDirectory(root.resolve("repository")).toRealPath();
        Path child = Files.createDirectory(parent.resolve("module"));
        Path sibling = Files.createDirectory(parent.resolve("other-module"));
        ProductSessionStore store = store(root.resolve("catalog"), parent);
        try (var lease = WorkspaceRunLeases.acquireRunLease(parent)) {
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(child)).isEmpty();
        }
        try (var lease = WorkspaceRunLeases.acquireRunLease(child)) {
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(parent)).isEmpty();
            try (var independent = WorkspaceRunLeases.acquireRunLease(sibling)) {
                assertThat(independent).isNotNull();
            }
        }
        WorkspaceRunLeases.acquireRunLease(parent).close();
    }

    @Test
    void retainedOfflineParentAndChildClaimsBlockOverlapsAcrossCatalogs() throws Exception {
        Path parent = Files.createDirectory(root.resolve("repository")).toRealPath();
        Path child = Files.createDirectory(parent.resolve("module"));
        ProductSessionStore owner = store(root.resolve("owner"), parent);
        ProductSessionStore other = store(root.resolve("other"), child);
        for (Path occupied : List.of(parent, child)) {
            UUID occurrence = UUID.randomUUID();
            try (var lease = WorkspaceRunLeases.acquireRunLease(occupied)) {
                lease.retainAdmission(
                        new ProductWorkspaceOccupancy.Admission(occurrence, occupied, root.resolve("owner"),
                                root.resolve("control"), "generation", "{}"));
            }
            try {
                assertThat(WorkspaceRunLeases.tryAcquireRunLease(occupied.equals(parent) ? child : parent)).isEmpty();
            } finally {
                try (var lease = WorkspaceRunLeases.resumeRunLease(occupied, occurrence)) {
                    lease.releaseAdmission(occurrence);
                }
            }
        }
    }

    @Test
    void anotherJvmHoldingAParentBlocksItsChildUntilTheProcessExits() throws Exception {
        Path parent = Files.createDirectory(root.resolve("repository")).toRealPath();
        Path child = Files.createDirectory(parent.resolve("module"));
        Path ready = root.resolve("ready");
        Process process = child(HoldLease.class, parent, root.resolve("child-catalog"), ready);
        try {
            awaitFile(ready, process);
            store(root.resolve("parent-catalog"), child);
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(child)).isEmpty();
        } finally {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
        store(root.resolve("parent-catalog"), child);
        WorkspaceRunLeases.acquireRunLease(child).close();
    }

    @Test
    void emptyAuthorityInitializesIndexBeforeAcquisition() throws Exception {
        Path authority = Files.createDirectory(root.resolve("isolated-authority"));
        Path workspace = Files.createDirectory(root.resolve("repository")).toRealPath();
        assertThat(WorkspaceOccupancyIndex.load(authority, Set.of()).overlaps(workspace)).isFalse();
        assertThat(authority.resolve("inventory.json")).isRegularFile();
        assertThat(WorkspaceOccupancyIndex.load(authority, Set.of()).overlaps(workspace)).isFalse();
    }

    @Test
    void missingIndexRejectsOwnershipFilesRatherThanReconstructingAuthority() throws Exception {
        Path authority = Files.createDirectory(root.resolve("isolated-authority"));
        Path workspace = Files.createDirectory(root.resolve("repository")).toRealPath();
        Path lock = ProductWorkspaceOccupancy.lockPath(authority, workspace);
        Path claim = lock.resolveSibling(lock.getFileName() + ".admission.json");
        var admission = new ProductWorkspaceOccupancy.Admission(UUID.randomUUID(), workspace, root.resolve("catalog"),
                root.resolve("control"), "generation", "{}");
        Files.write(claim, RetainedStateJson.mapper().writeValueAsBytes(admission));
        OwnerPrivateStateFiles.ownerOnlyFile(claim);
        assertThatThrownBy(() -> WorkspaceOccupancyIndex.load(authority, Set.of()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("inventory is missing");
        Files.delete(claim);
        Files.createFile(lock);
        assertThatThrownBy(() -> WorkspaceOccupancyIndex.load(authority, Set.of()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("inventory is missing");
        assertThat(authority.resolve("inventory.json")).doesNotExist();
    }
    @Test
    void invalidIndexNeverFallsBackToAnEmptyAuthorityInventory() throws Exception {
        Path authority = Files.createDirectory(root.resolve("isolated-authority"));
        Path index = authority.resolve("inventory.json");
        Files.writeString(index, "{\"formatVersion\":1,\"workspaces\":[],\"unknown\":true}");
        OwnerPrivateStateFiles.ownerOnlyFile(index);
        assertThatThrownBy(() -> WorkspaceOccupancyIndex.load(authority, Set.of()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("invalid");
        Files.writeString(index, "{\"formatVersion\":1,\"formatVersion\":1,\"workspaces\":[]}");
        assertThatThrownBy(() -> WorkspaceOccupancyIndex.load(authority, Set.of()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("invalid");
    }

    @Test
    void anIndexedUnknownJvmOwnerIsRejectedWithoutReleasingItsOperatingSystemLock() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("repository")).toRealPath();
        ProductSessionStore store = store(root.resolve("catalog"), workspace);
        WorkspaceRunLeases.acquireRunLease(workspace).close();
        Path path = ProductWorkspaceOccupancy.lockPath(workspace);
        try (var channel = FileChannel.open(path, StandardOpenOption.WRITE);
                var held = channel.lock()) {
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
            assertThat(held.isValid()).isTrue();
            Path observed = root.resolve("probe");
            Process process = child(ProbeUnregisteredLock.class, path, observed);
            try {
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).isZero();
                assertThat(Files.readString(observed)).isEqualTo("blocked");
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    void differentCatalogsShareTheSameCanonicalWorkspaceLease() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace")).toRealPath();
        ProductSessionStore first = store(root.resolve("one"), workspace);
        ProductSessionStore second = store(root.resolve("two"), workspace);
        try (var lease = WorkspaceRunLeases.acquireRunLease(workspace)) {
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
        }
        WorkspaceRunLeases.acquireRunLease(workspace).close();
    }

    @Test
    void offlineClaimSurvivesARealJvmExitAndOnlyItsOccurrenceCanReleaseIt() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace")).toRealPath();
        UUID occurrence = UUID.randomUUID();
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + System.getProperty("user.home"), "-cp", System.getProperty("java.class.path"),
                ClaimAndExit.class.getName(), workspace.toString(), root.resolve("one").toString(),
                occurrence.toString())
            .redirectErrorStream(true)
            .start();
        assertThat(child.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(child.exitValue()).as(new String(child.getInputStream().readAllBytes())).isZero();
        ProductSessionStore reopened = store(root.resolve("two"), workspace);
        try {
            assertThat(reopened.retainedWorkspaceAdmission(workspace)).isPresent();
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
            assertThatThrownBy(() -> WorkspaceRunLeases.resumeRunLease(workspace, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
            try (var lease = WorkspaceRunLeases.resumeRunLease(workspace, occurrence)) {
                assertThatThrownBy(() -> lease.releaseAdmission(UUID.randomUUID())).isInstanceOf(
                        IllegalStateException.class);
                assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
                lease.releaseAdmission(occurrence);
            }
            WorkspaceRunLeases.acquireRunLease(workspace).close();
        } finally {
            Files.deleteIfExists(ProductWorkspaceOccupancy
                .lockPath(workspace)
                .resolveSibling(ProductWorkspaceOccupancy.lockPath(workspace).getFileName() + ".admission.json"));
        }
    }

    @Test
    void ClosingOsLeaseDoesNotReleaseTheRetainedAdmission() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace")).toRealPath();
        ProductSessionStore store = store(root.resolve("catalog"), workspace);
        UUID occurrence = UUID.randomUUID();
        var admission = new ProductWorkspaceOccupancy.Admission(occurrence, workspace, root.resolve("catalog"),
                root.resolve("control"), "generation-one", "{\"prepared\":\"exact\"}");
        try (var lease = WorkspaceRunLeases.acquireRunLease(workspace)) {
            lease.retainAdmission(admission);
            lease.retainAdmission(admission);
            assertThatThrownBy(() -> lease.retainAdmission(
                    new ProductWorkspaceOccupancy.Admission(occurrence, workspace, root.resolve("catalog"),
                            root.resolve("control"), "generation-two", "{\"prepared\":\"different\"}")))
                .isInstanceOf(IllegalStateException.class);
        }
        assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
        try (var lease = WorkspaceRunLeases.resumeRunLease(workspace, occurrence)) {
            lease.releaseAdmission(occurrence);
        }
        assertThat(store.retainedWorkspaceAdmission(workspace)).isEmpty();
    }

    private static ProductSessionStore store(Path catalog, Path workspace) {
        return new ProductSessionStore(catalog, workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "fixture", "max", 131_072, ProductModelProfile.OutputBudgetMode.FIXED));
    }

    private static Process child(Class<?> type, Path... arguments) throws Exception {
        ArrayList<String> command = new ArrayList<>(List.of(Path
                    .of(System.getProperty("java.home"), "bin", "java")
                    .toString(), "-Duser.home=" + System.getProperty("user.home"), "-cp",
                System.getProperty("java.class.path"), type.getName()));
        for (Path argument : arguments) {
            command.add(argument.toString());
        }
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    private static void awaitFile(Path ready, Process process) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(ready) && process.isAlive() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertThat(Files.exists(ready)).as("child must acquire its lease before the competing attempt").isTrue();
    }

    public static final class HoldLease {
        public static void main(String[] args) throws Exception {
            Path workspace = Path.of(args[0]);
            store(Path.of(args[1]), workspace);
            try (var lease = WorkspaceRunLeases.acquireRunLease(workspace)) {
                Files.writeString(Path.of(args[2]), "held");
                Thread.sleep(60_000);
            }
        }
    }

    public static final class ProbeUnregisteredLock {
        public static void main(String[] args) throws Exception {
            try (var channel =
                    FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE);
                    var lock = channel.tryLock()) {
                Files.writeString(Path.of(args[1]), lock == null ? "blocked" : "acquired");
            }
        }
    }

    public static final class ClaimAndExit {
        public static void main(String[] args) {
            Path workspace = Path.of(args[0]);
            Path catalog = Path.of(args[1]);
            store(catalog, workspace);
            var lease = WorkspaceRunLeases.acquireRunLease(workspace);
            lease.retainAdmission(
                    new ProductWorkspaceOccupancy.Admission(UUID.fromString(args[2]), workspace, catalog,
                            catalog.resolve("control"), "generation-one", "{\"prepared\":\"exact\"}"));
            // Deliberately bypass normal lease cleanup, as SIGKILL/Host loss would.
            Runtime.getRuntime().halt(0);
        }
    }
}
