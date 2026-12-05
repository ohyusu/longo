package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.store.InteractiveTerminalService;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Translates the bounded terminal protocol without owning terminal processes.
 */
final class InteractiveTerminalProtocol implements AutoCloseable {
    private final Optional<InteractiveTerminalService> service;

    InteractiveTerminalProtocol(Optional<InteractiveTerminalService> service) {
        this.service = Objects.requireNonNull(service, "service");
    }

    boolean available() {
        return service.isPresent();
    }

    boolean hasActive() {
        return service.map(InteractiveTerminalService::hasActive).orElse(false);
    }

    byte[] handle(ProtocolJson.Request request) {
        Object result = switch (request.method()) {
            case "terminal/list" -> list(request);
            case "terminal/open" -> open(request);
            case "terminal/read" -> read(request);
            case "terminal/write" -> write(request);
            case "terminal/resize" -> resize(request);
            case "terminal/close" -> close(request);
            default -> throw new IllegalArgumentException("Unsupported terminal method: " + request.method());
        };
        return ProtocolJson.result(request.id(), result);
    }

    @Override
    public void close() {
        service.ifPresent(InteractiveTerminalService::close);
    }

    private AppProtocol.TerminalListResult list(ProtocolJson.Request request) {
        AppProtocol.TerminalListParams params = ProtocolJson.params(request, AppProtocol.TerminalListParams.class);
        AppProtocol.TerminalListResult result = operation(request, () -> exactService(request).list(params));
        if (result
            .terminals()
            .stream()
            .anyMatch(item -> !item.sessionId().equals(params.sessionId()))) {
            throw new IllegalStateException("CodeProductHost returned a terminal owned by another task");
        }
        return result;
    }

    private AppProtocol.TerminalOpenResult open(ProtocolJson.Request request) {
        AppProtocol.TerminalOpenParams params = ProtocolJson.params(request, AppProtocol.TerminalOpenParams.class);
        AppProtocol.TerminalOpenResult result = operation(request, () -> exactService(request).open(params));
        if (!result.terminal().sessionId().equals(params.sessionId())) {
            throw new IllegalStateException("CodeProductHost opened a terminal for another task");
        }
        return result;
    }

    private AppProtocol.TerminalReadResult read(ProtocolJson.Request request) {
        AppProtocol.TerminalReadParams params = ProtocolJson.params(request, AppProtocol.TerminalReadParams.class);
        AppProtocol.TerminalReadResult result = operation(request, () -> exactService(request).read(params));
        if (!result.terminal().terminalId().equals(params.terminalId())
                || result.output().length() > params.maxCharacters()) {
            throw new IllegalStateException("CodeProductHost returned mismatched terminal output");
        }
        return result;
    }

    private AppProtocol.TerminalWriteResult write(ProtocolJson.Request request) {
        AppProtocol.TerminalWriteParams params = ProtocolJson.params(request, AppProtocol.TerminalWriteParams.class);
        AppProtocol.TerminalWriteResult result = operation(request, () -> exactService(request).write(params));
        if (!result.terminalId().equals(params.terminalId())) {
            throw new IllegalStateException("CodeProductHost returned a mismatched terminal write receipt");
        }
        return result;
    }

    private AppProtocol.TerminalResizeResult resize(ProtocolJson.Request request) {
        AppProtocol.TerminalResizeParams params = ProtocolJson.params(request, AppProtocol.TerminalResizeParams.class);
        AppProtocol.TerminalResizeResult result = operation(request, () -> exactService(request).resize(params));
        if (!result.terminalId().equals(params.terminalId()) || result.columns() != params.columns()
                || result.rows() != params.rows()) {
            throw new IllegalStateException("CodeProductHost returned a mismatched terminal resize receipt");
        }
        return result;
    }

    private AppProtocol.TerminalCloseResult close(ProtocolJson.Request request) {
        AppProtocol.TerminalCloseParams params = ProtocolJson.params(request, AppProtocol.TerminalCloseParams.class);
        AppProtocol.TerminalCloseResult result = operation(request, () -> exactService(request).close(params));
        if (!result.terminalId().equals(params.terminalId())) {
            throw new IllegalStateException("CodeProductHost returned a mismatched terminal close receipt");
        }
        return result;
    }

    private InteractiveTerminalService exactService(ProtocolJson.Request request) {
        return service.orElseThrow(() -> failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not provide interactive terminals"));
    }

    private static <T> T operation(ProtocolJson.Request request, Supplier<T> operation) {
        try {
            return Objects.requireNonNull(operation.get(), "Interactive terminal operation returned null");
        } catch (ProtocolJson.ProtocolFailure classified) {
            throw classified;
        } catch (IllegalArgumentException invalid) {
            throw failure(request, -32602, AppProtocol.AppErrorReason.INVALID_PARAMS, invalid.getMessage());
        } catch (IllegalStateException invalidState) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE, invalidState.getMessage());
        }
    }

    private static ProtocolJson.ProtocolFailure failure(ProtocolJson.Request request, int rpcCode,
            AppProtocol.AppErrorReason reason, String message) {
        return new ProtocolJson.ProtocolFailure(rpcCode, reason, message, request.id());
    }
}
