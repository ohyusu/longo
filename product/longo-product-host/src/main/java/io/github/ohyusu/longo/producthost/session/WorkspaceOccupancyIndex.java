package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.producthost.statefile.RetainedStateJson;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bounded index of live or offline workspace authorities. The global inventory
 * lock serializes acquisition only; existing RunLease instances still own release.
 * Idle entries are pruned by inspecting the actual OS lock and retained admission.
 */
final class WorkspaceOccupancyIndex {
    static final int MAX_ENTRIES = 4096;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final JsonMapper JSON = RetainedStateJson
        .mapper()
        .rebuild()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();
    private static final ConcurrentHashMap<Path, FileChannel> UNKNOWN_JVM_LOCKS = new ConcurrentHashMap<>();
    private final Path authority;
    private final LinkedHashSet<Path> occupied;

    private WorkspaceOccupancyIndex(Path authority, LinkedHashSet<Path> occupied) {
        this.authority = authority;
        this.occupied = occupied;
    }

    static WorkspaceOccupancyIndex load(Path authority, Set<Path> fence) throws IOException {
        Path index = authority.resolve("inventory.json");
        LinkedHashSet<Path> paths =
                Files.exists(index, LinkOption.NOFOLLOW_LINKS) ? read(index) : initialize(authority);
        LinkedHashSet<Path> occupied = new LinkedHashSet<>();
        for (Path workspace : paths) {
            Path lock = ProductWorkspaceOccupancy.lockPath(authority, workspace);
            boolean retained = hasRetainedOccupancy(lock);
            boolean live = locked(lock, fence);
            if (retained || live) {
                occupied.add(workspace);
                WorkspaceResourceGroup.readClaim(lock).ifPresent(claim -> occupied.addAll(claim.group().requiredWorkspaces()));
                ProductWorkspaceOccupancy.read(lock).filter(value -> WorkspaceOperationIdentity.SCHEMA.equals(value.storageGeneration()))
                        .ifPresent(value -> occupied.addAll(WorkspaceOperationIdentity.from(value).requiredWorkspaces()));
            }
        }
        return new WorkspaceOccupancyIndex(authority, occupied);
    }

    boolean overlaps(Path workspace) {
        return overlapsExcluding(workspace, Set.of());
    }

    boolean overlapsExcluding(Path workspace, Set<Path> originalGroup) {
        return occupied
            .stream()
            .filter(path -> !originalGroup.contains(path))
            .anyMatch(path -> !path.equals(workspace) && (path.startsWith(workspace) || workspace.startsWith(path)));
    }

    boolean unknownLocalOwner(Path workspace) {
        return UNKNOWN_JVM_LOCKS.containsKey(ProductWorkspaceOccupancy.lockPath(authority, workspace));
    }

    static void retainUnknownLocalOwner(Path path, FileChannel channel) {
        // The inventory lock serializes the registration of unrecognized JVM owners.
        UNKNOWN_JVM_LOCKS.put(path, channel);
    }

    void retain(Path workspace) throws IOException {
        retainAll(List.of(workspace));
    }

    void retainAll(List<Path> workspaces) throws IOException {
        occupied.addAll(workspaces);
        if (occupied.size() > MAX_ENTRIES) {
            throw new IOException("Workspace authority inventory exceeds its active capacity");
        }
        write(authority, occupied);
    }

    private static void write(Path authority, Set<Path> workspaces) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(new State(1, workspaces.stream().map(Path::toString).sorted().toList()));
        if (bytes.length > MAX_BYTES) {
            throw new IOException("Workspace authority inventory exceeds its storage bound");
        }
        OwnerPrivateStateFiles.atomicReplace(authority.resolve("inventory.json"), "Workspace authority inventory", output -> output.write(
                bytes));
    }

    private static LinkedHashSet<Path> read(Path index) throws IOException {
        OwnerPrivateStateFiles.requirePrivateRegularFile(index, "Workspace authority inventory");
        if (Files.size(index) > MAX_BYTES) {
            throw new IOException("Workspace authority inventory is oversized");
        }
        try {
            State state = JSON.readValue(Files.readAllBytes(index), State.class);
            if (state.formatVersion() != 1 || state.workspaces() == null || state.workspaces().size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("Invalid workspace authority inventory schema");
            }
            LinkedHashSet<Path> paths = new LinkedHashSet<>();
            for (String value : state.workspaces()) {
                Path path = Path.of(value);
                if (!path.isAbsolute() || !path.normalize().equals(path) || !paths.add(path)) {
                    throw new IllegalArgumentException("Invalid or duplicate canonical workspace authority");
                }
            }
            return paths;
        } catch (RuntimeException invalid) {
            throw new IOException("Workspace authority inventory is invalid; admission is blocked", invalid);
        }
    }

    private static LinkedHashSet<Path> initialize(Path authority) throws IOException {
        // The caller holds the inventory lock. Persist the empty inventory before
        // any workspace lease or retained claim can be created. A missing index
        // alongside existing ownership files is corruption, not a new inventory.
        try (var files = Files.newDirectoryStream(authority, "*.lock*")) {
            for (Path path : files) {
                if (!path.getFileName().toString().equals("inventory.lock")) {
                    throw new IOException("Workspace authority inventory is missing for existing ownership files");
                }
            }
        }
        var paths = new LinkedHashSet<Path>();
        write(authority, paths);
        return paths;
    }
    private static boolean hasRetainedOccupancy(Path lock) throws IOException {
        boolean retained = ProductWorkspaceOccupancy.read(lock).isPresent()
                || ProductWorkspaceOccupancy.readOciExecution(lock).isPresent()
                || WorkspaceResourceGroup.readClaim(lock).isPresent();
        if (retained && !Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Retained workspace authority lock is missing or invalid");
        }
        return retained;
    }

    private static boolean locked(Path path, Set<Path> fence) throws IOException {
        // Do not open and close another channel to a lock already held by this
        // JVM: some OS file-lock implementations release all process locks then.
        if (fence.contains(path) || UNKNOWN_JVM_LOCKS.containsKey(path)) {
            return true;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Indexed workspace authority lock is missing or invalid");
        }
        FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        boolean close = true;
        try {
            try (FileLock acquired = channel.tryLock()) {
                return acquired == null || !acquired.isValid();
            } catch (OverlappingFileLockException held) {
                // An unrecognized in-JVM owner is absent from our fence.
                // Closing this probe channel could release its real OS lock.
                // Retain the channel and fail closed until this JVM restarts.
                retainUnknownLocalOwner(path, channel);
                close = false;
                return true;
            }
        } finally {
            if (close) {
                channel.close();
            }
        }
    }

    private record State(int formatVersion, List<String> workspaces) {}
}
