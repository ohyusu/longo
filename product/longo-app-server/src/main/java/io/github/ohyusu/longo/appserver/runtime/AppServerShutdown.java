package io.github.ohyusu.longo.appserver.runtime;

import java.util.concurrent.locks.ReentrantLock;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;

/**
 * Serializes host shutdown with App Protocol request admission.
 */
final class AppServerShutdown {
    private final ReentrantLock admission = new ReentrantLock();
    private volatile boolean requested;

    boolean requested() {
        return requested;
    }

    void admit(Runnable request) {
        admission.lock();
        try {
            if (!requested) {
                request.run();
            }
        } finally {
            admission.unlock();
        }
    }

    boolean ifIdle(BooleanSupplier busy, InputStream input) throws IOException {
        // Do not queue a shutdown behind slow workspace I/O: it could execute
        // long after the Desktop caller has timed out and abandoned restart.
        if (!admission.tryLock()) {
            return false;
        }
        try {
            if (busy.getAsBoolean()) {
                return false;
            }
            requested = true;
            if (input != null) {
                input.close();
            }
            return true;
        } finally {
            admission.unlock();
        }
    }

    byte[] request(ProtocolJson.Request request, boolean allowed) {
        if (!allowed) {
            throw new ProtocolJson.ProtocolFailure(-32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    "Runtime cannot shut down in the current state", request.id());
        }
        ProtocolJson.params(request, AppProtocol.ShutdownParams.class);
        requested = true;
        return ProtocolJson.result(request.id(), new AppProtocol.ShutdownResult(true));
    }
}
