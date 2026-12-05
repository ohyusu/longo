package io.github.ohyusu.longo.core.diagnostics;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.core.causal.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.protocol.json.*;
import java.math.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Function;

/**
 * Closed first-party diagnostic wire values shared by original capture and offline verification.
 * Opaque payloads are never recursively rewritten. This is a pure value projection, not an SPI.
 * @hidden
 */
public final class DiagnosticValues {
    public static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final Set<String> LIMIT_NUMBERS = Set.of("maxProviderTurns", "maxToolCalls", "maxInputTokens",
            "maxOutputTokens", "maxOutputCharacters", "maxInputMessages", "maxInputCharacters");
    private DiagnosticValues() {}

    public static String digest(byte[] bytes) {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }

    public static byte[] encode(Map<String, ?> value) { return InternalMaterialCodec.encode(value, MAX_BYTES).bytes(); }
    public static Map<String, Object> read(byte[] bytes) {
        Map<String, Object> result = map(primitive(StrictJsonReader.read(bytes, MAX_BYTES).root()));
        if (!Arrays.equals(bytes, encode(result))) throw invalid();
        return result;
    }
    private static Object primitive(RawJsonValue value) {
        if (value instanceof RawJsonValue.StringValue s) return s.value();
        if (value instanceof RawJsonValue.BooleanValue b) return b.value();
        if (value instanceof RawJsonValue.ArrayValue a) return a.elements().stream().map(DiagnosticValues::primitive).toList();
        if (value instanceof RawJsonValue.ObjectValue o) {
            Map<String, Object> result = new LinkedHashMap<>();
            o.members().forEach((k,v) -> result.put(k, primitive(v))); return Map.copyOf(result);
        }
        throw invalid();
    }
    public static Map<String, Object> map(Object value) { return AgentObservationCodec.map(value, "diagnostic value"); }
    public static Map<String, Object> exact(Object value, String... names) {
        return AgentObservationCodec.exactMap(value, Set.of(names), "diagnostic value");
    }
    public static String text(Map<String, Object> value, String key) { return AgentObservationCodec.text(value, key); }
    public static List<?> list(Object value) { if (!(value instanceof List<?> list)) throw invalid(); return list; }
    static long uint(Object value) {
        if (!(value instanceof String s) || !s.matches("0|[1-9][0-9]{0,18}")) throw invalid();
        try { return Long.parseLong(s); } catch (NumberFormatException e) { throw invalid(); }
    }
    public static int integer(Object value) { return Math.toIntExact(uint(value)); }
    public static String ref(Object value) {
        if (!(value instanceof String s) || !s.matches("sha256:[0-9a-f]{64}")) throw invalid(); return s;
    }
    public static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid diagnostic material"); }

