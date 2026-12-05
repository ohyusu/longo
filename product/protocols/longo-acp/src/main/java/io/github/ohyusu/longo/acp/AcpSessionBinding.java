package io.github.ohyusu.longo.acp;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Connection-local projection of a common Session. This is neither a Session
 * authority nor a transcript, command ledger, retry scheduler, or resource runtime.
 */
public final class AcpSessionBinding {
    /**
     * Host-owned operations for this binding. Confirmation concerns actual local
     * operation exit and owned I/O, not a cancellable wrapper Future or remote rollback.
     * Implementations must honor the supplied bound, must tolerate repeated calls,
     * and must never close resources borrowed from another Session or the app owner.
     */
    public interface Resources {
        /** Returns true only after this original terminal Turn's owned operations have exited. */
        boolean awaitStopped(TurnResponse terminal, Duration remaining) throws Exception;
        /** Releases this binding's resources; repeated successful release is harmless. */
        void release() throws Exception;
    }

    private final SessionHandle session;
    private final Resources resources;
    private final Object lock = new Object();
    private final Object closeLock = new Object();
    private final CommandKey closeKey = key("close");
    private CompletionStage<CommandReply<CommandReceipt.SessionBoundaryTargeted>> closeExchange;
    private boolean closeSubmitted;
    private Operation active;
    private int pendingProjections;
    private boolean projectionFailed;
    private boolean closing;
    private boolean closed;

    /** The verified original creation receipt must identify this borrowed handle. */
    public AcpSessionBinding(CommandReceipt creationReceipt, SessionHandle session, Resources resources) {
        this.session = Objects.requireNonNull(session, "session");
        this.resources = Objects.requireNonNull(resources, "resources");
        if (creationReceipt.kind() != CommandReceipt.Kind.CREATE_SESSION
                || !(creationReceipt.result() instanceof CommandReceipt.SessionCreated created)
                || !created.sessionRef().equals(session.ref())) throw new IllegalArgumentException("Creation identity mismatch");
    }

    /** Returns the original full common Session identity, without interpreting opaque IDs. */
    public SessionRef sessionRef() { return session.ref(); }

    Operation reserve(List<MessageContent> input, Duration bound) {
        var request = SubmitRequest.of(List.copyOf(input), Optional.empty(), Optional.empty(),
                OptionalLong.empty(), Optional.empty());
        var operation = new Operation(request, deadline(bound));
        synchronized (lock) {
            if (closing || closed) throw failure("SESSION_CLOSING");
            if (active != null) throw failure("CONCURRENT_PROMPT");
            pendingProjections++;
            active = operation;
        }
        return operation;
    }

    PromptResult prompt(Operation operation, BiConsumer<String, String> output) {
        long end = operation.end;
        try {
            CompletionStage<CommandReply<CommandReceipt.TurnAccepted>> exchange;
            synchronized (lock) {
                if (active != operation || operation.started) throw failure("INVALID_OPERATION");
                if (closing || operation.cancelRequested || operation.notAccepted) {
                    notStarted(operation);
                    throw failure("CANCELLED_BEFORE_SUBMIT");
                }
                try { remaining(end); }
                catch (Failure expired) { notStarted(operation); throw failure("EXECUTION_NOT_STARTED"); }
                // This lock linearizes a pre-admission cancellation against the actual submit call.
                operation.started = true;
                try { exchange = session.submit(operation.request, operation.submitKey); }
                catch (RuntimeException uncertain) { exchange = null; }
            }
            CommandReceipt receipt = resolve(exchange, operation.submitKey, CommandReceipt.Kind.SUBMIT, end);
            if (!(receipt.result() instanceof CommandReceipt.TurnAccepted accepted)
                    || !accepted.turnRef().sessionRef().equals(session.ref())) throw failure("INVALID_SUBMIT_RECEIPT");
            synchronized (lock) { operation.turn = accepted.turnRef(); }
            operation.receiptReady.countDown();
            dispatchCancellation(operation);
            TurnResponse terminal = terminal(operation.turn, end);
            stopped(terminal, end);
            operation.settled = true;
            project(terminal, output, end);
            return new PromptResult(terminal, cancellationApplied(operation, terminal, end));
        } catch (Failure failed) {
            if (failed.code.equals("COMMAND_NOT_ACCEPTED")) {
                operation.notAccepted = true;
                operation.settled = true;
            }
            throw failed;
        } finally {
            operation.receiptReady.countDown();
            synchronized (lock) {
                // Native completion releases admission; an unknown original admission remains fenced.
                if (operation.settled && active == operation) active = null;
            }
        }
    }

