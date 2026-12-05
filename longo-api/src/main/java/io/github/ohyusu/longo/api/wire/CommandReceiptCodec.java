package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Sole canonical writer for original command receipts and accepted envelopes.
 * Encoding preserves declarations; it does not establish authority or admission.
 * @hidden
 */
public final class CommandReceiptCodec {
    /**
     * Maximum encoded receipt or envelope, including the complete original profile.
     */
    public static final int MAX_BYTES = 1_048_576;

    private CommandReceiptCodec() {
    }

    /**
     * Returns canonical receipt bytes and their digest.
     *
     * @param receipt complete immutable original receipt
     * @return canonical receipt bytes and their digest
     */
    public static CanonicalMaterial encode(CommandReceipt receipt) {
        return new CanonicalMaterial(RestrictedJcs.encode(receiptNode(receipt), MAX_BYTES));
    }

    /**
     * Returns canonical version-one accepted envelope bytes and their digest.
     *
     * @param receipt complete immutable original receipt
     * @return canonical version-one accepted envelope bytes and their digest
     */
    public static CanonicalMaterial encodeAccepted(CommandReceipt receipt) {
        return new CanonicalMaterial(RestrictedJcs.encode(RestrictedJcs.object(Map.of("apiVersion", text("1"), "reply",
                        text("accepted"), "receipt", receiptNode(receipt))), MAX_BYTES));
    }

    static RestrictedJcs.Value receiptNode(CommandReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("commandRef",
                RestrictedJcs.object(Map.of("scope", text(receipt.commandRef().scope()), "commandId",
                        text(receipt.commandRef().commandId()))));
        fields.put("kind", text(receipt.kind().name()));
        fields.put("intentFingerprint",
                RestrictedJcs.object(Map.of("version", text(receipt.intentFingerprint().version()), "digest",
                        text(receipt.intentFingerprint().digest()))));
        fields.put("admittedRevision", text(Long.toString(receipt.admittedRevision())));
        fields.put("acceptedAt", text(WireScalars.microInstant(receipt.acceptedAt())));
        fields.put("effectiveProfile",
                RestrictedJcs.object(Map.of("value", ProfileCodec.valueNode(receipt.effectiveProfile().value()),
                        "digest", text(receipt.effectiveProfile().digest()))));
        fields.put("result", result(receipt.result()));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value result(CommandReceipt.Result result) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("type", text(result.type().name()));
        if(result instanceof CommandReceipt.ContextWorkAccepted v){
            ContextWorkCodec.accepted(v).forEach((k,x)->fields.put(k,ContextWorkCodec.node(x)));
        } else if(result instanceof CommandReceipt.ContextWorkTargeted v){
            fields.put("sessionRef",session(v.sessionRef()));fields.put("preparation",ContextWorkCodec.node(MemoryCodec.command(v.preparation())));
        } else if(result instanceof CommandReceipt.MemoryClaimCommitted m){
            fields.put("sessionRef",session(m.sessionRef()));fields.put("claim",MemoryCodec.node(MemoryCodec.claim(m.claim())));fields.put("memoryRevision",text(Long.toString(m.memoryRevision())));
        } else if(result instanceof CommandReceipt.MemorySourceRevoked m){
            fields.put("sessionRef",session(m.sessionRef()));fields.put("memoryScope",text(m.memoryScope().value()));fields.put("source",MemoryCodec.node(MemoryCodec.source(m.source())));fields.put("sourceMaterial",text(m.sourceMaterial()));fields.put("sourceRevision",text(Long.toString(m.sourceRevision())));fields.put("memoryRevision",text(Long.toString(m.memoryRevision())));
        } else if (result instanceof CommandReceipt.ChildWorkAccepted child) {
            fields.put("parentTurn",turn(child.parentTurn()));fields.put("linkCommand",ChildWorkCodec.node(ChildWorkCodec.command(child.linkCommand())));fields.put("goalRevision",text(Long.toString(child.goalRevision())));
        } else if (result instanceof CommandReceipt.ChildWorkTargeted child) {
            fields.put("parentTurn",turn(child.parentTurn()));fields.put("expectedWorkRevision",text(Long.toString(child.expectedWorkRevision())));
        } else if (result instanceof CommandReceipt.SessionForked forked) {
            fields.put("sessionRef",session(forked.sessionRef()));fields.put("source",ForkCodec.node(ForkCodec.source(forked.source())));
            fields.put("targetInitialHistoryHead",text(Long.toString(forked.targetInitialHistoryHead())));
        } else if (result instanceof CommandReceipt.SessionCreated created) {
            fields.put("sessionRef", session(created.sessionRef()));
        } else if (result instanceof CommandReceipt.SessionUpdated updated) {
            fields.put("configuration", SessionConfigurationCodec.node(updated.configuration()));
            fields.put("configurationRef", text(updated.configuration().digest()));
        } else if (result instanceof CommandReceipt.PauseCauseTargeted pause) {
            fields.put("turnRef", turn(pause.turnRef()));
            fields.put("causeRef", PauseControlCodec.causeNode(pause.causeRef()));
        } else if (result instanceof CommandReceipt.TurnAccepted accepted) {
            fields.put("turnRef", turn(accepted.turnRef()));
        } else if (result instanceof CommandReceipt.TurnTargeted targeted) {
            fields.put("turnRef", turn(targeted.turnRef()));
        } else if (result instanceof CommandReceipt.InteractionTargeted targeted) {
            fields.put("interactionRef",
                    RestrictedJcs.object(Map.of("turnRef", turn(targeted.interactionRef().turnRef()), "interactionId",
                            text(targeted.interactionRef().interactionId()))));
        } else if (result instanceof CommandReceipt.SessionBoundaryTargeted boundary) {
            fields.put("sessionRef", session(boundary.sessionRef()));
            fields.put("boundary", text(boundary.boundary().name()));
        } else {
            throw new IllegalArgumentException("Unsupported receipt result");
        }
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value session(SessionRef ref) {
        return RestrictedJcs.object(Map.of("scope", text(ref.scope()), "sessionId", text(ref.sessionId())));
    }

    private static RestrictedJcs.Value turn(TurnRef ref) {
        return RestrictedJcs.object(Map.of("sessionRef", session(ref.sessionRef()), "turnId", text(ref.turnId())));
    }

    private static RestrictedJcs.Value text(String value) {
        return RestrictedJcs.string(value);
    }
}
