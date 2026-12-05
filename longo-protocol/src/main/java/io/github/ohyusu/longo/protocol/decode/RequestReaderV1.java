package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Decision;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.History;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequestedLimits;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequiredGuarantee;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RespondRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UserInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Strict request semantics for the retained cfa.command-intent/1 writer.
 */
final class RequestReaderV1 {
    private static final Set<String> NO_FIELDS = Set.of();
    private static final Set<String> CREATE_OPTIONAL = Set.of("releaseRef", "requiredGuarantees", "requestedLimits");
    private static final Set<String> GUARANTEE_FIELDS = Set.of("id", "version");
    private static final Set<String> LIMIT_FIELDS =
            Set.of("maxAcceptedTurns", "maxQueuedTurns", "maxInputBytesPerCommand");
    private static final Set<String> SUBMIT_REQUIRED = Set.of("input");
    private static final Set<String> SUBMIT_OPTIONAL = Set.of("history", "expectedConfigRevision", "deadline", "memoryUse", "contextUse");
    private static final Set<String> INPUT_REQUIRED = Set.of("content");
    private static final Set<String> INPUT_OPTIONAL = Set.of("metadata");
    private static final Set<String> SERIAL_HISTORY_FIELDS = Set.of("mode");
    private static final Set<String> EXACT_HISTORY_FIELDS = Set.of("mode", "head");
    private static final Set<String> RESPOND_FIELDS = Set.of("expectedRevision", "decision");
    private static final Set<String> APPROVE_FIELDS = Set.of("kind", "preparedCallRef");
    private static final Set<String> REJECT_FIELDS = Set.of("kind", "reasonCode");

    private RequestReaderV1() {
    }

    static CommandIntentInput read(RawJsonValue.ObjectValue body, CommandReadContext context) {
        if(context instanceof CommandReadContext.Fork v)return new CommandIntentInput.ForkSession(v.parentScope(),v.actor(),ForkSessionReader.request(body),v.delegation());
        if(context instanceof CommandReadContext.PrepareContext v){var request=ContextWorkReader.preparation(body);if(!request.originTurn().sessionRef().equals(v.target()))throw JsonFields.invalid();return new CommandIntentInput.PrepareContext(v.target(),v.actor(),request,v.delegation());}
        if(context instanceof CommandReadContext.CancelContextWork v){var ref=ContextWorkReader.cancellation(body);if(!ref.scope().equals(v.target().scope()))throw JsonFields.invalid();return new CommandIntentInput.CancelContextWork(v.target(),v.actor(),ref,v.delegation());}
        if(context instanceof CommandReadContext.ContributeMemory v)return new CommandIntentInput.ContributeMemory(v.target(),v.actor(),MemoryReader.contribute(body),v.delegation());
        if(context instanceof CommandReadContext.RevokeMemorySource v)return new CommandIntentInput.RevokeMemorySource(v.target(),v.actor(),MemoryReader.revoke(body),v.delegation());
        if(context instanceof CommandReadContext.SubmitChild c)return new CommandIntentInput.SubmitChild(c.target(),c.actor(),ChildWorkReader.submit(body),c.delegation());
        if(context instanceof CommandReadContext.SettleChildWork c)return new CommandIntentInput.SettleChildWork(c.target(),c.actor(),ChildWorkReader.settlement(body),c.delegation());
        if (context instanceof CommandReadContext.Create create) {
            validateCreate(body);
            return new CommandIntentInput.CreateSession(create.parentScope(), create.actor(), readCreate(body),
                    create.delegation());
        }
        if (context instanceof CommandReadContext.Submit submit) {
            boolean representable = validateSubmit(body);
            if (!representable) {
                throw new CommandReadException(CommandReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE);
            }
            var request=readSubmit(body);if(request.context().isPresent()&&!request.context().orElseThrow().preparation().scope().equals(submit.target().scope()))throw JsonFields.invalid();
            return new CommandIntentInput.Submit(submit.target(), submit.actor(), request, submit.delegation());
        }
        if (context instanceof CommandReadContext.PauseTurn pause) {
            return new CommandIntentInput.PauseTurn(pause.target(),pause.actor(),PauseControlReader.pause(body),pause.delegation());
        }
        if (context instanceof CommandReadContext.ResumeTurn resume) {
            return new CommandIntentInput.ResumeTurn(resume.target(),resume.actor(),PauseControlReader.resume(body),resume.delegation());
        }
        if (context instanceof CommandReadContext.UpdateSession update) {
            return new CommandIntentInput.UpdateSession(update.target(), update.actor(), SessionConfigurationReader.request(body), update.delegation());
        }
        if (context instanceof CommandReadContext.Cancel cancel) {
            JsonFields.exact(body, NO_FIELDS, NO_FIELDS);
            return new CommandIntentInput.CancelTurn(cancel.target(), cancel.actor(), cancel.delegation());
        }
        if (context instanceof CommandReadContext.Respond respond) {
            validateRespond(body);
            return new CommandIntentInput.Respond(respond.target(), respond.actor(), readRespond(body),
                    respond.delegation());
        }
        if (context instanceof CommandReadContext.CloseNewWork close) {
            JsonFields.exact(body, NO_FIELDS, NO_FIELDS);
            return new CommandIntentInput.CloseNewWork(close.target(), close.actor(), close.delegation());
        }
        if (context instanceof CommandReadContext.SealCommands seal) {
            JsonFields.exact(body, NO_FIELDS, NO_FIELDS);
            return new CommandIntentInput.SealCommands(seal.target(), seal.actor(), seal.delegation());
        }
        throw new IllegalStateException("Unsupported command context");
    }