    /** Scheduling rejection proves non-admission only for this never-dispatched reservation. */
    void notStarted(Operation operation) {
        synchronized (lock) {
            if (active == operation && !operation.started) {
                operation.notAccepted = true;
                operation.settled = true;
                operation.receiptReady.countDown();
                active = null;
            }
        }
    }

    /** Ends one registered response/error writer scope, without claiming client delivery. */
    void projected(Throwable writerFailure) {
        synchronized (lock) {
            if (writerFailure != null) projectionFailed = true;
            pendingProjections--;
            lock.notifyAll();
        }
    }

    void cancel() {
        Operation operation;
        synchronized (lock) {
            operation = active;
            if (operation == null || closed) return;
            operation.cancelRequested = true;
        }
        dispatchCancellation(operation);
    }

    /** Fences new prompt admission before a close request is scheduled. */
    void fenceClose() {
        synchronized (lock) {
            closing = true;
        }
    }

    void close(Duration bound) { close(bound, false); }

    void closeAfterResponse(Duration bound) { close(bound, true); }

    private void close(Duration bound, boolean requireQueuedResponse) {
        long end = deadline(bound);
        fenceClose();
        synchronized (closeLock) {
            Operation operation;
            synchronized (lock) {
                if (closed) return;
                operation = active;
                if (!closeSubmitted) {
                    closeSubmitted = true;
                    try { closeExchange = session.closeNewWork(closeKey); }
                    catch (RuntimeException uncertain) { /* Resolve the original key below. */ }
                }
            }
            resolve(closeExchange, closeKey, CommandReceipt.Kind.CLOSE_NEW_WORK, end);
            awaitBoundaryApplied(end);
            if (operation != null) {
                operation.cancelRequested = true;
                dispatchCancellation(operation);
                await(operation.receiptReady, end);
                if (!operation.notAccepted && operation.turn == null) {
                    CommandReceipt original = resolve(null, operation.submitKey, CommandReceipt.Kind.SUBMIT, end);
                    if (!(original.result() instanceof CommandReceipt.TurnAccepted accepted)
                            || !accepted.turnRef().sessionRef().equals(session.ref())) throw failure("INVALID_SUBMIT_RECEIPT");
                    synchronized (lock) { operation.turn = accepted.turnRef(); }
                }
                if (!operation.notAccepted) {
                    dispatchCancellation(operation);
                    stopped(terminal(operation.turn, end), end);
                }
            }
            synchronized (lock) {
                while (pendingProjections != 0) {
                    try { TimeUnit.NANOSECONDS.timedWait(lock, remaining(end)); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw failure("WAIT_INTERRUPTED");
                    }
                }
                // Direct disposal may clean up after ended writer failure; a successful wire close may not.
                if (requireQueuedResponse && projectionFailed) throw failure("RESPONSE_PROJECTION_FAILED");
            }
            try { resources.release(); }
            catch (Exception failed) { throw failure("RESOURCE_RELEASE_UNCONFIRMED"); }
            session.close();
            synchronized (lock) { closed = true; active = null; }
        }
    }

    record PromptResult(TurnResponse response, boolean cancellationApplied) {
        TurnView turn() { return response.turn(); }
    }

