package example.campaign;

import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Conditional campaign publication through the original Managed approval and receipt bridge.
 * The actual mutation and receipt remain on CampaignTarget's single PostgreSQL transaction.
 * Permissions are an explicit local example policy, not enterprise identity-system integration.
 */
public final class ManagedCampaignAdapter implements ManagedBusinessAdapter {
    public record Permissions(long revision, Set<ActorRef> submitters, Set<ActorRef> approvers,
            Set<ActorRef> readers, Set<ActorRef> executors, boolean dispatchEnabled, boolean receiptEnabled) {
        public Permissions {
            if (revision < 1) throw new IllegalArgumentException("Positive permission revision required");
            submitters = Set.copyOf(submitters); approvers = Set.copyOf(approvers);
            readers = Set.copyOf(readers); executors = Set.copyOf(executors);
        }
        @Override public String toString() { return "CampaignPermissions[redacted]"; }
    }

    private final CampaignTarget target;
    private final TargetResource resource;
    private final Supplier<Permissions> permissions;
    private final boolean includeDispatchReceipt, includeQueryReceipt;
    private final Runnable afterQuery;
    final java.util.concurrent.atomic.AtomicInteger dispatchCalls=new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger receiptQueries=new java.util.concurrent.atomic.AtomicInteger();

    public ManagedCampaignAdapter(CampaignTarget target, TargetResource resource, Supplier<Permissions> permissions,
            boolean includeDispatchReceipt, boolean includeQueryReceipt, Runnable afterQuery) {
        this.target = Objects.requireNonNull(target); this.resource = Objects.requireNonNull(resource);
        this.permissions = Objects.requireNonNull(permissions);
        this.includeDispatchReceipt=includeDispatchReceipt; this.includeQueryReceipt=includeQueryReceipt;
        this.afterQuery=Objects.requireNonNull(afterQuery);
        if (!resource.kind().equals("CAMPAIGN") || !resource.resourceId().equals(target.campaignId))
            throw new IllegalArgumentException("The exact campaign target is required");
    }

    @Override public BusinessOperation identify(ToolCall finalCall, CommandIntentInput.Submit originalSubmit) {
        Objects.requireNonNull(originalSubmit);
        if (!finalCall.toolName().equals("publishCampaign") || !(finalCall.input() instanceof ToolInput.Json))
            throw new IllegalArgumentException("Exact campaign JSON Tool required");
        var body = CampaignTarget.JSON.readTree(finalCall.input().raw());
        if (!body.isObject() || body.size() != 3 || !body.has("campaignId") || !body.has("expectedRevision")
                || !body.has("contentDigest") || !body.get("campaignId").isTextual()
                || !target.campaignId.equals(body.get("campaignId").asText())
                || !body.get("expectedRevision").isIntegralNumber() || !body.get("expectedRevision").canConvertToLong()
                || body.get("expectedRevision").longValue() < 1 || !body.get("contentDigest").isTextual()
                || !body.get("contentDigest").asText().matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Exact conditional campaign input required");
        return new BusinessOperation(target.scope, target.campaignId, target.businessKey,
                BusinessOperation.digest(target.scope, target.campaignId, target.businessKey,
                        finalCall.toolName(), "Json", finalCall.input().raw()));
    }

    @Override public boolean permitsDispatch(VerifiedBusinessDispatch original) {
        var current = current();
        return target.writesAllowed && current.dispatchEnabled() && matches(original.prepared())
                && current.submitters().contains(original.approval().submitTrust().actor())
                && current.approvers().contains(original.approval().approverTrust().actor())
                && current.executors().contains(original.executor());
    }

    @Override public BusinessProof execute(VerifiedBusinessDispatch original, DurableEffectContext attempt) {
        dispatchCalls.incrementAndGet();
        // Fast rejection before I/O; the target transaction performs the final current policy read.
        if (!permitsDispatch(original))
            return BusinessProof.result(original.prepared().operation(), ToolResult.terminalFailure(
                    "campaign.authorization_revoked", "Campaign publication is no longer authorized"));
        BusinessProof proof=target.executeReceipt(resource, original.prepared().operation(), original.invocation(),
                () -> permitsDispatch(original));
        return includeDispatchReceipt?proof:withoutReceipt(proof);
    }

    @Override public boolean permitsReceipt(VerifiedBusinessReconciliation original) {
        var current = current();
        return current.receiptEnabled() && current.executors().contains(original.executor())
                && matches(original.prepared());
    }

    @Override public BusinessProof queryReceipt(VerifiedBusinessReconciliation original) {
        receiptQueries.incrementAndGet();
        if (!permitsReceipt(original))
            return BusinessProof.unresolved(original.prepared().operation(), BusinessProof.Kind.UNVERIFIABLE);
        // No identify, execute, allocation or new business key occurs on this path.
        BusinessProof proof=target.receipts().queryReceipt(resource, original.prepared().operation());
        afterQuery.run();
        return includeQueryReceipt?proof:withoutReceipt(proof);
    }

    @Override public String viewRef(CommandIntentInput.IntentActor viewer) {
        var current = current();
        // This example owns the exact v1 permission-view bytes. Only a positive
        // decimal revision and a boolean vary; fixed field order is part of its identity.
        String canonical = "{\"readerAllowed\":" + current.readers().contains(actor(viewer))
                + ",\"revision\":\"" + current.revision()
                + "\",\"schema\":\"example.campaign-permission-view/1\"}";
        try {
            return "sha256:" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    @Override public boolean permitsDisclosure(CommandIntentInput.IntentActor viewer, PreparedBusinessOperation original) {
        return current().readers().contains(actor(viewer)) && matches(original);
    }

    private static BusinessProof withoutReceipt(BusinessProof proof) {
        return proof.kind()==BusinessProof.Kind.OPERATION_RESULT
                ?BusinessProof.result(proof.operation(),proof.result().orElseThrow()):proof;
    }

    private boolean matches(PreparedBusinessOperation original) {
        return resource.equals(original.resource()) && target.scope.equals(original.operation().scope())
                && target.campaignId.equals(original.operation().resourceKey())
                && target.businessKey.equals(original.operation().businessKey());
    }
    private Permissions current() { return Objects.requireNonNull(permissions.get(), "Current campaign permissions unavailable"); }
    private static ActorRef actor(CommandIntentInput.IntentActor viewer) {
        var value = Objects.requireNonNull(viewer);
        return new ActorRef(value.issuerId(), value.subjectId(), ActorRef.Kind.valueOf(value.kind().name()));
    }
    @Override public String toString() { return "ManagedCampaignAdapter[redacted]"; }
}
