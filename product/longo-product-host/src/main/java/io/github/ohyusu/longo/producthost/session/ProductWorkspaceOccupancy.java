package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.producthost.statefile.RetainedStateJson;
import java.util.ArrayList;
import java.util.List;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/**
 * Owner-scoped workspace authority shared by every Product catalog on this machine.
 * A retained admission survives the death of the process holding its OS lease.
 * It has no expiry: only the exact occurrence, after reconciliation and publication,
 * may release it. A missing Process row is not proof that this occupancy is obsolete.
 */
public final class ProductWorkspaceOccupancy {
    private static final JsonMapper JSON =
            RetainedStateJson.mapper();
    private static final int MAX_ADMISSION_BYTES = 16 * 1024 * 1024;

    private ProductWorkspaceOccupancy() {
    }

    static Path lockPath(Path workspace) throws IOException {
        return lockPath(authorityDirectory(), workspace.toRealPath());
    }

    static Path lockPath(Path authority, Path canonicalWorkspace) {
        String canonical = canonicalWorkspace.toString();
        try {
            String key = HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
            return authority.resolve(key + ".lock");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    static Path authorityDirectory() throws IOException {
        return OwnerPrivateStateFiles.privateDirectory(authorityPath(), "Product workspace ownership");
    }

    static Path existingAuthorityDirectory() throws IOException {
        return OwnerPrivateStateFiles.existingPrivateDirectory(authorityPath(), "Product workspace ownership");
    }

    private static Path authorityPath() {
        // All Longo hosts share this workspace-ownership namespace.
        return Path.of(System.getProperty("user.home"), ".longo", "workspace-ownership-v1");
    }

    /**
     * Retained admissions for one exact private catalog, including offline workspaces.
     */
    public static List<Admission> retainedForCatalog(Path catalog) throws IOException {
        List<Admission> admissions = new ArrayList<>();
        try (var files = Files.newDirectoryStream(authorityDirectory(), "*.lock.admission.json")) {
            int inspected = 0;
            for (Path path : files) {
                if (++inspected > 10_000) {
                    throw new IOException("Workspace admission inventory exceeds its bounded scan");
                }
                String name = path.getFileName().toString();
                Admission admission = read(path.resolveSibling(name.substring(0,
                        name.length() - ".admission.json".length())))
                    .orElseThrow(() -> new IOException("Workspace admission changed during inventory"));
                if (admission.catalog().equals(catalog.toRealPath())) {
                    admissions.add(admission);
                }
            }
        }
        return List.copyOf(admissions);
    }

    static Optional<Admission> read(Path lockPath) throws IOException {
        Path path = admissionPath(lockPath);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        Admission admission = readExact(path, MAX_ADMISSION_BYTES, Admission.class);
        if (!lockPath(lockPath.getParent(), admission.workspace()).equals(lockPath)) {
            throw new IOException("Workspace admission identity does not match its authority");
        }
        return Optional.of(admission);
    }

    static void retain(Path lockPath, Admission admission) throws IOException {
        Objects.requireNonNull(admission, "admission");
        if (!lockPath(admission.workspace()).equals(lockPath)) {
            throw new IllegalArgumentException("Admission belongs to another workspace");
        }
        Optional<Admission> prior = read(lockPath);
        if (prior.isPresent()) {
            if (!prior.orElseThrow().equals(admission)) {
                throw new IllegalStateException("Workspace already retains a different admission");
            }
            return;
        }
        byte[] bytes = JSON.writeValueAsBytes(admission);
        if (bytes.length > MAX_ADMISSION_BYTES) {
            throw new IllegalArgumentException("Workspace admission exceeds its retained size limit");
        }
        OwnerPrivateStateFiles.atomicCreate(admissionPath(lockPath), "Workspace admission", output -> output.write(
                bytes));
    }

    static void release(Path lockPath, UUID occurrence) throws IOException {
        Admission current = read(lockPath)
            .orElseThrow(() -> new IllegalStateException("Workspace admission is missing; release cannot be proved"));
        if (!current.occurrence().equals(occurrence)) {
            throw new IllegalStateException("Only the owning occurrence may release workspace occupancy");
        }
        Files.delete(admissionPath(lockPath));
        OwnerPrivateStateFiles.forceDirectory(lockPath.getParent());
    }

    static Optional<OciExecution> readOciExecution(Path lockPath) throws IOException {
        Path path = ociExecutionPath(lockPath);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        OciExecution execution = readExact(path, 64 * 1024, OciExecution.class);
        if (!lockPath(lockPath.getParent(), execution.workspace()).equals(lockPath)) {
            throw new IOException("OCI execution identity does not match its workspace authority");
        }
        return Optional.of(execution);
    }

    static void retainOciExecution(Path lockPath, OciExecution execution) throws IOException {
        if (!lockPath(execution.workspace()).equals(lockPath)) {
            throw new IllegalArgumentException("OCI execution belongs to another workspace");
        }
        requireExecutionDirectories(execution);
        Optional<OciExecution> prior = readOciExecution(lockPath);
        if (prior.isPresent()) {
            if (!prior.orElseThrow().equals(execution)) {
                throw new IllegalStateException("Workspace already retains a different OCI execution");
            }
            return;
        }
        byte[] bytes = JSON.writeValueAsBytes(execution);
        if (bytes.length > 64 * 1024) {
            throw new IllegalArgumentException("OCI workspace execution exceeds its retained size limit");
        }
        OwnerPrivateStateFiles.atomicCreate(ociExecutionPath(lockPath), "OCI workspace execution",
                output -> output.write(bytes));
    }

    static void reconcileOciExecution(Path lockPath) throws IOException {
        Optional<OciExecution> pending = readOciExecution(lockPath);
        if (pending.isEmpty()) {
            return;
        }
        OciExecution execution = pending.orElseThrow();
        requireExecutionDirectories(execution);
        CommandRunner.recoverOciExecutionDomains(
                execution.runtimeExecutable(), execution.workspace(), execution.artifactDirectory());
        releaseSettledOciExecution(lockPath, execution);
    }

    static void releaseSettledOciExecution(Path lockPath, OciExecution expected) throws IOException {
        if (!readOciExecution(lockPath).orElseThrow().equals(expected)) {
            throw new IllegalStateException("OCI workspace execution changed before settlement publication");
        }
        requireExecutionDirectories(expected);
        if (CommandRunner.hasPendingOciExecutionDomains(
                expected.artifactDirectory())) {
            throw new IOException("OCI execution cleanup is unconfirmed; workspace remains occupied");
        }
        Files.delete(ociExecutionPath(lockPath));
        OwnerPrivateStateFiles.forceDirectory(lockPath.getParent());
    }

    private static void requireExecutionDirectories(OciExecution execution) throws IOException {
        Path artifactDirectory = execution.artifactDirectory();
        for (Path directory : List.of(artifactDirectory, artifactDirectory.resolve("execution-home"),
                artifactDirectory.resolve("execution-tmp"), artifactDirectory.resolve("execution-control"))) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.toRealPath().equals(directory)) {
                throw new IOException("Retained OCI execution directory is missing, linked or invalid");
            }
            if (!directory.equals(artifactDirectory)) {
                OwnerPrivateStateFiles.requirePrivate(directory, "OCI execution directory");
            }
        }
    }

