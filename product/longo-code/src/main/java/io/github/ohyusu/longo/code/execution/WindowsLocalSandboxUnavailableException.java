package io.github.ohyusu.longo.code.execution;

import java.io.IOException;

/** The requested local command sandbox has no backend on the native Windows host. */
public final class WindowsLocalSandboxUnavailableException extends IOException {
    WindowsLocalSandboxUnavailableException() {
        super("The native Windows host has no local command sandbox for this task.");
    }
}
