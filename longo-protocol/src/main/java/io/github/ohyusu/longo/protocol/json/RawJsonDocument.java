package io.github.ohyusu.longo.protocol.json;

import java.util.Objects;

/**
 * A completely parsed object and its exact original transport bytes.
 *
 * <p>This is an unstable first-party implementation, not a supported extension
 * contract. Transport bytes are not canonical intent or verified material.
 * Successful syntax reading does not select a request version or authorize it.</p>
 */
public final class RawJsonDocument {
    private final RawJsonValue.ObjectValue root;
    private final byte[] bytes;

    RawJsonDocument(RawJsonValue.ObjectValue root, byte[] bytes) {
        this.root = Objects.requireNonNull(root, "root");
        this.bytes = Objects.requireNonNull(bytes, "bytes").clone();
    }

    /**
     * Returns the immutable object root.
     *
     * @return completely parsed object
     */
    public RawJsonValue.ObjectValue root() {
        return root;
    }

    /**
     * Copies the exact original UTF-8 transport bytes.
     *
     * @return independent byte copy, including original whitespace and escapes
     */
    public byte[] bytes() {
        return bytes.clone();
    }

    /**
     * Returns the exact original transport byte length.
     *
     * @return number of original bytes
     */
    public int byteLength() {
        return bytes.length;
    }

    @Override
    public String toString() {
        return "RawJsonDocument[redacted]";
    }
}
