package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.identity.MessageId;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Derives a bounded guidance identity from the exact purpose and source identity. */
final class ContextMessageIdentity {
    private ContextMessageIdentity() {
    }

    static MessageId derived(String purpose, String identity) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ExactTextDigests.updateFramed(digest, "cfa.product-guidance/1");
            ExactTextDigests.updateFramed(digest, purpose);
            ExactTextDigests.updateFramed(digest, identity);
            return MessageId.of("product-guidance-" + HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
