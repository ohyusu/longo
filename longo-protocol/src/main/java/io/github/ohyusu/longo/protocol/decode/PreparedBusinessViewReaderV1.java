package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedBusinessView;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.DateTimeException;
import java.util.Set;

/** Closed business display reader. Reading grants no approval or access to the target. */
final class PreparedBusinessViewReaderV1 {
    private static final Set<String> FIELDS = Set.of("schema", "kind", "interactionRef", "interactionRevision",
            "preparedCallRef", "releaseRef", "toolBindingId", "implementationArtifactRef",
            "implementationEntrypoint", "implementationAbi", "target", "businessScope", "businessKey",
            "intentDigest", "finalInput", "effectKind", "recoveryKind", "callExpiresAt", "approvalDeadline");

    private PreparedBusinessViewReaderV1() {
    }

    static PreparedBusinessView read(RawJsonValue.ObjectValue root) {
        try {
            JsonFields.exact(root, FIELDS, Set.of());
            constant(root, "schema", PreparedBusinessView.SCHEMA);
            constant(root, "kind", PreparedBusinessView.KIND);
            constant(root, "effectKind", "WRITE");
            constant(root, "recoveryKind", PreparedBusinessView.RECOVERY_KIND);
            var implementation = new PreparedBusinessView.Implementation(text(root, "releaseRef"),
                    text(root, "toolBindingId"), text(root, "implementationArtifactRef"),
                    text(root, "implementationEntrypoint"), text(root, "implementationAbi"));
            return new PreparedBusinessView(interaction(object(root, "interactionRef")),
                    JsonFields.positiveCount(JsonFields.required(root, "interactionRevision")),
                    text(root, "preparedCallRef"), implementation, target(object(root, "target")),
                    text(root, "businessScope"), text(root, "businessKey"), text(root, "intentDigest"),
                    text(root, "finalInput"), JsonFields.microInstant(JsonFields.required(root, "callExpiresAt")),
                    JsonFields.microInstant(JsonFields.required(root, "approvalDeadline")));
        } catch (IllegalArgumentException | DateTimeException invalid) {
            // Keep untrusted keys, input and parser details out of the failure.
            throw JsonFields.invalid();
        }
    }

    private static InteractionRef interaction(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("turnRef", "interactionId"), Set.of());
        var turn = object(value, "turnRef");
        JsonFields.exact(turn, Set.of("sessionRef", "turnId"), Set.of());
        var session = object(turn, "sessionRef");
        JsonFields.exact(session, Set.of("scope", "sessionId"), Set.of());
        return InteractionRef.of(TurnRef.of(SessionRef.of(text(session, "scope"), text(session, "sessionId")),
                text(turn, "turnId")), text(value, "interactionId"));
    }

    private static PreparedBusinessView.Target target(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("authorityId", "tenantId", "applicationId", "accountId", "namespace",
                "kind", "resourceId"), Set.of());
        return new PreparedBusinessView.Target(text(value, "authorityId"), text(value, "tenantId"),
                text(value, "applicationId"), text(value, "accountId"), text(value, "namespace"),
                text(value, "kind"), text(value, "resourceId"));
    }

    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue source, String field) {
        return JsonFields.object(JsonFields.required(source, field));
    }

    private static String text(RawJsonValue.ObjectValue source, String field) {
        return JsonFields.string(JsonFields.required(source, field));
    }

    private static void constant(RawJsonValue.ObjectValue source, String field, String expected) {
        if (!expected.equals(text(source, field))) {
            throw JsonFields.invalid();
        }
    }
}