    private boolean cancellationApplied(Operation operation, TurnResponse terminal, long end) {
        if (!operation.cancelRequested || !operation.cancelSent.get()) return false;
        var reason = terminal.turn().progress().termination().orElseThrow();
        if (reason.reason() != TurnView.Termination.Reason.CANCELLED
                && !(reason.reason() == TurnView.Termination.Reason.FAILED
                    && reason.code().orElse("").equals("model.cancelled-outcome-unknown"))) return false;
        CommandLookup lookup = await(session.command(operation.cancelKey), end);
        if (lookup.status() != CommandLookup.Status.FOUND || !lookup.scope().equals(session.ref().scope())) return false;
        var view = lookup.commandView().orElseThrow();
        if (view.receipt().kind() != CommandReceipt.Kind.CANCEL_TURN
                || !(view.receipt().result() instanceof CommandReceipt.TurnTargeted targeted)
                || !targeted.turnRef().equals(operation.turn)) throw failure("INVALID_CANCEL_OBSERVATION");
        return view.control().isPresent()
                && view.control().orElseThrow().application().state() == ControlObservation.Application.State.APPLIED;
    }

    private void dispatchCancellation(Operation operation) {
        if (operation == null || !operation.cancelRequested || operation.turn == null
                || !operation.cancelSent.compareAndSet(false, true)) return;
        try {
            // A notification does not await or invent adoption; prompt/close observe the original Turn.
            session.cancelTurn(operation.turn, operation.cancelKey).whenComplete((ignored, failed) -> { });
        } catch (RuntimeException uncertain) {
            // No replacement key and no replay. A later terminal observation is still authoritative.
        }
    }

    private CommandReceipt resolve(CompletionStage<? extends CommandReply<?>> exchange, CommandKey key,
            CommandReceipt.Kind kind, long end) {
        if (exchange != null) {
            CommandReply<?> reply = null;
            try { reply = await(exchange, end); }
            catch (Failure uncertain) { /* Lookup is read-only and keeps the original identity. */ }
            if (reply instanceof CommandReply.Accepted<?> accepted) {
                if (!accepted.lookupRef().scope().equals(session.ref().scope())
                        || !accepted.lookupRef().key().equals(key) || accepted.receipt().kind() != kind)
                    throw failure("INVALID_COMMAND_RECEIPT");
                return accepted.receipt();
            }
            if (reply instanceof CommandReply.Rejected<?>) {
                if (!reply.lookupRef().scope().equals(session.ref().scope()) || !reply.lookupRef().key().equals(key))
                    throw failure("INVALID_COMMAND_RECEIPT");
                throw failure("COMMAND_NOT_ACCEPTED");
            }
        }
        while (true) {
            CommandLookup lookup = await(session.command(key), end);
            if (lookup.status() == CommandLookup.Status.FOUND) {
                CommandReceipt receipt = lookup.commandView().orElseThrow().receipt();
                if (!lookup.scope().equals(session.ref().scope()) || receipt.kind() != kind)
                    throw failure("INVALID_COMMAND_LOOKUP");
                return receipt;
            }
            pause(end);
        }
    }

    private void awaitBoundaryApplied(long end) {
        while (true) {
            CommandLookup lookup = await(session.command(closeKey), end);
            if (lookup.status() == CommandLookup.Status.FOUND) {
                var application = lookup.commandView().orElseThrow().control().orElseThrow().application();
                if (application.state() == ControlObservation.Application.State.APPLIED) return;
                if (application.state() == ControlObservation.Application.State.NOT_APPLIED)
                    throw failure("CLOSE_BOUNDARY_NOT_APPLIED");
            }
            pause(end);
        }
    }

