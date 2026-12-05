package io.github.ohyusu.longo.api.wire;

import java.util.LinkedHashMap;
import io.github.ohyusu.longo.api.session.*;
import java.util.Map;

/** Shared exact pause-cause encoding. No authority or defaults. @hidden */
public final class PauseControlCodec {
    private PauseControlCodec() {}
    /**
     * Projects an exact pause cause into its Turn and original pause-command references.
     *
     * @param value complete retained pause-cause identity
     * @return immutable primitive map preserving all Session and command scope components
     */
    public static Map<String,Object> cause(PauseCauseRef value) {
        return Map.of("turnRef", Map.of("sessionRef", Map.of("scope", value.turnRef().sessionRef().scope(),
                "sessionId", value.turnRef().sessionRef().sessionId()), "turnId", value.turnRef().turnId()),
                "pauseCommandRef", Map.of("scope", value.pauseCommandRef().scope(), "commandId", value.pauseCommandRef().commandId()));
    }
    static RestrictedJcs.Value causeNode(PauseCauseRef value) { return node(cause(value)); }
    static RestrictedJcs.Value requestNode(PauseTurnRequest value) {
        return RestrictedJcs.object(Map.of("reason", RestrictedJcs.string(value.reason())));
    }
    static RestrictedJcs.Value requestNode(ResumeTurnRequest value) {
        return RestrictedJcs.object(Map.of("causeRef", causeNode(value.causeRef())));
    }
    private static RestrictedJcs.Value node(Object value) {
        if (value instanceof String text) return RestrictedJcs.string(text);
        if (value instanceof Map<?,?> map) {
            var fields = new LinkedHashMap<String,RestrictedJcs.Value>();
            map.forEach((key,item) -> fields.put((String)key,node(item)));
            return RestrictedJcs.object(fields);
        }
        throw new IllegalArgumentException("Unsupported pause node");
    }
}
