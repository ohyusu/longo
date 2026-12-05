package io.github.ohyusu.longo.appserver.runtime;

import static io.github.ohyusu.longo.api.identity.ExactTextDigests.updateFramed;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Exact framed digests that bind a retained input to its original task admission. */
final class TaskAdmissionDigests {
    private TaskAdmissionDigests() {
    }

    static String canonicalMetadataDigest(Map<String, String> metadata) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            metadata
                .entrySet()
                .stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    updateFramed(digest, entry.getKey());
                    updateFramed(digest, entry.getValue());
                });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    static String canonicalTaskAdmissionDigest(AppProtocol.RunStartParams params) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateFramed(digest, Integer.toString(params.prompt().version()));
            updateFramed(digest, Integer.toString(params.prompt().parts().size()));
            for (AppProtocol.ProductPromptPart part : params.prompt().parts()) {
                updateFramed(digest, part.kind().name());
                updateFramed(digest, part.text());
                updateFramed(digest, part.referenceType());
                updateFramed(digest, part.referenceId());
                updateFramed(digest, part.referenceLabel());
                updateCanonicalMap(digest, part.attributes());
            }
            updateFramed(digest, Integer.toString(params.prompt().attachments().size()));
            for (AppProtocol.ProductPromptAttachment attachment : params.prompt().attachments()) {
                updateFramed(digest, attachment.id());
                updateFramed(digest, attachment.kind());
                updateFramed(digest, attachment.label());
                updateFramed(digest, attachment.mediaType());
                updateFramed(digest, Long.toString(attachment.bytes()));
                updateFramed(digest, attachment.artifactUri());
                updateFramed(digest, attachment.preview());
            }
            updateCanonicalMap(digest, params.prompt().metadata());
            updateFramed(digest, params.intent().name());
            updateFramed(digest, params.approvalPolicy().name());
            updateFramed(digest, params.collaborationMode().name());
            // Model selection is part of the exact turn admission. Reusing an
            // input identity with another profile must not reconcile as the
            // already-committed request.
            updateFramed(digest, params.modelProfileId());
            updateCanonicalMap(digest, params.metadata());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static void updateCanonicalMap(MessageDigest digest, Map<String, String> values) {
        updateFramed(digest, Integer.toString(values.size()));
        values
            .entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> {
                updateFramed(digest, entry.getKey());
                updateFramed(digest, entry.getValue());
            });
    }

}