    static void validateCreate(RawJsonValue.ObjectValue body) {
        JsonFields.exact(body, NO_FIELDS, CREATE_OPTIONAL);
        JsonFields
            .optional(body, "releaseRef")
            .ifPresent(value -> JsonFields.scalar(value, text -> WireScalars.digest(text, "releaseRef")));
        JsonFields
            .optional(body, "requiredGuarantees")
            .ifPresent(value -> {
                RawJsonValue.ArrayValue guarantees = JsonFields.array(value);
                if (guarantees.elements().size() > 64) {
                    throw JsonFields.invalid();
                }
                Set<String> ids = new HashSet<>();
                for (RawJsonValue item : guarantees.elements()) {
                    RawJsonValue.ObjectValue guarantee = JsonFields.object(item);
                    JsonFields.exact(guarantee, GUARANTEE_FIELDS, NO_FIELDS);
                    String id = JsonFields.scalar(JsonFields.required(guarantee, "id"), WireScalars::guaranteeId);
                    JsonFields.positiveCount(JsonFields.required(guarantee, "version"));
                    if (!ids.add(id)) {
                        throw JsonFields.invalid();
                    }
                }
            });
        JsonFields
            .optional(body, "requestedLimits")
            .ifPresent(value -> {
                RawJsonValue.ObjectValue limits = JsonFields.object(value);
                JsonFields.exact(limits, NO_FIELDS, LIMIT_FIELDS);
                for (RawJsonValue count : limits.members().values()) {
                    JsonFields.positiveCount(count);
                }
            });
    }

    static boolean validateSubmit(RawJsonValue.ObjectValue body) {
        JsonFields.exact(body, SUBMIT_REQUIRED, SUBMIT_OPTIONAL);
        RawJsonValue.ObjectValue input = JsonFields.object(JsonFields.required(body, "input"));
        JsonFields.exact(input, INPUT_REQUIRED, INPUT_OPTIONAL);
        boolean representable =
                ContentReaderV1.validateMessageContent(JsonFields.array(JsonFields.required(input, "content")));
        // All remaining wire fields are checked even if content cannot yet be
        // represented by the historical carrier.
        JsonFields.optional(input, "metadata").ifPresent(RequestReaderV1::validateMetadata);
        JsonFields.optional(body, "history").ifPresent(RequestReaderV1::validateHistory);
        JsonFields.optional(body, "expectedConfigRevision").ifPresent(JsonFields::wideUInt);
        JsonFields.optional(body, "deadline").ifPresent(JsonFields::microInstant);
        JsonFields.optional(body,"memoryUse").ifPresent(v->MemoryReader.use(JsonFields.object(v)));
        JsonFields.optional(body,"contextUse").ifPresent(v->ContextWorkReader.use(JsonFields.object(v)));
        return representable;
    }

    private static void validateMetadata(RawJsonValue value) {
        RawJsonValue.ObjectValue metadata = JsonFields.object(value);
        if (metadata.members().size() > 64) {
            throw JsonFields.invalid();
        }
        for (Map.Entry<String, RawJsonValue> entry : metadata.members().entrySet()) {
            String key = entry.getKey();
            try {
                WireScalars.unicode(key, "metadataKey", 64);
            } catch (IllegalArgumentException failure) {
                throw JsonFields.invalid();
            }
            if (key.isEmpty()) {
                throw JsonFields.invalid();
            }
            JsonFields.scalar(entry.getValue(), text -> WireScalars.unicode(text, "metadataValue", 4_096));
        }
    }

    private static void validateHistory(RawJsonValue value) {
        RawJsonValue.ObjectValue history = JsonFields.object(value);
        String mode = JsonFields.string(JsonFields.required(history, "mode"));
        switch (mode) {
            case "SERIAL_COMMITTED_AT_START" -> JsonFields.exact(history, SERIAL_HISTORY_FIELDS, NO_FIELDS);
            case "EXACT_COMMITTED_HEAD" -> {
                JsonFields.exact(history, EXACT_HISTORY_FIELDS, NO_FIELDS);
                JsonFields.wideUInt(JsonFields.required(history, "head"));
            }
            default -> throw JsonFields.invalid();
        }
    }