    private TurnResponse terminal(TurnRef turn, long end) {
        while (true) {
            TurnResponse response = await(session.turn(turn), end);
            if (!response.turn().turnRef().equals(turn)) throw failure("WRONG_TURN_OBSERVATION");
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) return response;
            if (response.turn().progress().state() == TurnView.Progress.State.WAITING
                    || response.turn().progress().state() == TurnView.Progress.State.BLOCKED)
                throw failure("UNSUPPORTED_INTERACTION_OR_BLOCK");
            pause(end);
        }
    }

    private void stopped(TurnResponse terminal, long end) {
        try {
            if (!resources.awaitStopped(terminal, Duration.ofNanos(remaining(end))))
                throw failure("OWNED_OPERATIONS_NOT_STOPPED");
        } catch (Failure failed) { throw failed; }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw failure("WAIT_INTERRUPTED"); }
        catch (Exception failed) { throw failure("OWNED_OPERATIONS_NOT_STOPPED"); }
    }

    private void project(TurnResponse terminal, BiConsumer<String, String> output, long end) {
        var cursor = Optional.of(OutputCursor.first(terminal));
        int pages = 0;
        long bytes = 0;
        while (cursor.isPresent()) {
            if (++pages > 64) throw failure("OUTPUT_BOUND");
            OutputPage page = await(session.outputs(cursor.orElseThrow(), PageReadLimits.maximum()), end);
            for (OutputRef item : page.items()) {
                if (item.kind() != OutputRef.Kind.MESSAGE) continue;
                bytes += item.byteLength();
                if (bytes > 4_194_304) throw failure("OUTPUT_BOUND");
                PublicContent content = await(session.content(PublicMaterialRef.from(item), ContentReadOptions.of(4_194_304)), end);
                if (!(content instanceof PublicContent.Message message)) throw failure("UNSUPPORTED_OUTPUT");
                for (MessageContent part : message.content()) {
                    if (!(part instanceof MessageContent.Text text)) throw failure("UNSUPPORTED_OUTPUT");
                    if (!text.value().isEmpty()) output.accept(item.outputId(), text.value());
                }
            }
            cursor = cursor.orElseThrow().next(page);
        }
    }

    static long deadline(Duration bound) {
        Objects.requireNonNull(bound, "bound");
        if (bound.isNegative() || bound.isZero() || bound.compareTo(Duration.ofMinutes(10)) > 0)
            throw new IllegalArgumentException("Timeout must be in (0, 10 minutes]");
        return System.nanoTime() + bound.toNanos();
    }

    static long remaining(long end) {
        long value = end - System.nanoTime();
        if (value <= 0) throw failure("COMPLETION_UNCONFIRMED");
        return value;
    }

    private static <T> T await(CompletionStage<T> future, long end) {
        try { return future.toCompletableFuture().get(remaining(end), TimeUnit.NANOSECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw failure("WAIT_INTERRUPTED"); }
        catch (Exception uncertain) { throw failure("EXCHANGE_UNCONFIRMED"); }
    }

    private static void await(CountDownLatch latch, long end) {
        try { if (!latch.await(remaining(end), TimeUnit.NANOSECONDS)) throw failure("COMPLETION_UNCONFIRMED"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw failure("WAIT_INTERRUPTED"); }
    }

    private static void pause(long end) {
        try { TimeUnit.NANOSECONDS.sleep(Math.min(remaining(end), TimeUnit.MILLISECONDS.toNanos(10))); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw failure("WAIT_INTERRUPTED"); }
    }

    static CommandKey key(String kind) { return CommandKey.of("acp-" + kind + "-" + UUID.randomUUID()); }
    static Failure failure(String code) { return new Failure(code); }
    static final class Failure extends RuntimeException {
        final String code;
        Failure(String code) { super(code); this.code = code; }
    }
    static final class Operation {
        final SubmitRequest request;
        final long end;
        final CommandKey submitKey = key("submit");
        final CommandKey cancelKey = key("cancel");
        final AtomicBoolean cancelSent = new AtomicBoolean();
        final CountDownLatch receiptReady = new CountDownLatch(1);
        volatile boolean started;
        volatile boolean notAccepted;
        volatile boolean settled;
        volatile boolean cancelRequested;
        volatile TurnRef turn;

        Operation(SubmitRequest request, long end) { this.request = request; this.end = end; }
    }
}
