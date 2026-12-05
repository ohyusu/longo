package io.github.ohyusu.longo.durable.session;

/**
 * Original authorized bytes; access to a digest is not access to the underlying CAS.
 * @hidden
 */
public record MaterialView(String schema, String contentRef, byte[] bytes) {
    public MaterialView {
        bytes = bytes.clone();
    }

    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public String toString() {
        return "MaterialView[redacted]";
    }
}
