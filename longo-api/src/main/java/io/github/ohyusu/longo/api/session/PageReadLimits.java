package io.github.ohyusu.longo.api.session;

/**
 * Local receive bounds for a fixed server page; exceeding either bound fails without truncating or advancing a cursor.
 */
public final class PageReadLimits {
    private final int maxItems, maxBytes;

    private PageReadLimits(int items, int bytes) {
        if (items < 1 || items > 100 || bytes < 1 || bytes > 4_194_304) {
            throw new IllegalArgumentException("Invalid page bounds");
        }
        maxItems = items;
        maxBytes = bytes;
    }

    /**
     * Sets local limits for accepting a complete server page without truncation or cursor advancement on overflow.
     *
     * @param maxItems positive item limit, at most 100
     * @param maxBytes positive receive-byte limit, at most 4,194,304
     * @return immutable page receive bounds
     */
    public static PageReadLimits of(int maxItems, int maxBytes) {
        return new PageReadLimits(maxItems, maxBytes);
    }

    /**
     * Selects the maximum supported local page bounds.
     *
     * @return bounds of 100 items and 4,194,304 bytes
     */
    public static PageReadLimits maximum() {
        return of(100, 4_194_304);
    }

    /**
     * Returns the maximum accepted number of page items.
     *
     * @return the maximum accepted number of page items
     */
    public int maxItems() {
        return maxItems;
    }

    /**
     * Returns the maximum accepted number of page bytes.
     *
     * @return the maximum accepted number of page bytes
     */
    public int maxBytes() {
        return maxBytes;
    }
}
