package io.github.ohyusu.longo.code.evidence;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

/**
 * Java-authoritative changed-file and optional retained unified-patch evidence.
 *
 * @param path normalized workspace-relative changed path
 * @param baselineDigest lowercase SHA-256 of the baseline, or {@code absent}
 * @param currentDigest lowercase SHA-256 of the current content, or {@code absent}
 * @param additions retained patch addition count, or {@code -1} when unavailable
 * @param deletions retained patch deletion count, or {@code -1} when unavailable
 * @param patchUri retained patch artifact URI, or an empty string when unavailable
 * @param patchDigest retained patch lowercase SHA-256, or an empty string when unavailable
 * @param patchBytes retained patch byte count, or zero when unavailable
 * @param patchAvailable whether the bounded unified patch evidence is retained
 * @param unavailableReasonCode stable product reason code when unavailable, otherwise empty
 * @param unavailableReason bounded reason when patch evidence is unavailable, otherwise empty
 */
public record CodeWorkspaceDiffEntry(String path, String baselineDigest, String currentDigest, int additions,
        int deletions, String patchUri, String patchDigest, long patchBytes, boolean patchAvailable,
        String unavailableReasonCode, String unavailableReason) {
    /**
     * Stable product reason when opening baseline content cannot be diffed.
     */
    public static final String OPENING_CONTENT_UNAVAILABLE = "code.diff-opening-content-unavailable";
    /**
     * Stable product reason when current content cannot be safely diffed.
     */
    public static final String CURRENT_CONTENT_UNAVAILABLE = "code.diff-current-content-unavailable";
    /**
     * Stable product reason when the bounded line budget is exceeded.
     */
    public static final String LINE_BUDGET_EXCEEDED = "code.diff-line-budget-exceeded";
    /**
     * Stable product reason when the patch artifact cannot be retained.
     */
    public static final String ARTIFACT_RETENTION_FAILED = "code.diff-artifact-retention-failed";
    /**
     * Stable product reason for an otherwise unavailable patch.
     */
    public static final String DIFF_UNAVAILABLE = "code.diff-unavailable";
    private static final Set<String> UNAVAILABLE_REASON_CODES = Set.of(OPENING_CONTENT_UNAVAILABLE,
            CURRENT_CONTENT_UNAVAILABLE, LINE_BUDGET_EXCEEDED, ARTIFACT_RETENTION_FAILED, DIFF_UNAVAILABLE);

    /**
     * Validates one bounded changed-file presentation fact.
     *
     * @param path normalized workspace-relative changed path
     * @param baselineDigest lowercase SHA-256 of the baseline, or {@code absent}
     * @param currentDigest lowercase SHA-256 of the current content, or {@code absent}
     * @param additions retained patch addition count, or {@code -1} when unavailable
     * @param deletions retained patch deletion count, or {@code -1} when unavailable
     * @param patchUri retained patch artifact URI, or an empty string when unavailable
     * @param patchDigest retained patch lowercase SHA-256, or an empty string when unavailable
     * @param patchBytes retained patch byte count, or zero when unavailable
     * @param patchAvailable whether the bounded unified patch evidence is retained
     * @param unavailableReasonCode stable product reason code when unavailable, otherwise empty
     * @param unavailableReason bounded reason when patch evidence is unavailable, otherwise empty
     */
    public CodeWorkspaceDiffEntry {
        path = relativePath(path);
        baselineDigest = digestOrAbsent(baselineDigest, "baselineDigest");
        currentDigest = digestOrAbsent(currentDigest, "currentDigest");
        patchUri = Objects.requireNonNull(patchUri, "patchUri");
        patchDigest = Objects.requireNonNull(patchDigest, "patchDigest");
        unavailableReasonCode = Objects.requireNonNull(unavailableReasonCode, "unavailableReasonCode");
        unavailableReason = Objects.requireNonNull(unavailableReason, "unavailableReason");
        if (baselineDigest.equals(currentDigest)) {
            throw new IllegalArgumentException("A workspace diff entry must describe a changed path");
        }
        if (patchAvailable) {
            if (additions < 0 || deletions < 0 || !patchUri.matches("artifact://[a-f0-9]{32}")
                    || !patchDigest.matches("[a-f0-9]{64}") || patchBytes < 1 || !unavailableReasonCode.isEmpty()
                    || !unavailableReason.isEmpty()) {
                throw new IllegalArgumentException("Available patch evidence is incomplete");
            }
        } else if (additions != -1 || deletions != -1 || !patchUri.isEmpty() || !patchDigest.isEmpty()
                || patchBytes != 0 || !UNAVAILABLE_REASON_CODES.contains(unavailableReasonCode)
                || unavailableReason.isBlank() || unavailableReason.length() > 256) {
            throw new IllegalArgumentException("Unavailable patch evidence has an invalid shape");
        }
    }

    @Override
    public String toString() {
        return "CodeWorkspaceDiffEntry[pathChars=" + path.length() + ", baseline=" + !baselineDigest.equals("absent")
                + ", current=" + !currentDigest.equals("absent") + ", additions=" + additions + ", deletions="
                + deletions + ", patchAvailable=" + patchAvailable + ", patchBytes=" + patchBytes + ']';
    }

    private static String digestOrAbsent(String value, String name) {
        String digest = Objects.requireNonNull(value, name);
        if (!digest.equals("absent") && !digest.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException(name + " must be lowercase SHA-256 or absent");
        }
        return digest;
    }

    private static String relativePath(String value) {
        String text = Objects.requireNonNull(value, "path");
        if (text.isBlank() || text.length() > 4_096 || text.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("path must be a portable workspace-relative path");
        }
        try {
            Path path = Path.of(text);
            if (path.isAbsolute() || path.normalize().startsWith("..")
                    || !path.normalize().toString().replace('\\', '/').equals(text)) {
                throw new IllegalArgumentException("path must be a normalized workspace-relative path");
            }
        } catch (InvalidPathException invalid) {
            throw new IllegalArgumentException("path is invalid", invalid);
        }
        return text;
    }
}
