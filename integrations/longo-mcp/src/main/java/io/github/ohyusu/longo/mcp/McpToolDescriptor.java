package io.github.ohyusu.longo.mcp;

import java.util.Objects;
import java.util.Optional;

/** Exact remote data selected by the Host; neither hints nor descriptions grant authority. */
public record McpToolDescriptor(String name, String description, String inputSchema,
        Optional<String> outputSchema, String digest) {
    public McpToolDescriptor {
        Objects.requireNonNull(name); Objects.requireNonNull(description); Objects.requireNonNull(inputSchema);
        Objects.requireNonNull(outputSchema); Objects.requireNonNull(digest);
        if (name.isBlank() || name.length() > 128 || description.length() > 8192
                || inputSchema.length() > 1048576 || !digest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid MCP Tool descriptor");
    }
    @Override public String toString() { return "McpToolDescriptor[name=" + name + ", digest=" + digest + "]"; }
}
