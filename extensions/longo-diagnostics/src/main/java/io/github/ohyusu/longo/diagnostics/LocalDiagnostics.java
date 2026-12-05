package io.github.ohyusu.longo.diagnostics;

import java.nio.ByteBuffer;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import io.github.ohyusu.longo.core.diagnostics.DiagnosticValues;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

/**
 * Explicit Host-owned runtime measurement and private local exports.
 * No automatic upload, overwrite, directory creation or permission widening occurs.
 */
public final class LocalDiagnostics {
    private LocalDiagnostics() {}

    /**
     * Measures the installed runtime before constructing the Core recorder. Unavailable or
     * oversized identity leaves sharing enabled and makes sensitive replay refuse. The measured
     * identity is a local fact assertion, not authenticated historical provenance or authorization.
     *
     * @param limits recording bounds
     * @return a new unbound recorder
     */
    public static AgentDiagnostics recording(AgentDiagnostics.Limits limits) {
        Objects.requireNonNull(limits);
        try { return AgentDiagnostics.recording(limits, ReplayRuntimeIdentity.measure()); }
        catch (IOException | RuntimeException unavailable) { return AgentDiagnostics.recording(limits); }
    }
    /**
     * Local integrity receipt; not an execution or authorization receipt.
     * @param path normalized destination
     * @param digest SHA-256 digest of the exported bytes
     * @param length number of exported bytes
     */
    public record ExportReceipt(Path path, String digest, long length) {}
    /**
     * Writes the payload-free sharing projection to a new private file.
     * @param recording explicit local recording capability
     * @param run original recorded Run
     * @param destination new file in an existing private directory
     * @return local integrity receipt
     * @throws IOException if the destination is unsafe or cannot be written
     */
    public static ExportReceipt share(AgentDiagnostics recording, RunId run, Path destination) throws IOException {
        return write(destination,recording.share(run));
    }
    /**
     * Explicitly retains unredacted inputs, responses and opaque continuation locally.
     * @param recording explicit local recording capability
     * @param run original recorded Run
     * @param destination new file in an existing private directory
     * @return local integrity receipt
     * @throws IOException if the destination is unsafe or cannot be written
     * @throws IllegalStateException if the original replay material is incomplete
     */
    public static ExportReceipt sensitiveReplay(AgentDiagnostics recording, RunId run, Path destination) throws IOException {
        return write(destination,recording.sensitiveReplay(run));
    }
    private static ExportReceipt write(Path destination,byte[] bytes) throws IOException {
        Path path=destination.toAbsolutePath().normalize(), parent=path.getParent();
        if(parent==null || !Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS) || !parent.equals(parent.toRealPath()))throw new IOException("Private destination directory required");
        Set<PosixFilePermission> permissions=Files.getPosixFilePermissions(parent,LinkOption.NOFOLLOW_LINKS);
        if(permissions.stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_")))throw new IOException("Private destination directory required");
        var mode=PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        try(FileChannel channel=FileChannel.open(path,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),mode)) {
            ByteBuffer buffer=ByteBuffer.wrap(bytes);
            while(buffer.hasRemaining())channel.write(buffer);
            channel.force(true);
        }
        return new ExportReceipt(path,DiagnosticValues.digest(bytes),bytes.length);
    }
}
