package io.github.ohyusu.longo.example.managed;

import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Public-client example for the installed READ application. Caller-supplied keys survive process restarts.
 * Redirect stdout to retain the original lookup identities before commands are sent. Re-running with the
 * same keys and text replays the same intent; never substitute a new key after an unconfirmed exchange.
 */
public final class ManagedClientExample {
    private ManagedClientExample() {
    }

    /**
     * Arguments: endpoint, token environment-variable name, issuer, subject, HUMAN|SERVICE,
     * create key, submit key, text. No token is accepted on the command line.
     */
    public static void main(String[] args) {
        int status;
        Trace trace = new Trace();
        try {
            status = run(args, trace);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            event(Map.of("event", "LOCAL_WAIT_INTERRUPTED", "executionCancelled", false));
            status = 2;
        } catch (Exception failure) {
            // SDK, transport and authentication exceptions may contain sensitive diagnostics.
            failure(trace, failure);
            status = 1;
        }
        if (status != 0) {
            System.exit(status);
        }
    }

    static int run(String[] args) throws Exception {
        return run(args, new Trace());
    }

    private static int run(String[] args, Trace trace) throws Exception {
        if (args.length != 8) {
            System.err.println(
                    "Usage: ManagedClientExample <endpoint> <token-env> <issuer> <subject> <HUMAN|SERVICE> <create-key> <submit-key> <text>");
            return 1;
        }
        String credentialEnvironment = args[1];
        if (!credentialEnvironment.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")) {
            throw new IllegalArgumentException("Invalid credential environment name");
        }
        ClientOptions.ActorKind kind = ClientOptions.ActorKind.valueOf(args[4]);
        var actor =
                new CommandIntentInput.IntentActor(args[2], args[3], CommandIntentInput.ActorKind.valueOf(kind.name()));
        CommandKey createKey = CommandKey.of(args[5]);
        CommandKey submitKey = CommandKey.of(args[6]);
        ClientOptions options = ClientOptions.of(URI.create(args[0]), () -> System.getenv(credentialEnvironment),
                args[2], args[3], kind, Duration.ofSeconds(15), 4_194_304, 16_777_216);
        try (AgentClient client = AgentClient.open(options)) {
            trace.stage = Stage.CREATION_SCOPE;
            ParentScopeRef scope = ParentScopeRef.of(await(client.creationScope()).scope());
            CommandLookupRef creation = client.creationLookup(scope, createKey);
            lookupEvent("CREATE_LOOKUP", creation);
            var createIntent = new CommandIntentInput.CreateSession(scope.value(), actor,
                    new CommandIntentInput.CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()),
                    Optional.empty());
            trace.stage = Stage.CREATE_COMMAND;
            CommandReply<CommandReceipt.SessionCreated> created =
                    await(client.createSession(scope, CreateSessionRequest.defaults(), createKey));
            CommandReceipt createReceipt = receipt(created, CommandReceipt.Kind.CREATE_SESSION,
                    CommandIntentCodec.encode(createIntent).digest(), () -> client.creationCommand(creation), trace);
            if (createReceipt == null) {
                return 2;
            }
            SessionRef sessionRef = ((CommandReceipt.SessionCreated) createReceipt.result()).sessionRef();
            event(Map.of("event", "SESSION_ACCEPTED", "scope", sessionRef.scope(), "sessionId", sessionRef.sessionId()));
            try (SessionHandle session = client.session(sessionRef)) {
                CommandLookupRef submission = CommandLookupRef.of(sessionRef.scope(), submitKey);
                lookupEvent("SUBMIT_LOOKUP", submission);
                SubmitRequest submit = SubmitRequest.text(args[7]);
                var submitIntent = new CommandIntentInput.Submit(sessionRef, actor,
                        new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(submit.content(),
                                        Optional.empty()), Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.empty());
                trace.stage = Stage.SUBMIT_COMMAND;
                CommandReply<CommandReceipt.TurnAccepted> accepted = await(session.submit(submit, submitKey));
                CommandReceipt submitReceipt = receipt(accepted, CommandReceipt.Kind.SUBMIT,
                        CommandIntentCodec.encode(submitIntent).digest(), () -> session.command(submitKey), trace);
                if (submitReceipt == null) {
                    return 2;
                }
                TurnRef turn = ((CommandReceipt.TurnAccepted) submitReceipt.result()).turnRef();
                event(Map.of("event", "TURN_ACCEPTED", "scope", turn.sessionRef().scope(), "sessionId",
                        turn.sessionRef().sessionId(), "turnId", turn.turnId()));
                long until = System.nanoTime() + Duration.ofMinutes(2).toNanos();
                TurnResponse observed;
                do {
                    trace.stage = Stage.TURN_READ;
                    observed = await(session.turn(turn));
                    trace.stage = Stage.TURN_CLASSIFY;
                    TurnView.Progress.State state = observed.turn().progress().state();
                    if (state == TurnView.Progress.State.TERMINAL || state == TurnView.Progress.State.WAITING
                            || state == TurnView.Progress.State.BLOCKED) {
                        break;
                    }
                    // Poll at a bounded cadence; ordinary Turn reads do not reserve explicit Session snapshot slots.
                    Thread.sleep(2000);
                } while (System.nanoTime() < until);
                emitOutputs(session, observed, trace);
                trace.stage = Stage.TURN_SUMMARY;
                TurnView view = observed.turn();
                String termination = view
                    .progress()
                    .termination()
                    .map(value -> value.reason().name())
                    .orElse("NONE");
                event(Map.of("event", "TURN_OBSERVED", "progress", view.progress().state().name(), "termination",
                        termination, "effectCoverage", view.effects().coverage().name(), "knownApplied",
                        Long.toString(view.effects().knownApplied()), "unknownEffects",
                        Long.toString(view.effects().unknown()), "pendingEffects",
                        Long.toString(view.effects().pending()), "executionCancelled", false));
                return termination.equals("COMPLETED") ? 0 : 2;
            }
        }
    }

    private static CommandReceipt receipt(CommandReply<?> reply, CommandReceipt.Kind kind, String expectedIntent,
            Lookup lookup, Trace trace) throws Exception {
        if (reply instanceof CommandReply.Accepted<?> accepted) {
            return accepted.receipt();
        }
        if (reply instanceof CommandReply.Rejected<?> rejected) {
            event(Map.of("event", "COMMAND_REJECTED", "code", rejected.error().code(), "admissionKnowledge",
                    rejected.error().admissionKnowledge().name()));
            return null;
        }
        // This is a read of the original key, never an implicit resend or a lookup of current policy.
        trace.stage = Stage.ORIGINAL_RECEIPT_READ;
        CommandLookup found = await(lookup.read());
        if (found.status() != CommandLookup.Status.FOUND) {
            event(Map.of("event", "ACCEPTANCE_UNCONFIRMED", "lookupStatus", found.status().name(), "safeToUseNewKey",
                    false));
            return null;
        }
        CommandReceipt receipt = found.commandView().orElseThrow().receipt();
        if (receipt.kind() != kind || !receipt.commandRef().scope().equals(reply.lookupRef().scope())
                || !receipt.intentFingerprint().version().equals(CommandIntentCodec.INTENT_VERSION)
                || !receipt.intentFingerprint().digest().equals(expectedIntent)) {
            event(Map.of("event", "ORIGINAL_KEY_INTENT_MISMATCH", "safeToUseNewKey", false));
            return null;
        }
        event(Map.of("event", "ORIGINAL_RECEIPT_RECOVERED", "kind", receipt.kind().name()));
        return receipt;
    }

    private static void emitOutputs(SessionHandle session, TurnResponse response, Trace trace) throws Exception {
        trace.stage = Stage.OUTPUT_CURSOR;
        Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(response));
        int pages = 0;
        while (cursor.isPresent()) {
            if (++pages > 100) {
                throw new IllegalStateException("Example output page budget exceeded");
            }
            OutputCursor current = cursor.orElseThrow();
            trace.stage = Stage.OUTPUT_PAGE;
            OutputPage page = await(session.outputs(current, PageReadLimits.maximum()));
            for (OutputRef output : page.items()) {
                trace.stage = Stage.OUTPUT_CONTENT;
                PublicContent content =
                        await(session.content(PublicMaterialRef.from(output), ContentReadOptions.of(16_777_216)));
                trace.stage = Stage.OUTPUT_PRINT;
                if (content instanceof PublicContent.Message message) {
                    for (MessageContent part : message.content()) {
                        if (part instanceof MessageContent.Text text) {
                            event(Map.of("event", "MESSAGE", "outputId", output.outputId(), "text", text.value()));
                        }
                    }
                } else if (content instanceof PublicContent.ToolResult result) {
                    event(Map.of("event", "TOOL_RESULT", "outputId", output.outputId(), "structuredJson",
                            result.payload().structuredJson().orElse("")));
                } else {
                    event(Map.of("event", "OUTPUT_REFERENCE", "kind", output.kind().name(), "contentRef",
                            output.contentRef()));
                }
            }
            cursor = current.next(page);
        }
    }

    private static void lookupEvent(String event, CommandLookupRef lookup) {
        event(Map.of("event", event, "scope", lookup.scope(), "commandKey", lookup.key().value()));
        System.out.flush();
    }

    private static void event(Map<String, ?> value) {
        System.out.println(new String(InternalMaterialCodec.encode(value, 16_777_216).bytes(), StandardCharsets.UTF_8));
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    private enum Stage {
        CONFIGURATION,
        CREATION_SCOPE,
        CREATE_COMMAND,
        SUBMIT_COMMAND,
        ORIGINAL_RECEIPT_READ,
        TURN_READ,
        TURN_CLASSIFY,
        OUTPUT_CURSOR,
        OUTPUT_PAGE,
        OUTPUT_CONTENT,
        OUTPUT_PRINT,
        TURN_SUMMARY
    }

    private static final class Trace {
        private Stage stage = Stage.CONFIGURATION;
    }

    private static void failure(Trace trace, Exception failure) {
        Throwable cause = failure;
        for (
                int i = 0;
                i < 8
                && (cause instanceof ExecutionException
                || cause instanceof CompletionException) && cause.getCause() != null;
                i++) {
            cause = cause.getCause();
        }
        String kind = "OTHER";
        String readReason = "NOT_APPLICABLE";
        String authorityCode = "NOT_DISCLOSED";
        if (cause instanceof ReadFailure read) {
            kind = "SESSION_READ";
            readReason = read.reason().name();
            String code = read
                .errorDeclaration()
                .map(value -> value.code())
                .orElse("");
            // Only this closed first-party vocabulary can enter diagnostics; never print arbitrary declarations.
            if (Set
                .of("OBSERVATION_UNAVAILABLE", "OBSERVATION_CAPACITY", "NOT_FOUND", "FORBIDDEN", "VIEW_CHANGED",
                        "CURSOR_EXPIRED", "INTERNAL_ERROR", "SERVICE_UNAVAILABLE")
                .contains(code)) {
                authorityCode = code;
            }
        } else if (cause instanceof TimeoutException) {
            kind = "LOCAL_WAIT_TIMEOUT";
        } else if (cause instanceof IllegalArgumentException) {
            kind = "LOCAL_VALIDATION";
        }
        event(Map.of("event", "CLIENT_FAILED", "stage", trace.stage.name(), "failureKind", kind, "readReason",
                readReason, "authorityCode", authorityCode, "executionCancelled", false));
    }

    @FunctionalInterface
    private interface Lookup {
        CompletionStage<CommandLookup> read();
    }
}
