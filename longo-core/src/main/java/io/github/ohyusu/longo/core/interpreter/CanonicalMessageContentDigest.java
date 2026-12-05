package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Internal v2 audit evidence for ordered Provider content, including exact malformed text.
 * The version and digest identify this frame; it is not a public material or authority key.
 */
final class CanonicalMessageContentDigest {
    private static final String DIGEST_VERSION = "compileflow.message-content.v2";
    private static final int MAX_CONTENT_PARTS = 256;

    private CanonicalMessageContentDigest() {
    }

    static Evidence capture(List<MessageContent> content) {
        Objects.requireNonNull(content, "content");
        int suppliedParts = content.size();
        if (suppliedParts < 0 || suppliedParts > MAX_CONTENT_PARTS) {
            throw new IllegalArgumentException("content must contain at most 256 parts");
        }
        List<MessageContent> exact = List.copyOf(content);
        if (exact.size() > MAX_CONTENT_PARTS) {
            throw new IllegalArgumentException("content must contain at most 256 parts");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateText(digest, DIGEST_VERSION);
            updateText(digest, Integer.toString(exact.size()));
            long textCharacters = 0;
            int resources = 0;
            for (MessageContent part : exact) {
                if (part instanceof MessageContent.Text text) {
                    updateText(digest, "text");
                    updateText(digest, text.value());
                    textCharacters = Math.addExact(textCharacters, text.value().length());
                    continue;
                }
                resources++;
                updateText(digest, "resource");
                ResourceDescriptor descriptor = ((MessageContent.Resource) part).descriptor();
                updateText(digest, descriptor.mediaType());
                updateOptionalText(digest, descriptor.name());
                if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
                    updateText(digest, "embedded");
                    updateBytes(digest, embedded.data());
                } else if (descriptor instanceof ResourceDescriptor.Reference reference) {
                    updateText(digest, "reference");
                    updateText(digest, reference.uri().toString());
                    updateOptionalText(digest, reference.expiresAt().map(Instant::toString));
                } else {
                    ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) descriptor;
                    updateText(digest, "provider-owned");
                    updateText(digest, provider.providerId());
                    updateText(digest, provider.resourceId());
                }
            }
            return new Evidence(DIGEST_VERSION, HexFormat.of().formatHex(digest.digest()), exact.size(), textCharacters,
                    resources);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static void updateText(MessageDigest digest, String value) {
        ExactTextDigests.updateFramed(digest, value);
    }

    private static void updateOptionalText(MessageDigest digest, Optional<String> value) {
        updateText(digest, value.isPresent() ? "present" : "absent");
        value.ifPresent(text -> updateText(digest, text));
    }

    private static void updateBytes(MessageDigest digest, byte[] bytes) {
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    /**
     * Internal, non-disclosing evidence. Text characters count UTF-16 units, excluding resources.
     *
     * @param digestVersion exact content frame version
     * @param sha256 lowercase SHA-256 of the complete frame
     * @param parts number of ordered content parts
     * @param textCharacters number of UTF-16 units in text parts
     * @param resources number of resource occurrences
     */
    record Evidence(String digestVersion, String sha256, int parts, long textCharacters, int resources) {
        Evidence {
            if (!DIGEST_VERSION.equals(digestVersion)) {
                throw new IllegalArgumentException("content digest version must be compileflow.message-content.v2");
            }
            Objects.requireNonNull(sha256, "sha256");
            if (!sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("sha256 must be one lowercase SHA-256 value");
            }
            if (parts < 0 || parts > MAX_CONTENT_PARTS || textCharacters < 0 || resources < 0 || resources > parts) {
                throw new IllegalArgumentException("content evidence counts are inconsistent");
            }
        }
    }
}
