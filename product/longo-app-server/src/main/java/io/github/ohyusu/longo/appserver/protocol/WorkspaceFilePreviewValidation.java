package io.github.ohyusu.longo.appserver.protocol;

import java.nio.charset.StandardCharsets;

/**
 * Shared bounds for both catalog-bound previews and explicit file links.
 */
final class WorkspaceFilePreviewValidation {
    private WorkspaceFilePreviewValidation() {
    }

    static void open(String path, int startLine, int maxLines, int maxBytes) {
        if (path.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException("workspace file open path is invalid");
        }
        bounds(startLine, maxLines, maxBytes);
    }

    static void bounds(int startLine, int maxLines, int maxBytes) {
        if (startLine < 1 || maxLines < 1 || maxLines > AppProtocolLimits.MAX_WORKSPACE_PREVIEW_LINES || maxBytes < 1
                || maxBytes > AppProtocolLimits.MAX_WORKSPACE_PREVIEW_BYTES) {
            throw new IllegalArgumentException("workspace preview bounds are invalid");
        }
    }

    static void result(String sha256, long totalBytes, int startLine, int endLine, int totalLines, String content) {
        if (!sha256.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("workspace preview requires a SHA-256 digest");
        }
        if (totalBytes < 0 || startLine < 1 || endLine < 0 || totalLines < 0 || endLine > totalLines
                || (endLine > 0 && endLine < startLine - 1)) {
            throw new IllegalArgumentException("workspace preview line or byte facts are invalid");
        }
        if (content.getBytes(StandardCharsets.UTF_8).length > AppProtocolLimits.MAX_WORKSPACE_PREVIEW_BYTES) {
            throw new IllegalArgumentException("workspace preview exceeds its UTF-8 byte budget");
        }
    }
}
