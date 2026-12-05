package io.github.ohyusu.longo.producthost;

import java.util.Map;
import static io.github.ohyusu.longo.producthost.LongoCodeProductHost.TASK_BRIEF_REVISION_METADATA;

/**
 * Validates Host-issued task metadata for complete and incomplete Product evidence.
 */
public final class ProductTaskMetadata {
    private ProductTaskMetadata() {
    }

    public static long taskBriefRevision(Map<String, String> metadata) {
        String value = metadata.get(TASK_BRIEF_REVISION_METADATA);
        if (value == null) {
            return 0;
        }
        try {
            long revision = Long.parseLong(value);
            if (revision < 1 || revision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("Task Brief revision is outside its safe range");
            }
            return revision;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Task Brief revision metadata is invalid", invalid);
        }
    }
}
