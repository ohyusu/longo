package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Set;

/** Closed pause request/reference reader, without current authorization. @hidden */
public final class PauseControlReader {
    private PauseControlReader() {}
    /**
     * Reads the closed pause-request body without applying or authorizing the pause.
     *
     * @param body strictly parsed object containing only the pause reason
     * @return validated request to add a user pause cause
     */
    public static PauseTurnRequest pause(RawJsonValue.ObjectValue body) {
        JsonFields.exact(body, Set.of("reason"), Set.of());
        return new PauseTurnRequest(text(body,"reason"));
    }
    /**
     * Reads the closed resume-request body identifying one exact pause cause.
     *
     * @param body strictly parsed object containing only the cause reference
     * @return request to release the named cause, without a release or authorization proof
     */
    public static ResumeTurnRequest resume(RawJsonValue.ObjectValue body) {
        JsonFields.exact(body, Set.of("causeRef"), Set.of());
        return new ResumeTurnRequest(cause(obj(body,"causeRef")));
    }
    /**
     * Reads a pause-cause identity and validates its nested reference structure.
     *
     * @param value strictly parsed cause object with an exact Turn and original pause command
     * @return locally consistent cause reference, without proof that the cause exists
     */
    public static PauseCauseRef cause(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("turnRef","pauseCommandRef"), Set.of());
        var t=obj(value,"turnRef"); JsonFields.exact(t,Set.of("sessionRef","turnId"),Set.of());
        var s=obj(t,"sessionRef"); JsonFields.exact(s,Set.of("scope","sessionId"),Set.of());
        var c=obj(value,"pauseCommandRef"); JsonFields.exact(c,Set.of("scope","commandId"),Set.of());
        return PauseCauseRef.of(TurnRef.of(SessionRef.of(text(s,"scope"),text(s,"sessionId")),text(t,"turnId")),
                CommandRef.of(text(c,"scope"),text(c,"commandId")));
    }
    private static String text(RawJsonValue.ObjectValue value,String key) { return JsonFields.string(JsonFields.required(value,key)); }
    private static RawJsonValue.ObjectValue obj(RawJsonValue.ObjectValue value,String key) { return JsonFields.object(JsonFields.required(value,key)); }
}
