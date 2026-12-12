package io.github.ohyusu.longo.code.evidence;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Integrity-bound workspace state carried into one explicit delivery-recovery run.
 *
 * <p>The original map preserves the pre-change meaning of every outstanding path. The expected
 * map and workspace digest bind admission to the exact tree that produced the partial delivery.
 * The optional display text can contain source material and therefore must remain in owner-private
 * storage outside the repository; a host must never synthesize it from client input.</p>
 *
 * @param originalFiles original SHA-256 or {@code absent} by outstanding path
 * @param expectedFiles current SHA-256 or {@code absent} by the same paths
 * @param originalDisplayTexts bounded original UTF-8 text retained only when
 *        it is safe to render an exact cumulative Diff
 * @param originalModes original regular-file mode, or absent only for a proven task creation
 * @param expectedModes regular-file mode expected at undo, or absent after deletion
 * @param expectedWorkspaceDigest complete workspace-tree SHA-256 at publication
 */
public record CodeDeliveryRecoveryState(Map<String, String> originalFiles, Map<String, String> expectedFiles,
        Map<String, String> originalDisplayTexts, String expectedWorkspaceDigest,
        Map<String, String> originalModes, Map<String, String> expectedModes) {

    /** Legacy evidence is readable but cannot authorize destructive restoration. */
    public CodeDeliveryRecoveryState(Map<String, String> originalFiles, Map<String, String> expectedFiles,
            Map<String, String> originalDisplayTexts, String expectedWorkspaceDigest) {
        this(originalFiles, expectedFiles, originalDisplayTexts, expectedWorkspaceDigest, Map.of(), Map.of());
    }

    public boolean hasRestorationProof() {
        return originalModes.keySet().equals(originalFiles.keySet())
                && expectedModes.keySet().equals(expectedFiles.keySet());
    }

    private static Map<String, String> modes(Map<String, String> source, Map<String, String> files) {
        source.forEach((path, mode) -> {
            if (!files.containsKey(path) || mode.equals("absent") != files.get(path).equals("absent")
                    || (!mode.equals("absent") && !mode.equals("UNSUPPORTED")
                        && !java.nio.file.attribute.PosixFilePermissions.toString(
                                java.nio.file.attribute.PosixFilePermissions.fromString(mode)).equals(mode))) {
                throw new IllegalArgumentException("Inconsistent recovery mode");
            }
        });
        return Map.copyOf(source);
    }

    /**
     * Maximum number of exact path facts retained by workspace evidence.
     */
    public static final int MAX_FILES = 4_096;
    /**
     * Maximum aggregate UTF-8 source text retained by one checkpoint.
     */
    public static final int MAX_DISPLAY_TEXT_BYTES = 4 * 1_024 * 1_024;

    public CodeDeliveryRecoveryState(Map<String, String> originalFiles, Map<String, String> expectedFiles,
            String expectedWorkspaceDigest) {
        this(originalFiles, expectedFiles, Map.of(), expectedWorkspaceDigest);
    }

    /** Composes an opening checkpoint with the current task's exact recovery facts. */
    public static Optional<CodeDeliveryRecoveryState> merge(
            Optional<CodeDeliveryRecoveryState> openingRecovery, Optional<CodeDeliveryRecoveryState> taskLocal) {
        if (openingRecovery.isEmpty()) {
            return taskLocal;
        }
        if (taskLocal.isEmpty()) {
            return openingRecovery;
        }
        CodeDeliveryRecoveryState opening = openingRecovery.orElseThrow();
        CodeDeliveryRecoveryState local = taskLocal.orElseThrow();
        LinkedHashMap<String, String> originals = new LinkedHashMap<>(opening.originalFiles());
        local.originalFiles().forEach(originals::putIfAbsent);
        LinkedHashMap<String, String> expected = new LinkedHashMap<>(opening.expectedFiles());
        expected.putAll(local.expectedFiles());
        originals
            .entrySet()
            .removeIf(entry -> entry.getValue().equals(expected.get(entry.getKey())));
        expected.keySet().retainAll(originals.keySet());
        if (originals.isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> originalTexts = mergeDisplayTexts(opening.originalDisplayTexts(),
                local.originalDisplayTexts(), originals);
        Map<String, String> originalModes = new LinkedHashMap<>(local.originalModes());
        opening.originalFiles().keySet().forEach(originalModes::remove);
        originalModes.putAll(opening.originalModes());
        originalModes.keySet().retainAll(originals.keySet());
        Map<String, String> expectedModes = new LinkedHashMap<>(opening.expectedModes());
        local.expectedFiles().keySet().forEach(expectedModes::remove);
        expectedModes.putAll(local.expectedModes());
        expectedModes.keySet().retainAll(expected.keySet());
        return Optional.of(new CodeDeliveryRecoveryState(originals, expected, originalTexts,
                local.expectedWorkspaceDigest(), originalModes, expectedModes));
    }

    /**
     * Merges two already trusted text subsets with primary precedence while
     * preserving the aggregate checkpoint bound.
     */
    public static Map<String, String> mergeDisplayTexts(Map<String, String> primary, Map<String, String> secondary,
            Map<String, String> retainedOriginalFiles) {
        Objects.requireNonNull(primary, "primary");
        Objects.requireNonNull(secondary, "secondary");
        Objects.requireNonNull(retainedOriginalFiles, "retainedOriginalFiles");
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        int totalBytes = appendDisplayTexts(result, new TreeMap<>(primary), retainedOriginalFiles, 0);
        appendDisplayTexts(result, new TreeMap<>(secondary), retainedOriginalFiles, totalBytes);
        return Map.copyOf(result);
    }

    private static int appendDisplayTexts(LinkedHashMap<String, String> result, Map<String, String> source,
            Map<String, String> retainedOriginalFiles, int openingBytes) {
        int totalBytes = openingBytes;
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String originalDigest = retainedOriginalFiles.get(entry.getKey());
            if (result.containsKey(entry.getKey()) || originalDigest == null || originalDigest.equals("absent")) {
                continue;
            }
            byte[] displayBytes =
                    Objects.requireNonNull(entry.getValue(), "display text value").getBytes(StandardCharsets.UTF_8);
            if (!CodeDigests.sha256(displayBytes).equals(originalDigest)) {
                continue;
            }
            int bytes = displayBytes.length;
            if (bytes > MAX_DISPLAY_TEXT_BYTES - totalBytes) {
                continue;
            }
            totalBytes += bytes;
            result.put(entry.getKey(), entry.getValue());
        }
        return totalBytes;
    }

    /**
     * Validates and freezes one recovery state.
     *
     * @param originalFiles original SHA-256 or {@code absent} by path
     * @param expectedFiles expected SHA-256 or {@code absent} by path
     * @param expectedWorkspaceDigest complete expected workspace SHA-256
     */
    public CodeDeliveryRecoveryState {
        originalFiles = validatedFiles(originalFiles, "originalFiles");
        expectedFiles = validatedFiles(expectedFiles, "expectedFiles");
        originalModes = modes(originalModes, originalFiles);
        expectedModes = modes(expectedModes, expectedFiles);
        originalDisplayTexts = validatedDisplayTexts(originalDisplayTexts, originalFiles);
        expectedWorkspaceDigest = Objects.requireNonNull(expectedWorkspaceDigest, "expectedWorkspaceDigest");
        if (originalFiles.isEmpty() || !originalFiles.keySet().equals(expectedFiles.keySet())) {
            throw new IllegalArgumentException(
                    "delivery recovery requires the same non-empty original and expected paths");
        }
        if (!isSha256(expectedWorkspaceDigest)) {
            throw new IllegalArgumentException("expectedWorkspaceDigest must be lowercase SHA-256");
        }
        Map<String, String> exactExpectedFiles = expectedFiles;
        originalFiles.forEach((path, original) -> {
            if (original.equals(exactExpectedFiles.get(path))) {
                throw new IllegalArgumentException("delivery recovery paths must remain changed: " + path);
            }
        });
    }

    private static Map<String, String> validatedDisplayTexts(Map<String, String> source,
            Map<String, String> originalFiles) {
        Objects.requireNonNull(source, "originalDisplayTexts");
        if (!originalFiles.keySet().containsAll(source.keySet())) {
            throw new IllegalArgumentException("originalDisplayTexts must belong to originalFiles");
        }
        int totalBytes = 0;
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String text = Objects.requireNonNull(entry.getValue(), "originalDisplayTexts value");
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            totalBytes = Math.addExact(totalBytes, bytes.length);
            if (totalBytes > MAX_DISPLAY_TEXT_BYTES
                    || !CodeDigests.sha256(bytes).equals(originalFiles.get(entry.getKey()))) {
                throw new IllegalArgumentException("originalDisplayTexts exceed their bound or digest");
            }
            result.put(entry.getKey(), text);
        }
        return Map.copyOf(result);
    }

    private static Map<String, String> validatedFiles(Map<String, String> source, String label) {
        Objects.requireNonNull(source, label);
        if (source.size() > MAX_FILES) {
            throw new IllegalArgumentException(label + " exceeds the bounded recovery path limit");
        }
        // ChangeSet owns the public path/digest validation contract used by product outcomes.
        Map<String, String> validated = new CodeRunOutcome.ChangeSet(new LinkedHashMap<>(source), false).files();
        if (validated.size() > MAX_FILES) {
            throw new IllegalArgumentException(label + " exceeds the bounded recovery path limit");
        }
        return Map.copyOf(validated);
    }

    private static boolean isSha256(String value) {
        return value.length() == 64
                && value
                    .chars()
                    .allMatch(character -> character >= '0' && character <= '9' || character >= 'a' && character <= 'f');
    }
}
