package io.github.ohyusu.longo.acp;

import java.nio.file.Path;
import java.util.Objects;

/** A client's workspace intent. Only the Host may authorize or resolve it. */
public record AcpSessionRequest(Path workingDirectory) {
    public AcpSessionRequest {
        workingDirectory = Objects.requireNonNull(workingDirectory, "workingDirectory").normalize();
        if (!workingDirectory.isAbsolute()) throw new IllegalArgumentException("An absolute working directory is required");
    }
}
