package io.github.ohyusu.longo.core.model;

import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.model.ModelRequest;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact request binding with independent model and accounting policy authority.
 */
public final class ModelRequestIdentity {
    private ModelRequestIdentity() {
    }

    /**
     * Binds the model and accounting-policy identities to the exact request projection.
     *
     * @param modelId model identity supplying the generation capability
     * @param policyIdentity identity of the accounting policy bound to the request
     * @param request request whose projected fields are included in the binding
     * @return lowercase hexadecimal SHA-256 binding digest
     */
    public static String digest(String modelId, String policyIdentity, ModelRequest request) {
        return digest(modelId, Optional.empty(), policyIdentity, request);
    }

    /**
     * Binds the logical model ID and its optional exact execution scope.
     * Unscoped bindings retain their original projection.
     *
     * @param modelId logical model identity
     * @param executionScope optional non-secret execution binding digest
     * @param policyIdentity accounting policy identity
     * @param request exact model request
     * @return lowercase hexadecimal SHA-256 binding digest
     */
    public static String digest(String modelId, Optional<String> executionScope, String policyIdentity,
            ModelRequest request) {
        Objects.requireNonNull(executionScope, "executionScope");
        executionScope.ifPresent(scope -> {
            if (!scope.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid model execution scope");
            }
        });
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            text(digest, executionScope.isPresent() ? "cfa-model-binding-v3" : "cfa-model-binding-v2");
            text(digest, Objects.requireNonNull(modelId, "modelId"));
            executionScope.ifPresent(scope -> text(digest, scope));
            text(digest, Objects.requireNonNull(policyIdentity, "policyIdentity"));
            ModelRequestProjection.update(digest, request);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void text(MessageDigest digest, String value) {
        int length = value.length();
        digest.update((byte) (length >>> 24));
        digest.update((byte) (length >>> 16));
        digest.update((byte) (length >>> 8));
        digest.update((byte) length);
        for (int index = 0; index < length; index++) {
            char unit = value.charAt(index);
            digest.update((byte) (unit >>> 8));
            digest.update((byte) unit);
        }
    }
}
