package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.ArtifactDescriptor;
import io.github.ohyusu.longo.api.session.EffectEvidence;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedCallView;
import io.github.ohyusu.longo.api.session.PreparedOperationView;
import io.github.ohyusu.longo.api.session.PreparedWorkspaceView;
import io.github.ohyusu.longo.api.session.PreparedBusinessView;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure first-party writers for typed public content material formats.
 *
 * <p>This is an unstable internal implementation, not a supported extension
 * contract. A successful encoding establishes the outer shape, bytes and
 * digest only. It does not validate inner structured JSON, resolve resources,
 * establish current authorization or adopt an execution result.</p>
 */
public final class PublicContentCodec {
    /**
     * Maximum length of one complete encoded material, including JSON overhead.
     */
    public static final int MAX_MATERIAL_BYTES = 16 * 1_024 * 1_024;
    /** Maximum complete public effect-evidence material size in canonical UTF-8 bytes. */
    public static final int MAX_EFFECT_EVIDENCE_BYTES = 16 * 1_024;
    private static final int MAX_PARTS = 256;
    private static final int MAX_TEXT_SCALARS = 4_194_304;

    private PublicContentCodec() {
    }

    /**
     * Encodes ordered message content as message-payload/v1 material.
     *
     * <p>Existing Java carriers may impose narrower bounds than the wire
     * scalar domain. Resource locators are never opened. An embedded resource
     * can fit its carrier limit and still exceed the final material limit after
     * Base64 and JSON encoding.</p>
     *
     * @param content nonempty ordered content, defensively copied
     * @return exact canonical UTF-8 bytes and their content digest
     */
    public static CanonicalMaterial messagePayload(List<MessageContent> content) {
        List<MessageContent> copy = ContentNodes.copyMessageContent(content);
        ContentNodes.Budget budget = new ContentNodes.Budget(MAX_MATERIAL_BYTES);
        ContentNodes.includeMessageContent(budget, copy);
        return material(Map.of("schema", RestrictedJcs.string("compileflow-agent.message-payload/v1"), "content",
                ContentNodes.messageContent(copy)));
    }

