package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.MemoryScopeRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.IntentFingerprint;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.util.Set;
import java.util.function.Function;

/**
 * Closed version-one receipt reader. Callers must authenticate the authority and
 * verify request, status, scope and intent before treating declarations as acceptance.
 * @hidden
 */
public final class CommandReceiptReader {
    private static final Set<String> NONE = Set.of();

    private CommandReceiptReader() {
    }

    /**
     * Reads a bounded original receipt and checks its internal structural consistency.
     *
     * @param bytes complete original receipt JSON under the receipt bound
     * @return internally consistent receipt declaration requiring authority and request verification
     */
    public static CommandReceipt read(byte[] bytes) {
        return read(root(bytes));
    }

    /**
     * Reads the closed version-one accepted envelope and its original receipt.
     *
     * @param bytes complete original accepted envelope under the receipt bound
     * @return internally consistent receipt declaration, without authority proof
     */
    public static CommandReceipt readAccepted(byte[] bytes) {
        try {
            RawJsonValue.ObjectValue envelope = root(bytes);
            JsonFields.exact(envelope, Set.of("apiVersion", "reply", "receipt"), NONE);
            if (!"1".equals(text(envelope, "apiVersion"))) {
                throw new ReceiptReadException(ReceiptReadException.Reason.UNSUPPORTED_API_VERSION);
            }
            if (!"accepted".equals(text(envelope, "reply"))) {
                throw JsonFields.invalid();
            }
            return read(object(envelope, "receipt"));
        } catch (CommandReadException failure) {
            throw invalid();
        }
    }

