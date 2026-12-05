package io.github.ohyusu.longo.code.evidence;

import java.util.Objects;

/**
 * One integrity-checked page of opaque coding evidence.
 *
 * @param uri opaque artifact identity
 * @param digest SHA-256 of the complete retained artifact
 * @param totalBytes complete retained byte count
 * @param offset zero-based offset of this page
 * @param bytes page bytes
 * @param endOfArtifact whether this page reaches the retained artifact end
 */
public record CodeArtifactPage(String uri, String digest, long totalBytes, long offset, byte[] bytes,
        boolean endOfArtifact) {
    /**
     * Validates identity, range and immutable byte ownership.
     *
     * @param uri opaque artifact identity
     * @param digest SHA-256 of the complete retained artifact
     * @param totalBytes complete retained byte count
     * @param offset zero-based offset of this page
     * @param bytes page bytes; copied before retention
     * @param endOfArtifact whether this page reaches the retained artifact end
     */
    public CodeArtifactPage {
        uri = Objects.requireNonNull(uri, "uri");
        digest = Objects.requireNonNull(digest, "digest");
        bytes = Objects.requireNonNull(bytes, "bytes").clone();
        if (!uri.matches("artifact://[a-f0-9]{32}")) {
            throw new IllegalArgumentException("uri must contain one opaque artifact identity");
        }
        if (!digest.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("digest must be lowercase SHA-256");
        }
        if (totalBytes < 0 || offset < 0 || offset > totalBytes || bytes.length > totalBytes - offset) {
            throw new IllegalArgumentException("Invalid artifact page range");
        }
        if (endOfArtifact != (offset + bytes.length == totalBytes)) {
            throw new IllegalArgumentException("endOfArtifact must match the page boundary");
        }
    }

    /**
     * @return a defensive copy of page bytes
     */
    @Override
    public byte[] bytes() {
        return bytes.clone();
    }
}
