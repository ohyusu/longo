package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Exact first-party local storage keys, format compileflow.session-storage-key/2.
 * This key is not authorization and does not migrate an existing catalog.
 * @hidden
 */
public final class SessionStorageKey {
    private SessionStorageKey() {
    }

    /**
     * Returns the exact identity's storage key without changing its UTF-16 units.
     * @param sessionId complete canonical Session identity
     * @return lowercase SHA-256, with a distinct u16- domain for malformed text
     */
    public static String of(SessionId sessionId) {
        String value = Objects.requireNonNull(sessionId, "sessionId").value();
        MessageDigest digest = sha256();
        if (!hasUnpairedSurrogate(value)) {
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        }
        for (int i = 0; i < value.length(); i++) {
            char unit = value.charAt(i);
            digest.update((byte) (unit >>> 8));
            digest.update((byte) unit);
        }
        return "u16-" + HexFormat.of().formatHex(digest.digest());
    }

    private static boolean hasUnpairedSurrogate(String value) {
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (Character.isHighSurrogate(unit)) {
                if (index + 1 == value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                    return true;
                }
                index++;
            } else if (Character.isLowSurrogate(unit)) {
                return true;
            }
        }
        return false;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }
}
