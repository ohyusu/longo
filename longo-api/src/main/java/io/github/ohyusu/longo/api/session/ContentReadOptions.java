package io.github.ohyusu.longo.api.session;

/**
 * Explicit bounded material receive budget; it does not authorize the material or fetch its external locator.
 */
public final class ContentReadOptions {
    private final int maxBytes;

    private ContentReadOptions(int maxBytes) {
        if (maxBytes < 1 || maxBytes > 16_777_216) {
            throw new IllegalArgumentException("Invalid material byte limit");
        }
        this.maxBytes = maxBytes;
    }

    /**
     * Sets an explicit maximum for receiving one material without authorizing its disclosure.
     *
     * @param maxBytes positive receive limit, at most 16,777,216 bytes
     * @return immutable material receive budget
     */
    public static ContentReadOptions of(int maxBytes) {
        return new ContentReadOptions(maxBytes);
    }

    /**
     * Returns the maximum number of material bytes this read may receive.
     *
     * @return the maximum number of material bytes this read may receive
     */
    public int maxBytes() {
        return maxBytes;
    }
}
