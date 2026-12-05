package io.github.ohyusu.longo.code.execution;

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
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Write-ahead identity of one OCI command domain. The control directory must not
 * be writable by the workload. A durable workspace owner retains this directory
 * until reconciliation succeeds; this record is not itself a workspace lease.
 */
final class OciExecutionDomain {
    private static final String VERSION = "longo-oci-domain-v1";
    static final String NAME_PREFIX = "longo-agent-";
    private static final Pattern NAME = Pattern.compile(NAME_PREFIX + "[a-f0-9]{32}");
    private static final Pattern ID = Pattern.compile("[a-f0-9]{64}");
    private final Path path;
    private final String name;
    private final String binding;
    private final String environmentFile;
    private String containerId;
    private String phase;

    private OciExecutionDomain(Path path, String name, String binding, String containerId, String environmentFile,
            String phase) {
        this.path = path;
        this.name = name;
        this.binding = binding;
        this.containerId = containerId;
        this.environmentFile = environmentFile;
        this.phase = phase;
    }

    static OciExecutionDomain prepare(Path directory, String name, String binding, Path environmentFile)
            throws IOException {
        OciExecutionDomain domain = new OciExecutionDomain(directory.resolve(name + ".domain"), name, binding, "",
                environmentFile.getFileName().toString(), "ALLOCATED");
        if (Files.exists(domain.path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("OCI execution domain identity already exists");
        }
        domain.persist();
        return domain;
    }

    static OciExecutionDomain read(Path path, String expectedBinding) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 512) {
            throw new IOException("Invalid OCI execution domain record");
        }
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.size() != 6 || !VERSION.equals(lines.get(0)) || !NAME.matcher(lines.get(1)).matches()
                || !expectedBinding.equals(lines.get(2))
                || (!lines.get(3).isEmpty() && !ID.matcher(lines.get(3)).matches())
                || !path.getFileName().toString().equals(lines.get(1) + ".domain")
                || !lines.get(4).matches("container-environment-[a-zA-Z0-9]+\\.list")
                || !Set.of("ALLOCATED", "CREATED", "STARTING", "EMPTY").contains(lines.get(5))
                || (lines.get(3).isEmpty() != lines.get(5).equals("ALLOCATED"))) {
            throw new IOException("OCI execution domain record or pinned runtime binding does not match");
        }
        return new OciExecutionDomain(path, lines.get(1), lines.get(2), lines.get(3), lines.get(4), lines.get(5));
    }

    String name() {
        return name;
    }

    String containerId() {
        return containerId;
    }

    synchronized void created(String id) throws IOException {
        if (!ID.matcher(id).matches() || (!containerId.isEmpty() && !containerId.equals(id))) {
            throw new IOException("OCI execution domain returned an invalid or changed container identifier");
        }
        containerId = id;
        phase = "CREATED";
        persist();
    }

    synchronized void starting() throws IOException {
        phase = "STARTING";
        persist();
    }

    synchronized boolean requiresExitReceipt() {
        return phase.equals("STARTING");
    }

    synchronized void emptied() throws IOException {
        phase = "EMPTY";
        persist();
    }

    synchronized void removalRacedWithStart() throws IOException {
        phase = "STARTING";
        persist();
    }

    synchronized void removed() throws IOException {
        Files.deleteIfExists(path.getParent().resolve(environmentFile));
        Files.deleteIfExists(path);
        syncDirectory(path.getParent());
    }

    static Path prepareProbe(Path directory, String occurrence, String binding) throws IOException {
        Path marker = directory.resolve("binding-" + occurrence + ".probe");
        try (FileChannel channel = FileChannel.open(marker, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            Files.setPosixFilePermissions(marker,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(binding + "\n" + occurrence + "\n");
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        syncDirectory(directory);
        return marker;
    }

    static void recoverProbes(Path directory, Path workspace, String binding) throws IOException {
        try (var files = Files.list(directory)) {
            for (Path marker : files
                .filter(path -> path.getFileName().toString().endsWith(".probe"))
                .toList()) {
                if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 128) {
                    throw new IOException("Invalid OCI workspace probe ownership record");
                }
                List<String> values = Files.readAllLines(marker);
                if (values.size() != 2 || !binding.equals(values.get(0)) || !values.get(1).matches("[a-f0-9]{32}")
                        || !marker.getFileName().toString().equals("binding-" + values.get(1) + ".probe")) {
                    throw new IOException("OCI workspace probe ownership binding does not match");
                }
                String occurrence = values.get(1);
                String earlierPrefix = ".compileflow-agent-bind-proof-" + occurrence;
                if (!Files.notExists(workspace.resolve(earlierPrefix + ".in"), LinkOption.NOFOLLOW_LINKS)
                        || !Files.notExists(workspace.resolve(earlierPrefix + ".out"), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("OCI workspace probe requires recovery with its original version");
                }
                removeProbe(marker, workspace, occurrence);
            }
        }
    }

    static void removeProbe(Path marker, Path workspace, String occurrence) throws IOException {
        removeProbeFiles(marker, workspace, ".longo-bind-proof-" + occurrence);
    }

    private static void removeProbeFiles(Path marker, Path workspace, String prefix) throws IOException {
        for (String extension : List.of(".in", ".out")) {
            Path file = workspace.resolve(prefix + extension);
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Invalid OCI workspace probe file");
            }
        }
        Files.deleteIfExists(workspace.resolve(prefix + ".out"));
        Files.deleteIfExists(workspace.resolve(prefix + ".in"));
        Files.deleteIfExists(marker);
        syncDirectory(marker.getParent());
    }

    private void persist() throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".domain-", ".pending");
        try {
            Files.setPosixFilePermissions(temporary,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            byte[] bytes = (VERSION + "\n" + name + "\n" + binding + "\n" + containerId + "\n" + environmentFile + "\n"
                    + phase + "\n")
                .getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(path.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