    public static Map<String, Object> usage(ModelUsage value) {
        Map<String, Object> result = new LinkedHashMap<>(AgentObservationCodec.encodeUsage(value));
        result.put("inputTokens", Long.toString(value.inputTokens()));
        result.put("outputTokens", Long.toString(value.outputTokens())); return Map.copyOf(result);
    }
    public static ModelUsage usage(Object value) {
        Map<String, Object> result = new LinkedHashMap<>(map(value));
        result.put("inputTokens", uint(result.get("inputTokens"))); result.put("outputTokens", uint(result.get("outputTokens")));
        return AgentObservationCodec.decodeUsage(result);
    }
    public static Map<String, Object> limits(RunLimits value) {
        Map<String, Object> result = new LinkedHashMap<>(AgentRunLimitsCodec.encode(value));
        for (String key : LIMIT_NUMBERS) result.put(key, result.get(key).toString()); return Map.copyOf(result);
    }
    public static RunLimits limits(Object value) {
        Map<String, Object> result = new LinkedHashMap<>(map(value));
        for (String key : LIMIT_NUMBERS) result.put(key, uint(result.get(key))); return AgentRunLimitsCodec.decode(result);
    }
    public static Map<String, Object> response(ModelResponse value) {
        Map<String, Object> result = new LinkedHashMap<>(AgentObservationCodec.encodeResponse(value));
        result.put("usage", usage(value.usage())); return Map.copyOf(result);
    }
    public static ModelResponse response(Object value) {
        Map<String, Object> result = new LinkedHashMap<>(map(value));
        result.put("usage", AgentObservationCodec.encodeUsage(usage(result.get("usage"))));
        return AgentObservationCodec.decodeResponse(result, "response");
    }
    static Map<String, Object> schema(JsonOutputSchema value) {
        return Map.of("name", value.name(), "description", value.description(), "schema", value.schema(), "dialect", value.dialect().uri());
    }
    static JsonOutputSchema schema(Object value) {
        Map<String,Object> v = exact(value, "name", "description", "schema", "dialect");
        return new JsonOutputSchema(text(v,"name"),text(v,"description"),text(v,"schema"),JsonSchemaDialect.of(text(v,"dialect")));
    }
    /**
     * Projects an immutable loop state into diagnostic fields with ordered message references.
     * The capture owner supplies and validates those references; this projection grants no execution authority.
     *
     * @param state observed loop state whose usage, counters and phase are retained
     * @param messageRef maps each message to its retained diagnostic material reference
     * @return immutable projection with ordered message references and decimal-string counters
     */
    public static Map<String, Object> state(AgentLoopState state, Function<AgentMessage, String> messageRef) {
        return Map.of("messages", state.messages().stream().map(messageRef).toList(), "usage", usage(state.usage()),
                "providerTurns", Integer.toString(state.providerTurns()), "toolCalls", Integer.toString(state.toolCalls()),
                "outputCharacters", Long.toString(state.outputCharacters()), "phase", state.phase().name());
    }
    /**
     * Reconstructs a locally valid loop state from a closed diagnostic projection for offline comparison.
     * Reference syntax and loop invariants are checked; the resolver must verify the material bound to each reference.
     * Reconstruction grants no execution authority and does not establish or revise the original run outcome.
     *
     * @param value closed projection containing message references, usage, decimal counters and phase
     * @param message resolves each SHA-256 reference to its exact verified recorded message
     * @return immutable reconstructed loop state for comparison with deterministic replay
     * @throws IllegalArgumentException when fields, references, counters, phase or transcript invariants are invalid
     * @throws ArithmeticException when a provider-turn or Tool-call count exceeds the integer range
     */
    public static AgentLoopState state(Object value, Function<String, AgentMessage> message) {
        Map<String,Object> v = exact(value,"messages","usage","providerTurns","toolCalls","outputCharacters","phase");
        List<AgentMessage> messages = list(v.get("messages")).stream().map(DiagnosticValues::ref).map(message).toList();
        return AgentLoopState.restore(messages, usage(v.get("usage")), integer(v.get("providerTurns")),
                integer(v.get("toolCalls")), uint(v.get("outputCharacters")), AgentLoopState.Phase.valueOf(text(v,"phase")));
    }
    /**
     * Projects a supplied Provider transition into its observed state and variant-specific decision fields.
     * A rejection retains its classification, a Tool batch retains its next state, and a final candidate yields
     * its final-pending state. This projection neither finalizes the Host run nor establishes its original outcome.
     *
     * @param transition previously computed causal transition to project without rerunning the reducer
     * @param message maps each referenced message to its retained diagnostic material reference
     * @return immutable tagged projection for diagnostic capture or offline comparison
     */
    public static Map<String, Object> decision(AgentCausalReducer.ProviderTransition transition, Function<AgentMessage,String> message) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("observed", state(transition.observedState(), message));
        if (transition instanceof AgentCausalReducer.Rejected rejected) {
            result.put("kind", "REJECTED"); result.put("termination", rejected.termination().name());
            result.put("reasonCode", rejected.reasonCode());
            rejected.schemaName().ifPresent(s -> result.put("schemaName", s));
        } else if (transition instanceof AgentCausalReducer.ToolBatch batch) {
            result.put("kind", "TOOL_BATCH"); result.put("status", batch.status().name());
            result.put("next", state(batch.nextState(), message));
        } else if (transition instanceof AgentCausalReducer.FinalCandidate candidate) {
            result.put("kind", "FINAL_CANDIDATE"); result.put("next", state(candidate.candidate().admit(), message));
        } else throw invalid();
        return Map.copyOf(result);
    }

    public static Map<String,Object> request(ModelRequest request, Function<AgentMessage,String> message) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("messages", request.messages().stream().map(message).toList());
        result.put("tools", request.tools().stream().map(DiagnosticValues::tool).toList());
        result.put("options", option(request.options()));
        request.outputSchema().ifPresent(s -> result.put("outputSchema", schema(s)));
        return Map.copyOf(result);
    }
    public static ModelRequest request(Object value, Function<String,AgentMessage> message) {
        Map<String,Object> v = map(value);
        Set<String> names = v.containsKey("outputSchema") ? Set.of("messages","tools","options","outputSchema") : Set.of("messages","tools","options");
        if (!v.keySet().equals(names)) throw invalid();
        List<AgentMessage> messages = list(v.get("messages")).stream().map(DiagnosticValues::ref).map(message).toList();
        return new ModelRequest(messages, list(v.get("tools")).stream().map(DiagnosticValues::tool).toList(),
                map(unoption(v.get("options"))), v.containsKey("outputSchema") ? Optional.of(schema(v.get("outputSchema"))) : Optional.empty());
    }
    private static Map<String,Object> tool(ModelTool tool) {
        Map<String,Object> v = new LinkedHashMap<>();
        v.put("name",tool.name());v.put("description",tool.description());v.put("outputDialect",tool.outputSchemaDialect().uri());
        tool.outputJsonSchema().ifPresent(s -> v.put("outputSchema",s));
        if (tool.inputContract() instanceof ToolInputContract.JsonSchema j) {
            v.put("input",Map.of("kind","JSON","schema",j.schema(),"dialect",j.dialect().uri()));
        } else if (tool.inputContract() instanceof ToolInputContract.FreeForm f) {
            Map<String,Object> input = new LinkedHashMap<>();input.put("kind","FREE_FORM");
            f.grammar().ifPresent(g -> input.put("grammar",Map.of("syntax",g.syntax().name(),"definition",g.definition())));
            v.put("input", Map.copyOf(input));
        } else throw invalid();
        return Map.copyOf(v);
    }
    private static ModelTool tool(Object value) {
        Map<String,Object> v = map(value);
        if (!v.keySet().equals(v.containsKey("outputSchema") ? Set.of("name","description","outputDialect","outputSchema","input") : Set.of("name","description","outputDialect","input"))) throw invalid();
        Map<String,Object> i = map(v.get("input")); ToolInputContract input;
        if ("JSON".equals(text(i,"kind"))) {
            exact(i,"kind","schema","dialect");input=ToolInputContract.jsonSchema(text(i,"schema"),JsonSchemaDialect.of(text(i,"dialect")));
        } else if ("FREE_FORM".equals(text(i,"kind"))) {
            if (i.containsKey("grammar")) {
                exact(i,"kind","grammar");Map<String,Object> g=exact(i.get("grammar"),"syntax","definition");
                input=ToolInputContract.grammar(ToolInputContract.GrammarSyntax.valueOf(text(g,"syntax")),text(g,"definition"));
            } else { exact(i,"kind");input=ToolInputContract.freeForm(); }
        } else throw invalid();
        return new ModelTool(text(v,"name"),text(v,"description"),input,JsonSchemaDialect.of(text(v,"outputDialect")),
                v.containsKey("outputSchema") ? Optional.of(text(v,"outputSchema")) : Optional.empty());
    }
    // Only the typed ModelRequest.options tree uses tagged numeric values. Metadata/opaque strings are untouched.
    private static Map<String,Object> option(Object value) {
        if (value instanceof String s) return Map.of("kind","STRING","value",s);
        if (value instanceof Boolean b) return Map.of("kind","BOOLEAN","value",b);
        if (value instanceof Number n) return Map.of("kind",n.getClass().getSimpleName(),"value",n.toString());
        if (value instanceof List<?> l) return Map.of("kind","ARRAY","value",l.stream().map(DiagnosticValues::option).toList());
        if (value instanceof Map<?,?> m) {
            Map<String,Object> v = new LinkedHashMap<>();m.forEach((k,item)->{if (!(k instanceof String key)) throw invalid();v.put(key,option(item));});
            return Map.of("kind","OBJECT","value",Map.copyOf(v));
        }
        throw invalid();
    }
    private static Object unoption(Object value) {
        Map<String,Object> v=exact(value,"kind","value");Object item=v.get("value");
        return switch(text(v,"kind")) {
            case "STRING" -> text(v,"value");
            case "BOOLEAN" -> {if (!(item instanceof Boolean)) throw invalid();yield item;}
            case "Byte" -> Byte.valueOf(text(v,"value")); case "Short" -> Short.valueOf(text(v,"value"));
            case "Integer" -> Integer.valueOf(text(v,"value")); case "Long" -> Long.valueOf(text(v,"value"));
            case "BigInteger" -> new BigInteger(text(v,"value"));case "BigDecimal" -> new BigDecimal(text(v,"value"));
            case "Float" -> Float.valueOf(text(v,"value"));case "Double" -> Double.valueOf(text(v,"value"));
            case "ARRAY" -> list(item).stream().map(DiagnosticValues::unoption).toList();
            case "OBJECT" -> {Map<String,Object> result=new LinkedHashMap<>();map(item).forEach((k,x)->result.put(k,unoption(x)));yield Map.copyOf(result);}
            default -> throw invalid();
        };
    }
}
