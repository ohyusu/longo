package io.github.ohyusu.longo.durable.session;

import java.util.Objects;

/**
 * Exact authorized observation bytes captured or read under the Session authority.
 * @hidden
 */
public final class ObservationDocument {
    private final byte[] bytes;

    /**
     * Copies an already encoded bounded observation document.
     *
     * @param bytes exact authorized observation bytes, from 1 through 4,194,304 bytes
     */
    public ObservationDocument(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length < 1 || bytes.length > 4_194_304) {
            throw new IllegalArgumentException("Observation byte limit");
        }
        this.bytes = bytes.clone();
    }

    /**
     * @return defensive copy of the exact observation bytes
     */
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public String toString() {
        return "ObservationDocument[redacted]";
    }
}
