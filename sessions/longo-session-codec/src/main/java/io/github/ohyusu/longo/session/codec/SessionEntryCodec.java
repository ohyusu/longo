package io.github.ohyusu.longo.session.codec;

import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;

/**
 * Complete, bounded version-five Session entry encoding for first-party stores.
 *
 * <p>The codec does not perform I/O, publish a journal, reserve quota or establish
 * authority. Current carriers do not yet represent the entire retained content
 * domain; decoding those valid values reports an explicit capability gap.</p>
 *
 * @hidden
 */
public final class SessionEntryCodec {
    /**
     * The only retained schema understood by this codec.
     */
    public static final String SCHEMA = "compileflow-agent-session-entry/5";
    /**
     * Maximum complete entry bytes, reserving one LF from a 64 MiB journal.
     */
    public static final int MAX_ENTRY_BYTES = 67_108_863;

    private SessionEntryCodec() {
    }

    /**
     * Encodes a complete immutable entry without a trailing LF.
     *
     * <p>The returned array is newly owned by the caller. Its length plus one is
     * the logical journal charge; the caller manages aggregate and concurrent
     * quotas. All bytes are measured before allocating the output array.</p>
     *
     * @param sessionId exact journal identity included in the payload
     * @param entry complete immutable entry
     * @param maxEntryBytes complete entry cap, from zero through {@link #MAX_ENTRY_BYTES}
     * @return newly allocated strict UTF-8 JSON bytes without a record separator
     * @throws SessionEntryCodecException for invalid configuration, size or encoding failures
     */
    public static byte[] encode(SessionId sessionId, SessionEntry entry, int maxEntryBytes) {
        checkConfiguration(sessionId, entry, maxEntryBytes);
        return SessionEntryWriter.encode(sessionId, entry, maxEntryBytes);
    }

    /**
     * Decodes one complete entry and checks its exact Session identity.
     *
     * <p>The array is borrowed only during this call and must not be concurrently
     * modified. Later changes cannot affect the immutable result. All retained
     * fields are validated before Session mismatch or carrier capability checks.
     * Store projections, sequence continuity and journal uniqueness remain the
     * caller's responsibility.</p>
     *
     * @param expectedSessionId complete expected journal identity
     * @param bytes borrowed strict UTF-8 JSON bytes, normally excluding the LF separator
     * @param maxEntryBytes complete entry cap, from zero through {@link #MAX_ENTRY_BYTES}
     * @return reconstructed immutable entry
     * @throws SessionEntryCodecException for configuration, size, retained data, identity or capability failures
     */
    public static SessionEntry decode(SessionId expectedSessionId, byte[] bytes, int maxEntryBytes) {
        checkConfiguration(expectedSessionId, bytes, maxEntryBytes);
        if (bytes.length > maxEntryBytes) {
            throw new SessionEntryCodecException(SessionEntryCodecException.Reason.ENTRY_TOO_LARGE);
        }
        return SessionEntryReader.decode(expectedSessionId, bytes);
    }

    private static void checkConfiguration(Object sessionId, Object value, int limit) {
        if (sessionId == null || value == null || limit < 0 || limit > MAX_ENTRY_BYTES) {
            throw new SessionEntryCodecException(SessionEntryCodecException.Reason.INVALID_CONFIGURATION);
        }
    }
}
