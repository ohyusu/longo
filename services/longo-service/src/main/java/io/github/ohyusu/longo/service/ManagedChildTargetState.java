package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.session.ChildTargetRef;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRuntime.ChildTargetSnapshot;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.util.*;

/**
 * Original Child target identities for one deployment-owned PREVIEW service process.
 * This material grants no permission and provides no same-OS attacker isolation or HA lease. @hidden
 */
public final class ManagedChildTargetState implements AutoCloseable {
    private static final int MAX_BYTES = 1_048_576;
    private static final String SCHEMA = "cfa.managed-child-target-state/1";
    private static final Set<String> DESCRIPTOR_FIELDS = Set.of("schema", "targetId", "transactionDomainRef",
            "parentScope", "ownerBindingRef", "createIntentRef", "profileRef", "runLimits");
    /** Initialization creates exactly one new state; restoration requires the retained original. */
    public enum Mode { INITIALIZE, RESTORE }

    private final Path path;
    private final Mode mode;
    private final SortedSet<String> ids;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final Map<String, Target> retained;
    private final byte[] original;
    private boolean published;
    private boolean closed;

    private ManagedChildTargetState(Path path, Mode mode, SortedSet<String> ids, FileChannel channel,
            FileLock lock, Map<String, Target> retained, byte[] original) {
        this.path = path; this.mode = mode; this.ids = ids; this.lockChannel = channel; this.lock = lock;
        this.retained = retained; this.original = original;
    }

