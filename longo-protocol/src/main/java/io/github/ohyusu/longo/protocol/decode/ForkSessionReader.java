package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.wire.ForkCodec;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.Set;

/** Closed first-party fork reader. A structural source view does not authorize history disclosure or adoption. */
public final class ForkSessionReader {
    private static final Set<String> NONE=Set.of();
    private ForkSessionReader() {}
    /**
     * Reads a fork request from bounded UTF-8 JSON without admitting a fork.
     *
     * @param bytes request bytes limited by the fork codec byte bound
     * @return the decoded source, selection and target creation request
     */
    public static ForkSessionRequest request(byte[] bytes) { return request(StrictJsonReader.read(bytes,ForkCodec.MAX_BYTES).root()); }
    /**
     * Reads the closed source, selection and target fields of a fork request.
     *
     * @param value parsed fork request object
     * @return the structurally validated fork request
     */
    public static ForkSessionRequest request(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value,Set.of("source","selection","target"),NONE);
        var target=object(value,"target");RequestReaderV1.validateCreate(target);var create=RequestReaderV1.readCreate(target);
        return new ForkSessionRequest(session(object(value,"source")),selection(object(value,"selection")),
                CreateSessionRequest.of(create.releaseRef(),create.requiredGuarantees().map(values->values.stream()
                        .map(g->GuaranteeRef.of(g.id(),g.version())).toList()),create.requestedLimits().map(v->
                        CreateSessionRequest.Limits.of(v.maxAcceptedTurns(),v.maxQueuedTurns(),v.maxInputBytesPerCommand()))));
    }
    /**
     * Reads one supported prefix or replacement-Turn selection with its original source constraints.
     *
     * @param value closed selection object discriminated by kind
     * @return the requested source selection; no history is disclosed
     */
    public static ForkSessionRequest.Selection selection(RawJsonValue.ObjectValue value) {
        return switch(text(value,"kind")) {
            case "PREFIX" -> {JsonFields.exact(value,Set.of("kind","historyHead"),NONE);yield new ForkSessionRequest.Prefix(positive(value,"historyHead"));}
            case "REPLACE_TURN" -> {JsonFields.exact(value,Set.of("kind","turn","expectedSourceHistoryHead","expectedSourceRevision"),NONE);
                var turn=object(value,"turn");JsonFields.exact(turn,Set.of("sessionRef","turnId"),NONE);
                yield new ForkSessionRequest.ReplaceTurn(TurnRef.of(session(object(turn,"sessionRef")),text(turn,"turnId")),
                        count(value,"expectedSourceHistoryHead"),positive(value,"expectedSourceRevision"));}
            default -> throw JsonFields.invalid();
        };
    }
    /**
     * Reads a versioned structural source view and its retained view reference.
     * This declaration does not establish current permission to disclose or adopt source history.
     *
     * @param value closed source-view object
     * @return the decoded source view
     */
    public static ForkSource source(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value,Set.of("schema","source","selection","sourceHistoryHead","sourceRevision","retainedHistoryHead","viewRef"),NONE);
        if(!ForkCodec.SOURCE_VIEW_SCHEMA.equals(text(value,"schema")))throw JsonFields.invalid();
        return new ForkSource(session(object(value,"source")),selection(object(value,"selection")),count(value,"sourceHistoryHead"),
                count(value,"sourceRevision"),count(value,"retainedHistoryHead"),text(value,"viewRef"));
    }
    /**
     * Reads an exact Session reference from its scope and Session identifier.
     *
     * @param value closed object containing scope and sessionId
     * @return the complete Session reference
     */
    public static SessionRef session(RawJsonValue.ObjectValue value){JsonFields.exact(value,Set.of("scope","sessionId"),NONE);return SessionRef.of(text(value,"scope"),text(value,"sessionId"));}
    private static String text(RawJsonValue.ObjectValue v,String key){return JsonFields.string(JsonFields.required(v,key));}
    private static long count(RawJsonValue.ObjectValue v,String key){return JsonFields.wideUInt(JsonFields.required(v,key));}
    private static long positive(RawJsonValue.ObjectValue v,String key){return JsonFields.positiveCount(JsonFields.required(v,key));}
    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue v,String key){return JsonFields.object(JsonFields.required(v,key));}
}
