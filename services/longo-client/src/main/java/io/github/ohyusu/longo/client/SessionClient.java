package io.github.ohyusu.longo.client;

import java.util.NoSuchElementException;
import static io.github.ohyusu.longo.client.SessionHttpTransport.segment;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.ChildWorkReader;
import io.github.ohyusu.longo.protocol.decode.MemoryReader;
import io.github.ohyusu.longo.protocol.decode.ContextWorkReader;
import io.github.ohyusu.longo.api.session.ContextStateResponse;
import io.github.ohyusu.longo.api.session.ContextWorkResponse;
import io.github.ohyusu.longo.api.session.MemoryScopeResponse;
import io.github.ohyusu.longo.api.session.ChildDestination;
import io.github.ohyusu.longo.api.session.ChildWorkResponse;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.protocol.decode.ContentMaterials;
import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Thin first-party remote Session consumer. A caller retains the original scope,
 * key and command before sending. This client never retries a command, follows a
 * redirect, replaces a scope or cancels business work on connection cancellation.
 * Observation documents remain structural declarations until interpreted by the caller.
 * @hidden Preview implementation pending the full independent consumer qualification.
 */
public final class SessionClient {
    private static final int MAX_RESPONSE_BYTES = 4_194_304;
    private final CommandIntentInput.IntentActor actor;
    private final SessionHttpTransport transport;

    /**
     * @param authority trusted HTTPS authority, or loopback HTTP for a local deployment
     * @param credentials current Bearer credential supplier, invoked once per request
     * @param actor expected stable authenticated identity, independent of credentials
     * @param timeout positive transport timeout; it is not the business deadline
     */
    public SessionClient(URI authority, Supplier<String> credentials, CommandIntentInput.IntentActor actor,
            Duration timeout) {
        this.actor = Objects.requireNonNull(actor, "actor");
        this.transport = new SessionHttpTransport(authority, credentials, timeout);
    }

    /**
     * Reads the current parent scope. The caller must retain it before first send;
     * this method must not be used to replace an unknown original scope.
     * @return strictly framed parent-scope declaration
     * @throws IOException transport or response failure; no command was sent by this read
     * @throws InterruptedException interrupted observation
     */
    public RawJsonDocument creationScope() throws IOException, InterruptedException {
        return observe("/v1/session-scope", null, null);
    }

