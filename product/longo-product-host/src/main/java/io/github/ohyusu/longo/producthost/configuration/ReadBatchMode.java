package io.github.ohyusu.longo.producthost.configuration;

import java.util.Set;

/**
 * Product-owned scheduling arm for explicitly trusted read-only tools.
 */
public enum ReadBatchMode {
    SERIAL("serial-v1", 1, Set.of()),
    PARALLEL("parallel-read-batch-v1", 4, Set.of("read_file", "read_files", "list_files", "search_files"));
    private final String id;
    private final int maxToolConcurrency;
    private final Set<String> parallelReadOnlyTools;

    ReadBatchMode(String id, int maxToolConcurrency, Set<String> parallelReadOnlyTools) {
        this.id = id;
        this.maxToolConcurrency = maxToolConcurrency;
        this.parallelReadOnlyTools = Set.copyOf(parallelReadOnlyTools);
    }

    public String id() {
        return id;
    }

    public int maxToolConcurrency() {
        return maxToolConcurrency;
    }

    public Set<String> parallelReadOnlyTools() {
        return parallelReadOnlyTools;
    }
}
