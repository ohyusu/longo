package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.model.ModelRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Provider evidence domain over the shared exact request semantics.
 */
public final class CanonicalProviderRequestEvidence {
    private CanonicalProviderRequestEvidence() {
    }

    /**
     * Adds the structurally framed request projection to a digest.
     *
     * @param digest digest receiving the request evidence
     * @param request exact provider request to project
     */
    public static void update(MessageDigest digest, ModelRequest request) {
        Objects.requireNonNull(digest, "digest");
        Objects.requireNonNull(request, "request");
        digest.update("compileflow-provider-request-evidence/v3".getBytes(StandardCharsets.US_ASCII));
        ModelRequestProjection.update(digest, request);
    }
}
