package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedCallView;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.Set;

/**
 * Closed shape and local joins of the one defined prepared-call view.
 */
final class PreparedCallViewReaderV1 {
    private static final Set<String> NO_FIELDS = Set.of();
    private static final Set<String> FIELDS = Set.of("schema", "kind", "interactionRef", "interactionRevision",
            "preparedCallRef", "releaseRef", "toolBindingId", "implementationArtifactRef", "implementationEntrypoint",
            "implementationAbi", "sqlTemplateRef", "resource", "finalParameters", "operation", "effectKind",
            "recoveryKind", "callExpiresAt", "approvalDeadline");
    private static final Set<String> INTERACTION_FIELDS = Set.of("turnRef", "interactionId");
    private static final Set<String> TURN_FIELDS = Set.of("sessionRef", "turnId");
    private static final Set<String> SESSION_FIELDS = Set.of("scope", "sessionId");
    private static final Set<String> RESOURCE_FIELDS =
            Set.of("targetAuthorityId", "tenantId", "applicationId", "accountId", "namespace", "resourceId", "kind");
    private static final Set<String> PARAMETER_FIELDS =
            Set.of("orderId", "amountMinor", "currency", "expectedOrderVersion");
    private static final Set<String> OPERATION_FIELDS = Set.of("identity", "intentRef");
    private static final Set<String> BUSINESS_KEY_FIELDS =
            Set.of("targetAuthorityId", "tenantId", "applicationId", "namespace", "businessKey");

    private PreparedCallViewReaderV1() {
    }

    static PreparedCallView read(RawJsonValue.ObjectValue root) {
        try {
            return readValue(root);
        } catch (IllegalArgumentException failure) {
            // Structural and local association errors are not carrier gaps.
            throw JsonFields.invalid();
        }
    }

    private static PreparedCallView readValue(RawJsonValue.ObjectValue root) {
        JsonFields.exact(root, FIELDS, NO_FIELDS);
        constant(root, "kind", "PG_REFUND_EXACT");
        constant(root, "effectKind", "WRITE");
        constant(root, "recoveryKind", "QUERY_ORIGINAL_PERMANENT_RECEIPT");
        InteractionRef interaction = interaction(object(root, "interactionRef"));
        long revision = JsonFields.positiveCount(JsonFields.required(root, "interactionRevision"));
        String preparedCallRef = digest(root, "preparedCallRef");
        PreparedCallView.Implementation implementation = PreparedCallView.Implementation.of(digest(root, "releaseRef"),
                opaque(root, "toolBindingId"), digest(root, "implementationArtifactRef"),
                entrypoint(JsonFields.required(root, "implementationEntrypoint")), opaque(root, "implementationAbi"),
                digest(root, "sqlTemplateRef"));
        PreparedCallView.TargetResource resource = resource(object(root, "resource"));
        PreparedCallView.RefundParameters parameters = parameters(object(root, "finalParameters"));
        PreparedCallView.Operation operation = operation(object(root, "operation"));
        Instant expires = JsonFields.microInstant(JsonFields.required(root, "callExpiresAt"));
        Instant deadline = JsonFields.microInstant(JsonFields.required(root, "approvalDeadline"));
        // The typed factory enforces exactly the specified local joins. It does
        // not resolve the prepared call, release, resource or permanent receipt.
        return PreparedCallView.pgRefundExact(interaction, revision, preparedCallRef, implementation, resource,
                parameters, operation, expires, deadline);
    }

    private static InteractionRef interaction(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, INTERACTION_FIELDS, NO_FIELDS);
        RawJsonValue.ObjectValue turn = object(value, "turnRef");
        JsonFields.exact(turn, TURN_FIELDS, NO_FIELDS);
        RawJsonValue.ObjectValue session = object(turn, "sessionRef");
        JsonFields.exact(session, SESSION_FIELDS, NO_FIELDS);
        return InteractionRef.of(TurnRef.of(SessionRef.of(opaque(session, "scope"), opaque(session, "sessionId")),
                        opaque(turn, "turnId")), opaque(value, "interactionId"));
    }

    private static PreparedCallView.TargetResource resource(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, RESOURCE_FIELDS, NO_FIELDS);
        constant(value, "kind", "ORDER");
        return PreparedCallView.TargetResource.of(opaque(value, "targetAuthorityId"), opaque(value, "tenantId"),
                opaque(value, "applicationId"), opaque(value, "accountId"), opaque(value, "namespace"),
                opaque(value, "resourceId"));
    }

    private static PreparedCallView.RefundParameters parameters(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, PARAMETER_FIELDS, NO_FIELDS);
        constant(value, "currency", "CNY");
        return PreparedCallView.RefundParameters.of(opaque(value, "orderId"),
                JsonFields.positiveCount(JsonFields.required(value, "amountMinor")),
                JsonFields.wideUInt(JsonFields.required(value, "expectedOrderVersion")));
    }

    private static PreparedCallView.Operation operation(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, OPERATION_FIELDS, NO_FIELDS);
        RawJsonValue.ObjectValue identity = object(value, "identity");
        JsonFields.exact(identity, BUSINESS_KEY_FIELDS, NO_FIELDS);
        PreparedCallView.BusinessKey key = PreparedCallView.BusinessKey.of(opaque(identity, "targetAuthorityId"),
                opaque(identity, "tenantId"), opaque(identity, "applicationId"), opaque(identity, "namespace"),
                opaque(identity, "businessKey"));
        return PreparedCallView.Operation.of(key, digest(value, "intentRef"));
    }

    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue source, String field) {
        return JsonFields.object(JsonFields.required(source, field));
    }

    private static String opaque(RawJsonValue.ObjectValue source, String field) {
        return JsonFields.scalar(JsonFields.required(source, field), text -> WireScalars.opaqueRef(text, field));
    }

    private static String digest(RawJsonValue.ObjectValue source, String field) {
        return JsonFields.scalar(JsonFields.required(source, field), text -> WireScalars.digest(text, field));
    }

    private static String entrypoint(RawJsonValue value) {
        String text = JsonFields.scalar(value, source -> WireScalars.unicode(source, "implementationEntrypoint", 512));
        if (text.isEmpty()) {
            throw JsonFields.invalid();
        }
        return text;
    }

    private static void constant(RawJsonValue.ObjectValue source, String field, String expected) {
        if (!expected.equals(JsonFields.string(JsonFields.required(source, field)))) {
            throw JsonFields.invalid();
        }
    }
}