    /**
     * Sends one exact command once and checks the returned receipt against its full
     * intent and target. Any transport or invalid-response failure leaves acceptance
     * unknown; use the same scope and key for lookup.
     * @param key original caller-retained command key
     * @param input exact original command with the expected authenticated actor
     * @return matching immutable original receipt
     * @throws IOException outcome unknown or an explicit error declaration
     * @throws InterruptedException transport interruption; business work may continue
     */
    public CommandReceipt command(String key, CommandIntentInput input) throws IOException, InterruptedException {
        Objects.requireNonNull(input, "input");
        if (!actor.equals(input.actor()) || input.delegation().isPresent()) {
            throw new IllegalArgumentException("Command actor must match the configured direct identity");
        }
        Route route = route(input);
        var fingerprint = CommandIntentCodec.encode(input);
        byte[] body = CommandIntentCodec.encodeRequest(input).bytes();
        HttpResponse<byte[]> response = exchange("POST", route.path(), route.scope(), requireKey(key), body);
        if (response.statusCode() != 202) {
            throw responseFailure(response);
        }
        try {
            CommandReceipt receipt = CommandReceiptReader.readAccepted(response.body());
            if (!receipt.commandRef().scope().equals(route.scope()) || receipt.kind() != route.kind()
                    || !receipt.intentFingerprint().version().equals(CommandIntentCodec.INTENT_VERSION)
                    || !receipt.intentFingerprint().digest().equals(fingerprint.digest())
                    || !targetMatches(input, receipt)) {
                throw new IllegalArgumentException("Receipt does not match the original command");
            }
            return receipt;
        } catch (IllegalArgumentException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY, 202, Optional.empty());
        }
    }

    /**
     * @return original creation lookup declaration under the supplied original scope and key
     */
    public RawJsonDocument creationCommand(String parentScope, String key) throws IOException, InterruptedException {
        return observe("/v1/session-creations/commands", WireScalars.opaqueRef(parentScope, "scope"), requireKey(key));
    }

    /**
     * @return original command lookup declaration in the exact Session
     */
    public RawJsonDocument command(SessionRef session, String key) throws IOException, InterruptedException {
        Objects.requireNonNull(session, "session");
        return observe(sessionPath(session) + "/commands", session.scope(), requireKey(key));
    }

    /**
     * @return current exact Turn declaration; observation does not retry or cancel work
     */
    public RawJsonDocument turn(TurnRef turn) throws IOException, InterruptedException {
        Objects.requireNonNull(turn, "turn");
        return observe(turnPath(turn), turn.sessionRef().scope(), null);
    }

    /**
     * Reads the current text preview without retrying, cancelling, or adopting model work.
     * @param turn original Turn whose current READ authority must permit disclosure
     * @return optional transient preview; observation closure is not a final outcome
     * @throws IOException transport failure or an invalid observation
     * @throws InterruptedException interrupted observation
     */
    public io.github.ohyusu.longo.api.session.ModelProgressResponse modelProgress(TurnRef turn)
            throws IOException, InterruptedException {
        Objects.requireNonNull(turn, "turn");
        var document = observe(turnPath(turn) + "/model-progress", turn.sessionRef().scope(), null);
        try {
            var result = io.github.ohyusu.longo.protocol.decode.ObservationReader.modelProgress(document);
            if (!result.turnRef().equals(turn)) throw new IllegalArgumentException("Model progress target mismatch");
            return result;
        } catch (IllegalArgumentException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY, 200, Optional.empty());
        }
    }

    /** Reads the independent Context and history revisions for the exact Session.
     * @param session original Session
     * @return observation without starting work
     * @throws IOException transport failure or invalid observation
     * @throws InterruptedException interrupted observation
     */
    public ContextStateResponse contextState(SessionRef session) throws IOException, InterruptedException {
        Objects.requireNonNull(session, "session");
        var document = observe(sessionPath(session) + "/context", session.scope(), null);
        try {
            var result=ContextWorkReader.state(document);
            if(!result.sessionRef().equals(session)) throw new IllegalArgumentException("Context state target mismatch");
            return result;
        } catch(IllegalArgumentException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY,200,Optional.empty());
        }
    }

    /** Reads original Context work without starting or retrying it.
     * @param session original Session
     * @param preparation exact original preparation command, not its key
     * @return observation joined to the requested Session and command
     * @throws IOException transport failure or invalid observation
     * @throws InterruptedException interrupted observation
     */
    public ContextWorkResponse contextWork(SessionRef session, CommandRef preparation) throws IOException, InterruptedException {
        Objects.requireNonNull(session,"session"); Objects.requireNonNull(preparation,"preparation");
        if(!session.scope().equals(preparation.scope())) throw new IllegalArgumentException("Context preparation belongs to another scope");
        var document=observe(sessionPath(session)+"/context/work/"+segment(preparation.commandId()),session.scope(),null);
        try {
            var result=ContextWorkReader.read(document);
            if(!result.preparation().commandRef().equals(preparation)||!result.request().originTurn().sessionRef().equals(session)) throw new IllegalArgumentException("Context work target mismatch");
            return result;
        } catch(IllegalArgumentException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY,200,Optional.empty());
        }
    }

    /** Reads the complete bounded Memory observation through its exact Session.
     * The observation does not grant permission to adopt any claim.
     * @param session original observing Session
     * @return typed response associated with that exact Session
     * @throws IOException transport failure or invalid observation
     * @throws InterruptedException interrupted observation
     */
    public MemoryScopeResponse memory(SessionRef session) throws IOException, InterruptedException {
        Objects.requireNonNull(session, "session");
        var document = observe(sessionPath(session) + "/memory", session.scope(), null);
        try {
            var response = MemoryReader.read(document.bytes());
            if (!response.sessionRef().equals(session)) throw new IllegalArgumentException("Memory observation target mismatch");
            return response;
        } catch (IllegalArgumentException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY, 200, Optional.empty());
        }
    }

    /** Reads and strictly associates one original child-work command without retrying work.
     * @param session original parent Session
     * @param originalChildCommand original child-work command identity, not its idempotency key
     * @return exact typed declaration under the original parent authority
     * @throws IOException transport failure or invalid observation
     * @throws InterruptedException interrupted read
     */
    public ChildWorkResponse childWork(SessionRef session, CommandRef originalChildCommand)
            throws IOException, InterruptedException {
        Objects.requireNonNull(session, "session"); Objects.requireNonNull(originalChildCommand, "originalChildCommand");
        if (!session.scope().equals(originalChildCommand.scope()))
            throw new IllegalArgumentException("Child command belongs to another scope");
        var document = observe(sessionPath(session) + "/child-work/" + segment(originalChildCommand.commandId()),
                session.scope(), null);
        try {
            var result = ChildWorkReader.read(document.bytes());
            if (!result.workCommand().equals(originalChildCommand) || !result.parentTurn().sessionRef().equals(session))
                throw new IllegalArgumentException("Child observation target mismatch");
            return result;
        } catch (IllegalArgumentException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY, 200, Optional.empty());
        }
    }

    /**
     * @return the first page of the current Turn's explicitly observed output collection
     */
    public RawJsonDocument outputs(TurnRef turn) throws IOException, InterruptedException {
        Objects.requireNonNull(turn, "turn");
        return outputs(turn, currentCollection(turn, "outputs"));
    }

    /**
     * @return the explicitly referenced output page; never silently starts another snapshot
     */
    public RawJsonDocument outputs(TurnRef turn, String pageRef) throws IOException, InterruptedException {
        Objects.requireNonNull(turn, "turn");
        return observe(turnPath(turn) + "/outputs" + cursorQuery(pageRef), turn.sessionRef().scope(), null);
    }

    /**
     * @return the first effects page; PARTIAL coverage must not be interpreted as absence
     */
    public RawJsonDocument effects(TurnRef turn) throws IOException, InterruptedException {
        Objects.requireNonNull(turn, "turn");
        return effects(turn, currentCollection(turn, "effects"));
    }

    /**
     * @return the explicitly referenced effects page under the original Turn
     */
    public RawJsonDocument effects(TurnRef turn, String pageRef) throws IOException, InterruptedException {
        Objects.requireNonNull(turn, "turn");
        return observe(turnPath(turn) + "/effects" + cursorQuery(pageRef), turn.sessionRef().scope(), null);
    }

    /**
     * @return a new bounded Session snapshot manifest, including its original page references and tail cursor
     */
    public RawJsonDocument snapshot(SessionRef session) throws IOException, InterruptedException {
        Objects.requireNonNull(session, "session");
        return observe(sessionPath(session), session.scope(), null);
    }

    /**
     * @return one fixed snapshot page; expiry or a changed disclosure view is returned without automatic replacement
     */
    public RawJsonDocument snapshotPage(SessionRef session, String snapshotRef, String pageRef)
            throws IOException, InterruptedException {
        Objects.requireNonNull(session, "session");
        return observe(sessionPath(session) + "/snapshots/" + segment(WireScalars.opaqueRef(snapshotRef, "snapshotRef"))
                + "/pages/" + segment(WireScalars.opaqueRef(pageRef, "pageRef")), session.scope(), null, false);
    }

    /**
     * @return one bounded event page after the original cursor; no automatic cursor reset or polling
     */
    public RawJsonDocument events(SessionRef session, String cursor) throws IOException, InterruptedException {
        Objects.requireNonNull(session, "session");
        return observe(sessionPath(session) + "/events?cursor=" + segment(WireScalars.opaqueRef(cursor, "cursor")),
                session.scope(), null);
    }

    /**
     * @return ordered message content after exact digest, byte length, schema and canonical-byte validation
     */
    public ContentMaterials.MessageMaterial messageMaterial(String scope, String contentRef, long byteLength)
            throws IOException, InterruptedException {
        return ContentMaterials.readMessagePayload(material(scope, contentRef), contentRef, byteLength);
    }

    /**
     * @return the typed tool result after exact material validation; this does not prove business effect adoption
     */
    public ContentMaterials.ToolMaterial toolResultMaterial(String scope, String contentRef, long byteLength)
            throws IOException, InterruptedException {
        return ContentMaterials.readToolResultPayload(material(scope, contentRef), contentRef, byteLength);
    }

    /**
     * @return the verified artifact descriptor; its locator is neither fetched nor treated as authorization
     */
    public ContentMaterials.ArtifactMaterial artifactMaterial(String scope, String contentRef, long byteLength)
            throws IOException, InterruptedException {
        return ContentMaterials.readArtifactDescriptor(material(scope, contentRef), contentRef, byteLength);
    }

    /**
     * @return a verified prepared-call display material, without approving or invoking the call
     */
    public ContentMaterials.PreparedCallMaterial preparedCallMaterial(String scope, String contentRef, long byteLength)
            throws IOException, InterruptedException {
        return ContentMaterials.readPreparedCallView(material(scope, contentRef), contentRef, byteLength);
    }

    private static String cursorQuery(String cursor) {
        return "?cursor=" + segment(WireScalars.opaqueRef(cursor, "cursor"));
    }

    private String currentCollection(TurnRef target, String collection) throws IOException, InterruptedException {
        RawJsonDocument observed = turn(target);
        try {
            var value = (RawJsonValue.ObjectValue) observed.root().member("turn").orElseThrow();
            var descriptor = (RawJsonValue.ObjectValue) value.member(collection).orElseThrow();
            var reference = (RawJsonValue.StringValue) descriptor.member("collectionRef").orElseThrow();
            return WireScalars.opaqueRef(reference.value(), "collectionRef");
        } catch (IllegalArgumentException | ClassCastException | NoSuchElementException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY, 200, Optional.empty());
        }
    }

    /**
     * Reads only an explicitly referenced public material; server-side current
     * disclosure authorization is required even after a descriptor was observed.
     * @param scope original Session scope
     * @param contentRef exact public material digest
     * @return exact bounded material bytes; validate the descriptor before use
     */
    public byte[] material(String scope, String contentRef) throws IOException, InterruptedException {
        WireScalars.digest(contentRef, "contentRef");
        HttpResponse<byte[]> response = exchange("GET", "/v1/materials/" + segment(contentRef),
                WireScalars.opaqueRef(scope, "scope"), null, null, 16 * 1024 * 1024);
        if (response.statusCode() != 200) {
            throw responseFailure(response);
        }
        return response.body().clone();
    }

    private RawJsonDocument observe(String path, String scope, String key) throws IOException, InterruptedException {
        return observe(path, scope, key, true);
    }

    private RawJsonDocument observe(String path, String scope, String key, boolean versioned)
            throws IOException, InterruptedException {
        HttpResponse<byte[]> response = exchange("GET", path, scope, key, null);
        if (response.statusCode() != 200) {
            throw responseFailure(response);
        }
        try {
            RawJsonDocument document = StrictJsonReader.read(response.body(), MAX_RESPONSE_BYTES);
            if (versioned) {
                RawJsonValue api = document.root().member("apiVersion").orElseThrow(IllegalArgumentException::new);
                if (!(api instanceof RawJsonValue.StringValue version) || !"1".equals(version.value())) {
                    throw new IllegalArgumentException("Unknown response version");
                }
            } else if (document.root().member("apiVersion").isPresent()
                    || document.root().member("snapshotRef").isEmpty() || document
                        .root()
                        .member("collection")
                        .isEmpty() || document.root().member("readCut").isEmpty()
                    || document.root().member("items").isEmpty()) {
                throw new IllegalArgumentException("Invalid snapshot page framing");
            }
            return document;
        } catch (IllegalArgumentException invalid) {
            throw new SessionClientException(SessionClientException.Reason.INVALID_REPLY, 200, Optional.empty());
        }
    }

    private HttpResponse<byte[]> exchange(String method, String path, String scope, String key, byte[] body)
            throws IOException, InterruptedException {
        return exchange(method, path, scope, key, body, MAX_RESPONSE_BYTES);
    }

    private HttpResponse<byte[]> exchange(String method, String path, String scope, String key, byte[] body,
            int maximumResponseBytes) throws IOException, InterruptedException {
        return transport.exchange(method, path, scope, key, body, maximumResponseBytes);
    }

    private static SessionClientException responseFailure(HttpResponse<byte[]> response) {
        Optional<ErrorEnvelopeReader.DecodedError> declaration = Optional.empty();
        try {
            declaration = Optional.of(ErrorEnvelopeReader.read(response.body(), MAX_RESPONSE_BYTES));
        } catch (IllegalArgumentException ignored) {
            // Neither an HTTP status nor a malformed body proves non-admission.
        }
        return new SessionClientException(SessionClientException.Reason.ERROR_REPLY, response.statusCode(), declaration);
    }

    private static boolean targetMatches(CommandIntentInput input, CommandReceipt receipt) {
        if (input instanceof CommandIntentInput.PrepareContext || input instanceof CommandIntentInput.CancelContextWork)
            return ContextReplies.matches(input, receipt);
        if (input instanceof CommandIntentInput.ContributeMemory || input instanceof CommandIntentInput.RevokeMemorySource)
            return MemoryReplies.matches(input, receipt);
        if (input instanceof CommandIntentInput.ForkSession fork) return CreationReplies.matches(fork.request(),receipt);
        if (input instanceof CommandIntentInput.CreateSession create) {
            return receipt.result() instanceof CommandReceipt.SessionCreated && CreationReplies.matchesProfile(create.request(), receipt);
        }
        if (input instanceof CommandIntentInput.Submit submit) {
            return receipt.result() instanceof CommandReceipt.TurnAccepted accepted
                    && accepted.turnRef().sessionRef().equals(submit.target());
        }
        if (input instanceof CommandIntentInput.SubmitChild child) {
            if (!(receipt.result() instanceof CommandReceipt.ChildWorkAccepted accepted)
                    || !accepted.parentTurn().equals(child.target())) return false;
            if (child.request().destination() instanceof ChildDestination.FollowUp followUp)
                return accepted.linkCommand().equals(followUp.linkCommand())
                        && accepted.goalRevision() - 1 == followUp.expectedGoalRevision();
            return accepted.linkCommand().equals(receipt.commandRef()) && accepted.goalRevision() == 1;
        }
        if (input instanceof CommandIntentInput.SettleChildWork child)
            return receipt.result() instanceof CommandReceipt.ChildWorkTargeted targeted
                    && targeted.parentTurn().equals(child.target())
                    && targeted.expectedWorkRevision() == child.request().expectedWorkRevision();
        if (input instanceof CommandIntentInput.CancelTurn cancel) {
            return receipt.result() instanceof CommandReceipt.TurnTargeted targeted
                    && targeted.turnRef().equals(cancel.target());
        }
        if (input instanceof CommandIntentInput.Respond respond) {
            return receipt.result() instanceof CommandReceipt.InteractionTargeted targeted
                    && targeted.interactionRef().equals(respond.target());
        }
        SessionRef target = input instanceof CommandIntentInput.CloseNewWork close
                ? close.target()
                : ((CommandIntentInput.SealCommands) input).target();
        return receipt.result() instanceof CommandReceipt.SessionBoundaryTargeted boundary
                && boundary.sessionRef().equals(target);
    }

    private static Route route(CommandIntentInput input) {
        if (input instanceof CommandIntentInput.PrepareContext v)
            return new Route(sessionPath(v.target()) + "/context/preparations", v.target().scope(), CommandReceipt.Kind.PREPARE_CONTEXT);
        if (input instanceof CommandIntentInput.CancelContextWork v)
            return new Route(sessionPath(v.target()) + "/context/cancellations", v.target().scope(), CommandReceipt.Kind.CANCEL_CONTEXT_WORK);
        if (input instanceof CommandIntentInput.ContributeMemory memory)
            return new Route(sessionPath(memory.target()) + "/memory/claims", memory.target().scope(), CommandReceipt.Kind.CONTRIBUTE_MEMORY);
        if (input instanceof CommandIntentInput.RevokeMemorySource memory)
            return new Route(sessionPath(memory.target()) + "/memory/source-revocations", memory.target().scope(), CommandReceipt.Kind.REVOKE_MEMORY_SOURCE);
        if (input instanceof CommandIntentInput.ForkSession fork)
            return new Route("/v1/session-forks",fork.parentScope(),CommandReceipt.Kind.FORK_SESSION);
        if (input instanceof CommandIntentInput.CreateSession create) {
            return new Route("/v1/sessions", create.parentScope(), CommandReceipt.Kind.CREATE_SESSION);
        }
        if (input instanceof CommandIntentInput.Submit submit) {
            return new Route(sessionPath(submit.target()) + "/turns", submit.target().scope(),
                    CommandReceipt.Kind.SUBMIT);
        }
        if (input instanceof CommandIntentInput.SubmitChild child)
            return new Route(turnPath(child.target()) + "/child-work", child.target().sessionRef().scope(), CommandReceipt.Kind.SUBMIT_CHILD);
        if (input instanceof CommandIntentInput.SettleChildWork child)
            return new Route(turnPath(child.target()) + "/child-work/settlements", child.target().sessionRef().scope(), CommandReceipt.Kind.SETTLE_CHILD_WORK);
        if (input instanceof CommandIntentInput.CancelTurn cancel) {
            return new Route(turnPath(cancel.target()) + "/cancel", cancel.target().sessionRef().scope(),
                    CommandReceipt.Kind.CANCEL_TURN);
        }
        if (input instanceof CommandIntentInput.Respond respond) {
            return new Route(turnPath(respond.target().turnRef()) + "/interactions/"
                    + segment(respond.target().interactionId()) + "/responses",
                    respond.target().turnRef().sessionRef().scope(), CommandReceipt.Kind.RESPOND);
        }
        if (input instanceof CommandIntentInput.CloseNewWork close) {
            return new Route(sessionPath(close.target()) + "/close-new-work", close.target().scope(),
                    CommandReceipt.Kind.CLOSE_NEW_WORK);
        }
        if (input instanceof CommandIntentInput.SealCommands seal) {
            return new Route(sessionPath(seal.target()) + "/seal-commands", seal.target().scope(),
                    CommandReceipt.Kind.SEAL_COMMANDS);
        }
        throw new IllegalArgumentException("SessionClient does not support this command; use AgentClient");
    }

    private static String sessionPath(SessionRef ref) {
        return "/v1/sessions/" + segment(ref.sessionId());
    }

    private static String turnPath(TurnRef ref) {
        return sessionPath(ref.sessionRef()) + "/turns/" + segment(ref.turnId());
    }

    private static String requireKey(String key) {
        return WireScalars.opaqueRef(key, "commandKey");
    }

    private record Route(String path, String scope, CommandReceipt.Kind kind) {}
}
