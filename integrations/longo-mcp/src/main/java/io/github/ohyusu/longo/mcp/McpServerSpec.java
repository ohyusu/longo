package io.github.ohyusu.longo.mcp;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Exact Host-selected application launch; construction performs no filesystem or process probes.
 * The digest identifies the server application/package, not merely its SDK. Host authorization
 * must verify that the selected executable, files and environment implement that immutable package.
 */
public record McpServerSpec(String id, List<String> command, Path directory, Map<String, String> environment,
        String applicationDigest, Duration requestTimeout, Duration closeTimeout) {
    public McpServerSpec {
        id = text(id, 128);
        command = List.copyOf(command);
        if (command.isEmpty() || command.size() > 64) throw new IllegalArgumentException("MCP argv size");
        for (String value : command) text(value, 8192);
        if (!Path.of(command.get(0)).isAbsolute()) throw new IllegalArgumentException("MCP executable must be absolute");
        directory = Objects.requireNonNull(directory, "directory").normalize();
        if (!directory.isAbsolute()) throw new IllegalArgumentException("MCP cwd must be absolute");
        environment = Map.copyOf(environment);
        if (environment.size() > 64) throw new IllegalArgumentException("MCP environment size");
        environment.forEach((key, value) -> {
            text(key, 128);
            if (key.contains("=")) throw new IllegalArgumentException("MCP environment key");
            if (value == null || value.length() > 8192 || value.indexOf(0) >= 0)
                throw new IllegalArgumentException("MCP environment value");
        });
        if (!Objects.requireNonNull(applicationDigest).matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("MCP application digest");
        bounded(requestTimeout, Duration.ofMinutes(5));
        bounded(closeTimeout, Duration.ofSeconds(30));
    }
    private static String text(String value, int bound) {
        if (value == null || value.isBlank() || value.length() > bound || value.indexOf(0) >= 0)
            throw new IllegalArgumentException("Invalid MCP launch field");
        return value;
    }
    private static void bounded(Duration value, Duration max) {
        if (value == null || value.isZero() || value.isNegative() || value.compareTo(max) > 0)
            throw new IllegalArgumentException("Invalid MCP timeout");
    }
    @Override public String toString() {
        return "McpServerSpec[id=" + id + ", applicationDigest=" + applicationDigest + "]";
    }
}