    /**
     * Encodes narrow tool-result content as tool-result-payload/v1 material.
     *
     * <p>The structured JSON value remains an exact string. Its inner syntax
     * and business numbers are neither parsed nor rewritten by this method.</p>
     *
     * @param payload immutable narrow tool content
     * @return exact canonical UTF-8 bytes and their content digest
     */
    public static CanonicalMaterial toolResultPayload(ToolResultPayload payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.parts().size() > MAX_PARTS || payload.parts().isEmpty() && payload.structuredJson().isEmpty()) {
            throw new IllegalArgumentException("tool payload requires content within the part limit");
        }
        ContentNodes.Budget budget = new ContentNodes.Budget(MAX_MATERIAL_BYTES);
        payload.structuredJson().ifPresent(budget::include);
        ContentNodes.includeToolParts(budget, payload.parts());
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("schema", RestrictedJcs.string("compileflow-agent.tool-result-payload/v1"));
        fields.put("parts", ContentNodes.toolParts(payload.parts()));
        payload.structuredJson().ifPresent(value -> {
            WireScalars.unicode(value, "structuredJson", MAX_TEXT_SCALARS);
            if (value.isEmpty()) {
                throw new IllegalArgumentException("structuredJson must not be empty");
            }
            fields.put("structuredJson", RestrictedJcs.string(value));
        });
        return material(fields);
    }

    /**
     * Encodes an artifact descriptor without fetching the referenced artifact.
     *
     * @param descriptor exact structural metadata for the artifact bytes
     * @return canonical descriptor material, whose identity is distinct from the artifact identity
     */
    public static CanonicalMaterial artifactDescriptor(ArtifactDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor");
        return material(Map.of("schema", RestrictedJcs.string("compileflow-agent.output-artifact/v1"), "artifactId",
                RestrictedJcs.string(descriptor.artifactId()), "mediaType", RestrictedJcs.string(descriptor.mediaType()),
                "byteLength", count(descriptor.byteLength()), "contentDigest",
                RestrictedJcs.string(descriptor.contentDigest()), "locator",
                ContentNodes.referenceResource(descriptor.locator())));
    }

    /**
     * Encodes a closed public prepared view without authenticating its source.
     *
     * <p>The original PG branch retains its v1 bytes. Workspace branches use v2 and
     * disclose private input identities only. Every Interaction ancestor is retained,
     * including scope. The result never
     * proves approval, permission, dispatch or an actual PreparedCall/Release join.</p>
     *
     * @param view exact structural view with all required approval information
     * @return exact canonical view bytes and their digest, not the original PreparedCall digest
     */
    public static CanonicalMaterial preparedCallView(PreparedOperationView view) {
        Objects.requireNonNull(view, "view");
        if (view instanceof PreparedBusinessView business) return businessPreparedCallView(business);
        if (view instanceof PreparedWorkspaceView workspace) {
            return workspacePreparedCallView(workspace);
        }
        return pgPreparedCallView((PreparedCallView) view);
    }

    private static CanonicalMaterial businessPreparedCallView(PreparedBusinessView view) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("schema", RestrictedJcs.string(PreparedBusinessView.SCHEMA));
        fields.put("kind", RestrictedJcs.string(PreparedBusinessView.KIND));
        fields.put("interactionRef", interactionRef(view.interactionRef()));
        fields.put("interactionRevision", count(view.interactionRevision()));
        fields.put("preparedCallRef", RestrictedJcs.string(view.preparedCallRef()));
        var i = view.implementation();
        fields.put("releaseRef", RestrictedJcs.string(i.releaseRef()));
        fields.put("toolBindingId", RestrictedJcs.string(i.toolBindingId()));
        fields.put("implementationArtifactRef", RestrictedJcs.string(i.implementationArtifactRef()));
        fields.put("implementationEntrypoint", RestrictedJcs.string(i.implementationEntrypoint()));
        fields.put("implementationAbi", RestrictedJcs.string(i.implementationAbi()));
        var t = view.target();
        fields.put("target", RestrictedJcs.object(Map.of("authorityId", RestrictedJcs.string(t.authorityId()),
                "tenantId", RestrictedJcs.string(t.tenantId()), "applicationId", RestrictedJcs.string(t.applicationId()),
                "accountId", RestrictedJcs.string(t.accountId()), "namespace", RestrictedJcs.string(t.namespace()),
                "kind", RestrictedJcs.string(t.kind()), "resourceId", RestrictedJcs.string(t.resourceId()))));
        fields.put("businessScope", RestrictedJcs.string(view.businessScope()));
        fields.put("businessKey", RestrictedJcs.string(view.businessKey()));
        fields.put("intentDigest", RestrictedJcs.string(view.intentDigest()));
        fields.put("finalInput", RestrictedJcs.string(view.finalInput()));
        fields.put("effectKind", RestrictedJcs.string("WRITE"));
        fields.put("recoveryKind", RestrictedJcs.string(PreparedBusinessView.RECOVERY_KIND));
        fields.put("callExpiresAt", RestrictedJcs.string(WireScalars.microInstant(view.callExpiresAt())));
        fields.put("approvalDeadline", RestrictedJcs.string(WireScalars.microInstant(view.approvalDeadline())));
        return material(fields);
    }

    private static CanonicalMaterial pgPreparedCallView(PreparedCallView view) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("schema", RestrictedJcs.string("compileflow-agent.prepared-call-view/v1"));
        fields.put("kind", RestrictedJcs.string("PG_REFUND_EXACT"));
        fields.put("interactionRef", interactionRef(view.interactionRef()));
        fields.put("interactionRevision", count(view.interactionRevision()));
        fields.put("preparedCallRef", RestrictedJcs.string(view.preparedCallRef()));
        PreparedCallView.Implementation implementation = view.implementation();
        fields.put("releaseRef", RestrictedJcs.string(implementation.releaseRef()));
        fields.put("toolBindingId", RestrictedJcs.string(implementation.toolBindingId()));
        fields.put("implementationArtifactRef", RestrictedJcs.string(implementation.implementationArtifactRef()));
        fields.put("implementationEntrypoint", RestrictedJcs.string(implementation.implementationEntrypoint()));
        fields.put("implementationAbi", RestrictedJcs.string(implementation.implementationAbi()));
        fields.put("sqlTemplateRef", RestrictedJcs.string(implementation.sqlTemplateRef()));
        fields.put("resource", targetResource(view.resource()));
        fields.put("finalParameters", refundParameters(view.finalParameters()));
        fields.put("operation", operation(view.operation()));
        fields.put("effectKind", RestrictedJcs.string("WRITE"));
        fields.put("recoveryKind", RestrictedJcs.string("QUERY_ORIGINAL_PERMANENT_RECEIPT"));
        fields.put("callExpiresAt", RestrictedJcs.string(WireScalars.microInstant(view.callExpiresAt())));
        fields.put("approvalDeadline", RestrictedJcs.string(WireScalars.microInstant(view.approvalDeadline())));
        return material(fields);
    }

    private static CanonicalMaterial workspacePreparedCallView(PreparedWorkspaceView view) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("schema", RestrictedJcs.string(PreparedWorkspaceView.SCHEMA));
        fields.put("kind", RestrictedJcs.string(view.kind()));
        fields.put("interactionRef", interactionRef(view.interactionRef()));
        fields.put("interactionRevision", count(view.interactionRevision()));
        fields.put("preparedCallRef", RestrictedJcs.string(view.preparedCallRef()));
        var implementation = view.implementation();
        fields.put("releaseRef", RestrictedJcs.string(implementation.releaseRef()));
        fields.put("toolBindingId", RestrictedJcs.string(implementation.toolBindingId()));
        fields.put("implementationArtifactRef", RestrictedJcs.string(implementation.implementationArtifactRef()));
        fields.put("implementationEntrypoint", RestrictedJcs.string(implementation.implementationEntrypoint()));
        fields.put("implementationAbi", RestrictedJcs.string(implementation.implementationAbi()));
        var target = view.target();
        fields.put("target", RestrictedJcs.object(Map.of(
                "sessionRef", RestrictedJcs.object(Map.of("scope", RestrictedJcs.string(target.sessionRef().scope()),
                        "sessionId", RestrictedJcs.string(target.sessionRef().sessionId()))),
                "storeId", RestrictedJcs.string(target.storeId()),
                "resourceOperationId", RestrictedJcs.string(target.resourceOperationId()),
                "planDigest", RestrictedJcs.string(target.planDigest()),
                "executionDomainRef", RestrictedJcs.string(target.executionDomainRef()))));
        fields.put("expectedWorkspaceDigest", RestrictedJcs.string(view.expectedWorkspaceDigest()));
        if (view.operation() instanceof PreparedWorkspaceView.Mutation mutation) {
            fields.put("changes", RestrictedJcs.array(mutation.changes().stream().map(change ->
                    RestrictedJcs.object(Map.of("path", RestrictedJcs.string(change.path()),
                            "before", workspaceFileState(change.before()),
                            "after", workspaceFileState(change.after())))).toList()));
            fields.put("createdDirectories", RestrictedJcs.array(mutation.createdDirectories().stream()
                    .map(RestrictedJcs::string).toList()));
        } else {
            var command = (PreparedWorkspaceView.Command) view.operation();
            fields.put("command", RestrictedJcs.object(Map.of(
                    "mode", RestrictedJcs.string(command.mode()),
                    "argv", RestrictedJcs.array(command.argv().stream().map(RestrictedJcs::string).toList()),
                    "cwd", RestrictedJcs.string(command.cwd()),
                    "stdin", workspaceContentReference(command.stdin()),
                    "environment", workspaceContentReference(command.environment()),
                    "runner", workspaceContentReference(command.runner()),
                    "requestedTimeout", RestrictedJcs.string(command.requestedTimeout().toString()),
                    "effectiveTimeout", RestrictedJcs.string(command.effectiveTimeout().toString()),
                    "timeoutSource", RestrictedJcs.string(command.timeoutSource()))));
        }
        fields.put("effectKind", RestrictedJcs.string("WRITE"));
        fields.put("recoveryKind", RestrictedJcs.string(PreparedWorkspaceView.RECOVERY_KIND));
        fields.put("callExpiresAt", RestrictedJcs.string(WireScalars.microInstant(view.callExpiresAt())));
        fields.put("approvalDeadline", RestrictedJcs.string(WireScalars.microInstant(view.approvalDeadline())));
        return material(fields);
    }

    private static RestrictedJcs.Value workspaceContentReference(PreparedWorkspaceView.ContentReference ref) {
        return RestrictedJcs.object(Map.of("digest", RestrictedJcs.string(ref.digest()),
                "byteLength", count(ref.byteLength())));
    }

    private static RestrictedJcs.Value workspaceFileState(PreparedWorkspaceView.FileState state) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("kind", RestrictedJcs.string(state.kind().name()));
        state.content().ifPresent(content -> fields.put("content", workspaceContentReference(content)));
        fields.put("permissions", RestrictedJcs.array(state.permissions().stream().map(Enum::name).sorted()
                .map(RestrictedJcs::string).toList()));
        return RestrictedJcs.object(fields);
    }

    /**
     * Encodes a public evidence view; it neither resolves nor discloses the referenced source material.
     *
     * @param evidence immutable public evidence declaration with its original source references
     * @return bounded canonical evidence bytes and their content digest
     */
    public static CanonicalMaterial effectEvidence(EffectEvidence evidence) {
        Objects.requireNonNull(evidence, "evidence");
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("schema", RestrictedJcs.string(EffectEvidence.SCHEMA));
        fields.put("operationRef",
                RestrictedJcs.object(Map.of("scope", RestrictedJcs.string(evidence.operationRef().scope()),
                        "operationId", RestrictedJcs.string(evidence.operationRef().operationId()))));
        fields.put("effectKind", RestrictedJcs.string(evidence.effectKind().name()));
        fields.put("effectKnowledge", RestrictedJcs.string(evidence.effectKnowledge().name()));
        fields.put("dispatchKnowledge", RestrictedJcs.string(evidence.dispatchKnowledge().name()));
        fields.put("basis", RestrictedJcs.string(evidence.basis().name()));
        fields.put("sourceRefs", RestrictedJcs.array(evidence
                    .sourceRefs()
                    .stream()
                    .map(RestrictedJcs::string)
                    .toList()));
        fields.put("observedAt", RestrictedJcs.string(WireScalars.microInstant(evidence.observedAt())));
        return new CanonicalMaterial(RestrictedJcs.encode(RestrictedJcs.object(fields), MAX_EFFECT_EVIDENCE_BYTES));
    }

    private static RestrictedJcs.Value interactionRef(InteractionRef ref) {
        TurnRef turn = ref.turnRef();
        SessionRef session = turn.sessionRef();
        RestrictedJcs.Value sessionNode = RestrictedJcs.object(Map.of("scope", RestrictedJcs.string(session.scope()),
                "sessionId", RestrictedJcs.string(session.sessionId())));
        RestrictedJcs.Value turnNode =
                RestrictedJcs.object(Map.of("sessionRef", sessionNode, "turnId", RestrictedJcs.string(turn.turnId())));
        return RestrictedJcs.object(Map.of("turnRef", turnNode, "interactionId",
                RestrictedJcs.string(ref.interactionId())));
    }

    private static RestrictedJcs.Value targetResource(PreparedCallView.TargetResource resource) {
        return RestrictedJcs.object(Map.of("targetAuthorityId", RestrictedJcs.string(resource.targetAuthorityId()),
                "tenantId", RestrictedJcs.string(resource.tenantId()), "applicationId",
                RestrictedJcs.string(resource.applicationId()), "accountId", RestrictedJcs.string(resource.accountId()),
                "namespace", RestrictedJcs.string(resource.namespace()), "resourceId",
                RestrictedJcs.string(resource.resourceId()), "kind", RestrictedJcs.string("ORDER")));
    }

    private static RestrictedJcs.Value refundParameters(PreparedCallView.RefundParameters parameters) {
        return RestrictedJcs.object(Map.of("orderId", RestrictedJcs.string(parameters.orderId()), "amountMinor",
                count(parameters.amountMinor()), "expectedOrderVersion", count(parameters.expectedOrderVersion()),
                "currency", RestrictedJcs.string("CNY")));
    }

    private static RestrictedJcs.Value operation(PreparedCallView.Operation operation) {
        PreparedCallView.BusinessKey identity = operation.identity();
        RestrictedJcs.Value key = RestrictedJcs.object(Map.of("targetAuthorityId",
                RestrictedJcs.string(identity.targetAuthorityId()), "tenantId",
                RestrictedJcs.string(identity.tenantId()), "applicationId",
                RestrictedJcs.string(identity.applicationId()), "namespace", RestrictedJcs.string(identity.namespace()),
                "businessKey", RestrictedJcs.string(identity.businessKey())));
        return RestrictedJcs.object(Map.of("identity", key, "intentRef", RestrictedJcs.string(operation.intentRef())));
    }

    private static RestrictedJcs.Value count(long value) {
        return RestrictedJcs.string(Long.toString(value));
    }

    private static CanonicalMaterial material(Map<String, RestrictedJcs.Value> fields) {
        return new CanonicalMaterial(RestrictedJcs.encode(RestrictedJcs.object(fields), MAX_MATERIAL_BYTES));
    }
}