    /**
     * Reads the original receipt declarations from an already bounded strict JSON object.
     *
     * @param receipt strictly parsed receipt object from an already bounded envelope
     * @return internally consistent original declarations, without independent admission proof
     */
    public static CommandReceipt read(RawJsonValue.ObjectValue receipt) {
        try {
            JsonFields.exact(receipt,
                    Set.of("commandRef", "kind", "intentFingerprint", "admittedRevision", "acceptedAt",
                            "effectiveProfile", "result"), NONE);
            RawJsonValue.ObjectValue command = object(receipt, "commandRef");
            JsonFields.exact(command, Set.of("scope", "commandId"), NONE);
            RawJsonValue.ObjectValue fingerprint = object(receipt, "intentFingerprint");
            JsonFields.exact(fingerprint, Set.of("version", "digest"), NONE);
            String intentVersion = text(fingerprint, "version");
            if (!"cfa.command-intent/1".equals(intentVersion)) {
                throw new ReceiptReadException(ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);
            }
            return CommandReceipt.of(CommandRef.of(text(command, "scope"), text(command, "commandId")),
                    tag(receipt, "kind", CommandReceipt.Kind::valueOf),
                    IntentFingerprint.of(intentVersion, text(fingerprint, "digest")),
                    JsonFields.positiveCount(JsonFields.required(receipt, "admittedRevision")),
                    JsonFields.microInstant(JsonFields.required(receipt, "acceptedAt")),
                    ProfileReaderV1.readEffective(object(receipt, "effectiveProfile")),
                    result(object(receipt, "result")));
        } catch (ReceiptReadException failure) {
            throw failure;
        } catch (ProfileReadException failure) {
            throw new ReceiptReadException(
                    failure.reason() == ProfileReadException.Reason.UNSUPPORTED_PROFILE
                    ? ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS
                    : ReceiptReadException.Reason.INVALID_RECEIPT);
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static CommandReceipt.Result result(RawJsonValue.ObjectValue result) {
        CommandReceipt.ResultType type = tag(result, "type", CommandReceipt.ResultType::valueOf);
        return switch (type) {
            case SESSION_FORKED -> {
                JsonFields.exact(result,Set.of("type","sessionRef","source","targetInitialHistoryHead"),NONE);
                yield new CommandReceipt.SessionForked(session(object(result,"sessionRef")),ForkSessionReader.source(object(result,"source")),
                        JsonFields.wideUInt(JsonFields.required(result,"targetInitialHistoryHead")));
            }
            case SESSION_CREATED -> {
                JsonFields.exact(result, Set.of("type", "sessionRef"), NONE);
                yield CommandReceipt.SessionCreated.of(session(object(result, "sessionRef")));
            }
            case TURN_ACCEPTED, TURN_TARGETED -> {
                JsonFields.exact(result, Set.of("type", "turnRef"), NONE);
                TurnRef ref = turn(object(result, "turnRef"));
                yield type == CommandReceipt.ResultType.TURN_ACCEPTED
                        ? CommandReceipt.TurnAccepted.of(ref)
                        : CommandReceipt.TurnTargeted.of(ref);
            }
            case CONTEXT_WORK_ACCEPTED -> ContextWorkReader.accepted(result);
            case CONTEXT_WORK_TARGETED -> {JsonFields.exact(result,Set.of("type","sessionRef","preparation"),NONE);yield new CommandReceipt.ContextWorkTargeted(session(object(result,"sessionRef")),ChildWorkReader.command(object(result,"preparation")));}
            case MEMORY_CLAIM_COMMITTED -> {JsonFields.exact(result,Set.of("type","sessionRef","claim","memoryRevision"),NONE);yield new CommandReceipt.MemoryClaimCommitted(session(object(result,"sessionRef")),MemoryReader.claim(object(result,"claim")),JsonFields.positiveCount(JsonFields.required(result,"memoryRevision")));}
            case MEMORY_SOURCE_REVOKED -> {JsonFields.exact(result,Set.of("type","sessionRef","memoryScope","source","sourceMaterial","sourceRevision","memoryRevision"),NONE);yield new CommandReceipt.MemorySourceRevoked(session(object(result,"sessionRef")),new MemoryScopeRef(text(result,"memoryScope")),MemoryReader.source(object(result,"source")),text(result,"sourceMaterial"),JsonFields.positiveCount(JsonFields.required(result,"sourceRevision")),JsonFields.positiveCount(JsonFields.required(result,"memoryRevision")));}
            case CHILD_WORK_ACCEPTED -> {
                JsonFields.exact(result,Set.of("type","parentTurn","linkCommand","goalRevision"),NONE);
                yield new CommandReceipt.ChildWorkAccepted(turn(object(result,"parentTurn")),ChildWorkReader.command(object(result,"linkCommand")),JsonFields.positiveCount(JsonFields.required(result,"goalRevision")));
            }
            case CHILD_WORK_TARGETED -> {
                JsonFields.exact(result,Set.of("type","parentTurn","expectedWorkRevision"),NONE);
                yield new CommandReceipt.ChildWorkTargeted(turn(object(result,"parentTurn")),JsonFields.positiveCount(JsonFields.required(result,"expectedWorkRevision")));
            }
            case INTERACTION_TARGETED -> {
                JsonFields.exact(result, Set.of("type", "interactionRef"), NONE);
                RawJsonValue.ObjectValue ref = object(result, "interactionRef");
                JsonFields.exact(ref, Set.of("turnRef", "interactionId"), NONE);
                yield CommandReceipt.InteractionTargeted.of(InteractionRef.of(turn(object(ref, "turnRef")),
                        text(ref, "interactionId")));
            }
            case PAUSE_CAUSE_TARGETED -> {
                JsonFields.exact(result, Set.of("type","turnRef","causeRef"), NONE);
                yield CommandReceipt.PauseCauseTargeted.of(turn(object(result,"turnRef")),PauseControlReader.cause(object(result,"causeRef")));
            }
            case SESSION_UPDATED -> {
                JsonFields.exact(result, Set.of("type", "configuration", "configurationRef"), NONE);
                yield CommandReceipt.SessionUpdated.of(SessionConfigurationReader.configuration(object(result, "configuration"), text(result, "configurationRef")));
            }
            case SESSION_BOUNDARY_TARGETED -> {
                JsonFields.exact(result, Set.of("type", "sessionRef", "boundary"), NONE);
                yield CommandReceipt.SessionBoundaryTargeted.of(session(object(result, "sessionRef")),
                        tag(result, "boundary", CommandReceipt.Boundary::valueOf));
            }
        };
    }

    private static SessionRef session(RawJsonValue.ObjectValue ref) {
        JsonFields.exact(ref, Set.of("scope", "sessionId"), NONE);
        return SessionRef.of(text(ref, "scope"), text(ref, "sessionId"));
    }

    private static TurnRef turn(RawJsonValue.ObjectValue ref) {
        JsonFields.exact(ref, Set.of("sessionRef", "turnId"), NONE);
        return TurnRef.of(session(object(ref, "sessionRef")), text(ref, "turnId"));
    }

    private static <T> T tag(RawJsonValue.ObjectValue value, String key, Function<String, T> lookup) {
        String name = text(value, key);
        try {
            return lookup.apply(name);
        } catch (IllegalArgumentException failure) {
            throw new ReceiptReadException(ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);
        }
    }

    private static String text(RawJsonValue.ObjectValue value, String key) {
        return JsonFields.string(JsonFields.required(value, key));
    }

    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue value, String key) {
        return JsonFields.object(JsonFields.required(value, key));
    }

    private static RawJsonValue.ObjectValue root(byte[] bytes) {
        try {
            return StrictJsonReader.read(bytes, CommandReceiptCodec.MAX_BYTES).root();
        } catch (WireDecodeException failure) {
            throw new ReceiptReadException(
                    failure.reason() == WireDecodeException.Reason.BYTE_LIMIT
                    ? ReceiptReadException.Reason.BYTE_LIMIT
                    : ReceiptReadException.Reason.INVALID_RECEIPT);
        }
    }

    private static ReceiptReadException invalid() {
        return new ReceiptReadException(ReceiptReadException.Reason.INVALID_RECEIPT);
    }
}
