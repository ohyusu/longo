package io.github.ohyusu.longo.code.workspace;

import java.util.Arrays;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;

/**
 * One owner-private, atomic checkpoint of the original baseline and accumulated product evidence.
 */
public final class WorkspaceEvidenceCheckpoint {
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final ObjectMapper JSON = JsonMapper
        .builder(JsonFactory
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints
                .builder()
                .maxDocumentLength(MAX_BYTES)
                .maxStringLength(64 * 1024 * 1024)
                .maxNestingDepth(64)
                .build())
            .build())
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .withCoercionConfig(String.class, config -> {
            config.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail);
            config.setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
            config.setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        })
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .build();
    private final Path file;

    private WorkspaceEvidenceCheckpoint(Path directory) {
        file = directory.resolve("workspace-evidence.checkpoint");
    }

    /** Opens the existing evidence mechanism only after the Host retains the original approved W. @hidden */
    public static WorkspaceEvidence openPreparedWriter(WorkspacePaths paths, Path artifacts, FaultInjector faults)
            throws IOException {
        return open(paths, artifacts, faults);
    }

    /** Reads the original checkpoint only. Does not create evidence, recover a runner or launch a probe. @hidden */
    public static io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation observePreparedCommand(
            WorkspacePaths paths, Path artifacts,
            io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedIdentity identity) throws IOException {
        var checkpoint = new WorkspaceEvidenceCheckpoint(artifacts);
        Path marker = artifacts.resolve("workspace-evidence.initialized");
        if (!Files.exists(checkpoint.file, LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(marker, LinkOption.NOFOLLOW_LINKS))
            return new io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation(
                    identity.occurrenceDigest(), identity.preparedCallRef(), identity.commandDigest(), "ABSENT", java.util.Optional.empty(), false);
        requireMarker(marker, paths.root().toString());
        var state = checkpoint.read(paths.root().toString());
        io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation found = null;
        for (var command : state.commands()) {
            if (!(command.get("preparedCommand") instanceof Map<?, ?> retained)) continue;
            var original = io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation.read(retained);
            if (!original.occurrenceDigest().equals(identity.occurrenceDigest())) continue;
            if (!original.identity().equals(identity) || found != null)
                throw new IOException("Prepared command identity is conflicting or duplicated");
            found = original;
        }
        return found == null ? new io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation(
                identity.occurrenceDigest(), identity.preparedCallRef(), identity.commandDigest(), "ABSENT", java.util.Optional.empty(), false) : found;
    }

    static WorkspaceEvidence open(WorkspacePaths paths, Path artifacts, FaultInjector faults) throws IOException {
        return open(paths, artifacts, faults, false);
    }

    static WorkspaceEvidence open(WorkspacePaths paths, Path artifacts, FaultInjector faults, boolean restoring)
            throws IOException {
        WorkspaceEvidenceCheckpoint checkpoint = new WorkspaceEvidenceCheckpoint(artifacts);
        Path initialized = artifacts.resolve("workspace-evidence.initialized");
        boolean marker = Files.exists(initialized, LinkOption.NOFOLLOW_LINKS);
        boolean stored = Files.exists(checkpoint.file, LinkOption.NOFOLLOW_LINKS);
        if (restoring && (!marker || !stored)) {
            throw new IOException("Prepared workspace evidence is missing; recapturing a baseline is forbidden");
        }
        WorkspaceEvidence evidence;
        if (marker || stored) {
            if (!marker || !stored || !Files.isRegularFile(initialized, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException(
                        "Persistent workspace evidence is incomplete; recapturing a baseline is forbidden");
            }
            requireMarker(initialized, paths.root().toString());
            State state = checkpoint.read(paths.root().toString());
            evidence = WorkspaceEvidence.restore(state, artifacts);
        } else {
            writeNew(initialized, paths.root().toString().getBytes(StandardCharsets.UTF_8));
            syncDirectory(artifacts);
            evidence = WorkspaceEvidence.capture(paths, artifacts, faults);
            checkpoint.write(evidence.persistentState());
        }
        evidence.attachCheckpoint(checkpoint);
        return evidence;
    }

    synchronized void write(State state) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(state);
        if (payload.length > MAX_BYTES) {
            throw new IOException("Workspace evidence checkpoint exceeds its bounded storage limit");
        }
        byte[] prefix = ("compileflow-workspace-evidence-v2 " + CodeDigests.sha256(payload) + "\n")
            .getBytes(StandardCharsets.US_ASCII);
        Path temporary = Files.createTempFile(file.getParent(), ".workspace-evidence-", ".pending");
        try {
            Files.setPosixFilePermissions(temporary,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                writeAll(channel, prefix);
                writeAll(channel, payload);
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(file.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private State read(String root) throws IOException {
        byte[] bytes = readBounded(file, Math.toIntExact(MAX_BYTES + 128));
        int newline = 0;
        while (newline < bytes.length && bytes[newline] != '\n' && newline < 128) {
            newline++;
        }
        if (newline == bytes.length || newline == 128) {
            throw new IOException("Workspace evidence checkpoint header is invalid");
        }
        byte[] payload = Arrays.copyOfRange(bytes, newline + 1, bytes.length);
        if (payload.length > MAX_BYTES) {
            throw new IOException("Workspace evidence checkpoint exceeds its bounded storage limit");
        }
        String prefix = new String(bytes, 0, newline, StandardCharsets.US_ASCII);
        if (!prefix.equals("compileflow-workspace-evidence-v2 " + CodeDigests.sha256(payload))) {
            throw new IOException("Workspace evidence checkpoint checksum does not match");
        }
        try {
            var document = JSON.readTree(payload);
            // Older checkpoints never recorded exclusions or creation provenance.
            if (document instanceof tools.jackson.databind.node.ObjectNode object
                    && object.path("formatVersion").isInt() && object.path("formatVersion").intValue() == 2
                    && !object.has("creations") && !object.path("baselineTree").has("excluded")
                    && object.path("baselineTree") instanceof tools.jackson.databind.node.ObjectNode tree) {
                object.put("formatVersion", 3);
                object.putObject("creations");
                tree.putArray("excluded").add(".");
            }
            State state = JSON.treeToValue(document, State.class);
            validate(state, root);
            return state;
        } catch (RuntimeException invalid) {
            throw new IOException("Persistent workspace evidence is invalid; recapturing a baseline is forbidden",
                    invalid);
        }
    }

    private static void requireMarker(Path marker, String root) throws IOException {
        if (!Arrays.equals(readBounded(marker, 16_384), root.getBytes(StandardCharsets.UTF_8))) {
            throw new IOException("Workspace evidence marker does not match its original workspace; recapturing a baseline is forbidden");
        }
    }

    private static byte[] readBounded(Path file, int maximumBytes) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > maximumBytes) {
            throw new IOException("Invalid persistent workspace evidence file");
        }
        try (var input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximumBytes + 1);
            if (bytes.length > maximumBytes) {
                throw new IOException("Persistent workspace evidence exceeds its byte limit");
            }
            return bytes;
        }
    }

    private static void validate(State state, String root) {
        if (state.formatVersion() != 3 || state.creations() == null || state.creations().size() > 4096
                || !root.equals(state.root()) || state.baseline() == null
                || state.ownership() == null || state.baselineTree() == null || state.project() == null
                || state.baselineText() == null || state.observedFiles() == null
                || state.explicitlyChangedFiles() == null || state.commands() == null || state.patchRecovery() == null
                || state.verifiedScopePaths() == null || state.observedFiles().size() > 4096
                || state.commands().size() > 256 || state.baselineTree().fileDigests() == null
                || state.baselineTree().excluded() == null || state.baselineTree().excluded().size() > 20_001
                || state.baselineTree().fileMetadata() == null
                || !state.baselineTree().fileDigests().keySet().equals(state.baselineTree().fileMetadata().keySet())
                || state.baselineTree().files() < 0 || state.baselineTree().files() > 20_000
                || state.baselineTree().bytes() < 0
                || state.baselineTree().fileDigests().size() != state.baselineTree().files()
                || state.baselineTree().bytes() > 256L * 1024 * 1024) {
            throw new IllegalArgumentException("Invalid workspace evidence fields");
        }
        Instant.parse(state.startedAt());
        Instant.parse(state.baselineTree().capturedAt());
        state
            .baselineTree()
            .fileDigests()
            .forEach((path, digest) -> {
                relativePath(path);
                if (!digest.matches("[a-f0-9]{64}") || state.baselineTree().fileMetadata().get(path) == null) {
                    throw new IllegalArgumentException("Invalid baseline file digest or metadata");
                }
            });
        state.baselineText().forEach((path, text) -> {
            relativePath(path);
            if (!CodeDigests.sha256(text).equals(state.baselineTree().fileDigests().get(path))) {
                throw new IllegalArgumentException("Baseline display text does not match its original digest");
            }
        });
        state.explicitlyChangedFiles().forEach(WorkspaceEvidenceCheckpoint::relativePath);
        state.observedFiles().keySet().forEach(WorkspaceEvidenceCheckpoint::relativePath);
        state.ownership().tracked().forEach(WorkspaceEvidenceCheckpoint::relativePath);
        var occurrences = new java.util.HashSet<String>();
        state.commands().forEach(command -> {
            if (!command.containsKey("preparedCommand")) return;
            if (!(command.get("preparedCommand") instanceof Map<?, ?> retained))
                throw new IllegalArgumentException("Invalid prepared command record");
            var original = io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation.read(retained);
            if (original.checkpointState().equals("ABSENT") || !occurrences.add(original.occurrenceDigest()))
                throw new IllegalArgumentException("Invalid or duplicated prepared command occurrence");
        });
    }

    private static void relativePath(String value) {
        Path path = Path.of(value);
        if (value.isEmpty() || path.isAbsolute() || !path.normalize().equals(path) || value.equals("..")
                || value.startsWith("../")) {
            throw new IllegalArgumentException("Invalid evidence-relative path");
        }
    }

    private static void writeNew(Path file, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            writeAll(channel, bytes);
            channel.force(true);
        }
    }

    private static void writeAll(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void syncDirectory(Path path) throws IOException {
        try (FileChannel directory = FileChannel.open(path, StandardOpenOption.READ)) {
            directory.force(true);
        }
    }

    record State(int formatVersion, String startedAt, String root, Git baseline, Map<String, Object> project,
            Tree baselineTree, Map<String, String> baselineText, Ownership ownership, Map<String, String> observedFiles,
            List<String> explicitlyChangedFiles, List<Map<String, Object>> commands,
            List<Map<String, Object>> patchRecovery, boolean observedFilesTruncated, boolean commandsTruncated,
            String verifiedWorkspaceDigest, String verifiedCommandDigest, String verifiedKind,
            List<String> verifiedScopePaths, Map<String, String> creations) {}

    record Git(boolean repository, String head, List<String> dirtyPaths, boolean dirtyPathsTruncated, boolean dirtyKnown,
            String unavailableReason) {}

    record Tree(String digest, boolean complete, int files, long bytes, String unavailableReason, String capturedAt,
            Map<String, String> fileDigests, Map<String, WorkspaceEvidence.FileMetadata> fileMetadata, Set<String> excluded) {}

    record Ownership(boolean repository, boolean complete, List<String> tracked) {}
}