    /**
     * Locks a fixed state path without creating an application or allocating a target scope.
     * The caller owns this resource until the service and its workers have closed.
     * @param file state file in an existing deployment-owned directory
     * @param mode explicit first initialization or original restoration
     * @param targetIds complete distinct configured target identity set
     * @return exclusively held typed state
     * @throws IOException if the state/lock cannot be opened with the requested semantics
     */
    public static ManagedChildTargetState open(Path file, Mode mode, Collection<String> targetIds) throws IOException {
        Objects.requireNonNull(mode, "mode"); Objects.requireNonNull(targetIds, "targetIds");
        var ids = new TreeSet<String>();
        if (targetIds.isEmpty() || targetIds.size() > 64) throw invalid();
        for (String id : targetIds) if (!ids.add(WireScalars.opaqueRef(id, "targetId"))) throw invalid();
        Path requested = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        if (requested.getFileName() == null || requested.getParent() == null) throw invalid();
        Path directory = ManagedFiles.directory(requested.getParent());
        Path path = directory.resolve(requested.getFileName());
        Path lockPath = directory.resolve(requested.getFileName() + ".lock");
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        FileLock lock = null;
        try {
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException unavailable) { throw new IOException("Child target state is already owned"); }
            if (lock == null) throw new IOException("Child target state is already owned");
            if (mode == Mode.INITIALIZE) {
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(path.toString());
                return new ManagedChildTargetState(path, mode, Collections.unmodifiableSortedSet(ids), channel,
                        lock, Map.of(), null);
            }
            byte[] original = ManagedFiles.read(path, MAX_BYTES);
            Map<String, Target> retained = decode(original, ids);
            return new ManagedChildTargetState(path, mode, Collections.unmodifiableSortedSet(ids), channel,
                    lock, retained, original);
        } catch (IOException | RuntimeException | Error failure) {
            try { if (lock != null) lock.release(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /**
     * Supplies only the original scope; the actual bound descriptor is reverified before start.
     * @param targetId one configured exact identity
     * @return absent only for explicit initialization
     */
    public synchronized Optional<ParentScopeRef> parentScope(String targetId) {
        requireOpen();
        if (!ids.contains(Objects.requireNonNull(targetId, "targetId"))) throw invalid();
        return mode == Mode.INITIALIZE ? Optional.empty() : Optional.of(retained.get(targetId).parent());
    }

    /** Same application's already-bound snapshot only; called before assemble returns to service.start. */
    synchronized void publish(Collection<ChildTargetSnapshot> actual) throws IOException {
        requireOpen();
        if (published) throw new IllegalStateException("Child target state has already been confirmed");
        Objects.requireNonNull(actual, "actual");
        if (actual.size() != ids.size()) throw invalid();
        var targets = new TreeMap<String, Target>();
        for (ChildTargetSnapshot value : actual) {
            byte[] bytes = value.descriptorBytes();
            Target target = target(value.ref(), bytes);
            if (targets.putIfAbsent(value.ref().targetId(), target) != null) throw invalid();
        }
        if (!targets.keySet().equals(ids)) throw invalid();
        byte[] encoded = encode(targets);
        if (mode == Mode.RESTORE) {
            if (!Arrays.equals(original, encoded) || !Arrays.equals(original, ManagedFiles.read(path, MAX_BYTES))) {
                throw new IOException("Bound Child targets differ from their retained original state");
            }
        } else {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(path.toString());
            Path temporary = Files.createTempFile(path.getParent(), "." + path.getFileName() + ".", ".pending");
            try {
                try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    var buffer = ByteBuffer.wrap(encoded);
                    while (buffer.hasRemaining()) output.write(buffer);
                    output.force(true);
                }
                // The process-held dedicated lock serializes participating writers. No non-atomic fallback.
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(path.toString());
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
                ManagedFiles.forceDirectory(path.getParent());
                if (!Arrays.equals(encoded, ManagedFiles.read(path, MAX_BYTES))) {
                    throw new IOException("Published Child target state could not be confirmed");
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        published = true;
    }

    private record Target(ChildTargetRef ref, ParentScopeRef parent, Map<String, Object> descriptor, byte[] bytes) {}

    private static Map<String, Target> decode(byte[] bytes, Set<String> ids) {
        Map<String, RawJsonValue> root = object(StrictJsonReader.read(bytes, MAX_BYTES).root(), Set.of("schema", "targets"));
        if (!SCHEMA.equals(text(root.get("schema"))) || !(root.get("targets") instanceof RawJsonValue.ArrayValue array)
                || array.elements().isEmpty() || array.elements().size() > 64) throw invalid();
        var targets = new TreeMap<String, Target>();
        String previous = null;
        for (RawJsonValue raw : array.elements()) {
            var value = object(raw, Set.of("targetId", "bindingRef", "descriptor"));
            String id = text(value.get("targetId"));
            if (previous != null && previous.compareTo(id) >= 0) throw invalid();
            previous = id;
            var ref = new ChildTargetRef(id, text(value.get("bindingRef")));
            Map<String, Object> descriptor = primitives(object(value.get("descriptor"), DESCRIPTOR_FIELDS));
            byte[] canonical = InternalMaterialCodec.encode(descriptor, MAX_BYTES).bytes();
            Target target = target(ref, canonical);
            if (targets.putIfAbsent(id, target) != null) throw invalid();
        }
        if (!targets.keySet().equals(ids) || !Arrays.equals(bytes, encode(targets))) throw invalid();
        return Collections.unmodifiableMap(targets);
    }

    private static Target target(ChildTargetRef ref, byte[] bytes) {
        // Snapshot validates the complete binding digest; restoration applies the same requirement.
        new ChildTargetSnapshot(ref, bytes);
        Map<String, RawJsonValue> raw = object(StrictJsonReader.read(bytes, MAX_BYTES).root(), DESCRIPTOR_FIELDS);
        if (!"cfa.pg-child-target/1".equals(text(raw.get("schema"))) || !ref.targetId().equals(text(raw.get("targetId")))) throw invalid();
        WireScalars.opaqueRef(text(raw.get("transactionDomainRef")), "transactionDomainRef");
        for (String name : List.of("ownerBindingRef", "createIntentRef", "profileRef")) WireScalars.digest(text(raw.get(name)), name);
        if (!(raw.get("runLimits") instanceof RawJsonValue.ObjectValue)) throw invalid();
        ParentScopeRef parent = ParentScopeRef.of(text(raw.get("parentScope")));
        Map<String, Object> descriptor = primitives(raw);
        if (!Arrays.equals(bytes, InternalMaterialCodec.encode(descriptor, MAX_BYTES).bytes())) throw invalid();
        return new Target(ref, parent, descriptor, bytes.clone());
    }

    private static byte[] encode(Map<String, Target> targets) {
        List<Object> values = new ArrayList<>();
        targets.forEach((id, target) -> values.add(Map.of("targetId", id, "bindingRef", target.ref().bindingRef(),
                "descriptor", target.descriptor())));
        return InternalMaterialCodec.encode(Map.of("schema", SCHEMA, "targets", values), MAX_BYTES).bytes();
    }

    private static Map<String, RawJsonValue> object(RawJsonValue raw, Set<String> fields) {
        if (!(raw instanceof RawJsonValue.ObjectValue value) || !value.members().keySet().equals(fields)) throw invalid();
        return value.members();
    }
    private static String text(RawJsonValue raw) {
        if (!(raw instanceof RawJsonValue.StringValue value)) throw invalid();
        return value.value();
    }
    private static Map<String, Object> primitives(Map<String, RawJsonValue> values) {
        var result = new LinkedHashMap<String, Object>();
        values.forEach((key, value) -> result.put(key, primitive(value)));
        return Collections.unmodifiableMap(result);
    }
    private static Object primitive(RawJsonValue raw) {
        if (raw instanceof RawJsonValue.StringValue text) return text.value();
        if (raw instanceof RawJsonValue.BooleanValue bool) return bool.value();
        if (raw instanceof RawJsonValue.ObjectValue object) return primitives(object.members());
        if (raw instanceof RawJsonValue.ArrayValue array) return array.elements().stream().map(ManagedChildTargetState::primitive).toList();
        throw invalid();
    }
    private void requireOpen() {
        if (closed || !lock.isValid()) throw new IllegalStateException("Child target state is closed");
    }
    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try { lock.release(); } finally { lockChannel.close(); }
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Exact original Child target state is required");
    }
    @Override public String toString() { return "ManagedChildTargetState[redacted]"; }
}