    private static Path ociExecutionPath(Path lockPath) {
        return lockPath.resolveSibling(lockPath.getFileName() + ".oci-execution.json");
    }

    record OciExecution(int formatVersion, Path workspace, Path runtimeExecutable, Path artifactDirectory) {
        OciExecution {
            if (formatVersion != 1) {
                throw new IllegalArgumentException("Unsupported OCI workspace execution format");
            }
            workspace = absolute(workspace);
            runtimeExecutable = absolute(runtimeExecutable);
            artifactDirectory = absolute(artifactDirectory);
            if (artifactDirectory.startsWith(workspace)) {
                throw new IllegalArgumentException("OCI execution state must remain outside the workspace");
            }
        }
    }

    private static <T> T readExact(Path path, int limit, Class<T> type) throws IOException {
        byte[] bytes = ProductStoreLifecycle.read(path, limit);
        T value = JSON.readValue(bytes, type);
        if (value == null || !java.util.Arrays.equals(bytes, JSON.writeValueAsBytes(value))) {
            throw new IOException("Invalid retained workspace authority record");
        }
        return value;
    }

    private static Path absolute(Path path) {
        Path exact = Objects.requireNonNull(path, "path");
        if (!exact.isAbsolute() || !exact.normalize().equals(exact)) {
            throw new IllegalArgumentException("Retained workspace paths must be absolute and normalized");
        }
        return exact;
    }

    private static Path admissionPath(Path lockPath) {
        return lockPath.resolveSibling(lockPath.getFileName() + ".admission.json");
    }

    /**
     * The frozen Product input and prepared Process start are one atomic retained
     * document. All paths are Host-owned; none are supplied by a model or renderer.
     */
    public record Admission(UUID occurrence, Path workspace, Path catalog, Path executionControlDirectory,
            String storageGeneration, String document) {
        public Admission {
            Objects.requireNonNull(occurrence, "occurrence");
            workspace = absolute(workspace);
            catalog = absolute(catalog);
            executionControlDirectory = absolute(executionControlDirectory);
            Objects.requireNonNull(storageGeneration, "storageGeneration");
            Objects.requireNonNull(document, "document");
            if (storageGeneration.isBlank() || storageGeneration.length() > 256 || document.isBlank()) {
                throw new IllegalArgumentException("Retained admission requires a storage generation and document");
            }
        }

    }
}
