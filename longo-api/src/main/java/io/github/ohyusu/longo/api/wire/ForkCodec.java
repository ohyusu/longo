package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.session.*;
import java.util.LinkedHashMap;
import java.util.Map;

/** Canonical fork intent and public source-view writer; contains no protected proof schema. */
public final class ForkCodec {
    /**
     * Schema identifier for the public fork source-view material.
     */
    public static final String SOURCE_VIEW_SCHEMA = "cfa.fork-source-view/1";
    /**
     * Maximum UTF-8 byte length of one encoded fork request or source view.
     */
    public static final int MAX_BYTES = 1_048_576;
    private ForkCodec() {}
    /**
     * Copies the declared target creation parameters into the command-intent input.
     *
     * @param value requested target release, guarantees and limits
     * @return structural creation input without allocating a target Session
     */
    public static CommandIntentInput.CreateRequest creation(CreateSessionRequest value) {
        return new CommandIntentInput.CreateRequest(value.releaseRef(), value.requiredGuarantees().map(values -> values.stream()
                .map(g -> new CommandIntentInput.RequiredGuarantee(g.id(), g.version())).toList()), value.requestedLimits()
                .map(v -> new CommandIntentInput.RequestedLimits(v.maxAcceptedTurns(), v.maxQueuedTurns(), v.maxInputBytesPerCommand())));
    }
    static RestrictedJcs.Value requestNode(ForkSessionRequest value) {
        return RestrictedJcs.object(Map.of("source", node(session(value.source())), "selection", node(selection(value.selection())),
                "target", CommandIntentCodec.createRequest(creation(value.target()))));
    }
    /**
     * Encodes the exact source, history selection and target creation request.
     *
     * @param value original fork request
     * @return bounded canonical fork-intent material
     */
    public static CanonicalMaterial request(ForkSessionRequest value) {
        return new CanonicalMaterial(RestrictedJcs.encode(requestNode(value), MAX_BYTES));
    }
    /**
     * Projects a retained prefix or exact Turn replacement selection.
     *
     * @param value declared history selection and any source revision fences
     * @return discriminated selection fields
     */
    public static Map<String,Object> selection(ForkSessionRequest.Selection value) {
        if (value instanceof ForkSessionRequest.Prefix prefix)
            return Map.of("kind", "PREFIX", "historyHead", Long.toString(prefix.historyHead()));
        var replace = (ForkSessionRequest.ReplaceTurn)value;
        return Map.of("kind", "REPLACE_TURN", "turn", turn(replace.turn()),
                "expectedSourceHistoryHead", Long.toString(replace.expectedSourceHistoryHead()),
                "expectedSourceRevision", Long.toString(replace.expectedSourceRevision()));
    }
    /**
     * Encodes the public source-view preimage without its own view reference.
     *
     * @param source complete original source Session reference
     * @param selection original history selection
     * @param sourceHistoryHead observed source committed-history head
     * @param sourceRevision observed source revision
     * @param retainedHistoryHead history head retained by the fork selection
     * @return bounded canonical public source-view material
     */
    public static CanonicalMaterial sourceView(SessionRef source, ForkSessionRequest.Selection selection,
            long sourceHistoryHead, long sourceRevision, long retainedHistoryHead) {
        return InternalMaterialCodec.encode(view(source, selection, sourceHistoryHead, sourceRevision, retainedHistoryHead), MAX_BYTES);
    }
    /**
     * Encodes the declared source view without embedding its existing view reference.
     *
     * @param value original source-view declaration
     * @return canonical source-view material used to verify its reference
     */
    public static CanonicalMaterial sourceView(ForkSource value) {
        return sourceView(value.source(), value.selection(), value.sourceHistoryHead(), value.sourceRevision(), value.retainedHistoryHead());
    }
    /**
     * Projects the public source view together with its declared reference.
     *
     * @param value original source-view declaration and reference
     * @return public source fields without protected proof material
     */
    public static Map<String,Object> source(ForkSource value) {
        var fields = new LinkedHashMap<>(view(value.source(), value.selection(), value.sourceHistoryHead(), value.sourceRevision(), value.retainedHistoryHead()));
        fields.put("viewRef", value.viewRef()); return Map.copyOf(fields);
    }
    private static Map<String,Object> view(SessionRef source, ForkSessionRequest.Selection selection,
            long sourceHistoryHead, long sourceRevision, long retainedHistoryHead) {
        return Map.of("schema", SOURCE_VIEW_SCHEMA, "source", session(source), "selection", selection(selection),
                "sourceHistoryHead", Long.toString(sourceHistoryHead), "sourceRevision", Long.toString(sourceRevision),
                "retainedHistoryHead", Long.toString(retainedHistoryHead));
    }
    /**
     * Projects a complete Session reference into scope and identity fields.
     *
     * @param value original Session reference
     * @return scope and Session identity fields
     */
    public static Map<String,Object> session(SessionRef value) { return Map.of("scope",value.scope(),"sessionId",value.sessionId()); }
    /**
     * Projects a complete Turn reference including its owning Session.
     *
     * @param value original Turn reference
     * @return Session reference and Turn identity fields
     */
    public static Map<String,Object> turn(TurnRef value) { return Map.of("sessionRef",session(value.sessionRef()),"turnId",value.turnId()); }
    static RestrictedJcs.Value node(Object value) { return ChildWorkCodec.node(value); }
}