    private static void validateRespond(RawJsonValue.ObjectValue body) {
        JsonFields.exact(body, RESPOND_FIELDS, NO_FIELDS);
        JsonFields.positiveCount(JsonFields.required(body, "expectedRevision"));
        RawJsonValue.ObjectValue decision = JsonFields.object(JsonFields.required(body, "decision"));
        String kind = JsonFields.string(JsonFields.required(decision, "kind"));
        switch (kind) {
            case "APPROVE" -> {
                JsonFields.exact(decision, APPROVE_FIELDS, NO_FIELDS);
                JsonFields.scalar(JsonFields.required(decision, "preparedCallRef"), text -> WireScalars.digest(text,
                        "preparedCallRef"));
            }
            case "REJECT" -> {
                JsonFields.exact(decision, REJECT_FIELDS, NO_FIELDS);
                JsonFields.scalar(JsonFields.required(decision, "reasonCode"), text -> WireScalars.opaqueRef(text,
                        "reasonCode"));
            }
            default -> throw JsonFields.invalid();
        }
    }

    static CreateRequest readCreate(RawJsonValue.ObjectValue body) {
        Optional<String> release = JsonFields.optional(body, "releaseRef").map(JsonFields::string);
        Optional<List<RequiredGuarantee>> guarantees = JsonFields
            .optional(body, "requiredGuarantees")
            .map(value -> {
                RawJsonValue.ArrayValue array = JsonFields.array(value);
                List<RequiredGuarantee> result = new ArrayList<>(array.elements().size());
                for (RawJsonValue item : array.elements()) {
                    RawJsonValue.ObjectValue guarantee = JsonFields.object(item);
                    result.add(
                            new RequiredGuarantee(JsonFields.string(JsonFields.required(guarantee, "id")),
                                    JsonFields.positiveCount(JsonFields.required(guarantee, "version"))));
                }
                return List.copyOf(result);
            });
        Optional<RequestedLimits> limits = JsonFields
            .optional(body, "requestedLimits")
            .map(value -> {
                RawJsonValue.ObjectValue object = JsonFields.object(value);
                return new RequestedLimits(optionalCount(object, "maxAcceptedTurns", true),
                        optionalCount(object, "maxQueuedTurns", true),
                        optionalCount(object, "maxInputBytesPerCommand", true));
            });
        return new CreateRequest(release, guarantees, limits);
    }

    static SubmitRequest readSubmit(RawJsonValue.ObjectValue body) {
        RawJsonValue.ObjectValue input = JsonFields.object(JsonFields.required(body, "input"));
        UserInput userInput = new UserInput(ContentReaderV1.readMessageContent(JsonFields.array(JsonFields.required(input,
                        "content"))), JsonFields.optional(input, "metadata").map(RequestReaderV1::readMetadata));
        return new SubmitRequest(userInput, JsonFields.optional(body, "history").map(RequestReaderV1::readHistory),
                optionalCount(body, "expectedConfigRevision", false),
                JsonFields.optional(body, "deadline").map(JsonFields::microInstant),JsonFields.optional(body,"memoryUse").map(v->MemoryReader.use(JsonFields.object(v))),JsonFields.optional(body,"contextUse").map(v->ContextWorkReader.use(JsonFields.object(v))));
    }

    private static Map<String, String> readMetadata(RawJsonValue value) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, RawJsonValue> entry : JsonFields.object(value).members().entrySet()) {
            result.put(entry.getKey(), JsonFields.string(entry.getValue()));
        }
        return result;
    }

    private static History readHistory(RawJsonValue value) {
        RawJsonValue.ObjectValue history = JsonFields.object(value);
        String mode = JsonFields.string(JsonFields.required(history, "mode"));
        return switch (mode) {
            case "SERIAL_COMMITTED_AT_START" -> new CommandIntentInput.SerialCommittedAtStart();
            case "EXACT_COMMITTED_HEAD" -> new CommandIntentInput.ExactCommittedHead(JsonFields.wideUInt(JsonFields.required(history,
                    "head")));
            default -> throw JsonFields.invalid();
        };
    }

    private static RespondRequest readRespond(RawJsonValue.ObjectValue body) {
        RawJsonValue.ObjectValue decision = JsonFields.object(JsonFields.required(body, "decision"));
        String kind = JsonFields.string(JsonFields.required(decision, "kind"));
        Decision typed = switch (kind) {
            case "APPROVE" -> new CommandIntentInput.Approve(JsonFields.string(JsonFields.required(decision,
                    "preparedCallRef")));
            case "REJECT" -> new CommandIntentInput.Reject(JsonFields.string(JsonFields.required(decision, "reasonCode")));
            default -> throw JsonFields.invalid();
        };
        return new RespondRequest(JsonFields.positiveCount(JsonFields.required(body, "expectedRevision")), typed);
    }

    private static OptionalLong optionalCount(RawJsonValue.ObjectValue object, String name, boolean positive) {
        Optional<RawJsonValue> value = JsonFields.optional(object, name);
        if (value.isEmpty()) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(positive ? JsonFields.positiveCount(value.get()) : JsonFields.wideUInt(value.get()));
    }
}
