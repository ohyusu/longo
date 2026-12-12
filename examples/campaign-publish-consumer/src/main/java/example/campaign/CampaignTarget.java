package example.campaign;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.durable.business.BusinessToolBindings;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import io.github.ohyusu.longo.durable.material.BusinessReceipt;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** An independent application target; no CF scheduling or Managed route is implemented here. */
public final class CampaignTarget implements BusinessToolBindings.BusinessTarget {
    static final JsonMapper JSON = JsonMapper.builder().build();
    final DataSource database;
    final String scope;
    final String campaignId;
    final String businessKey;
    final boolean writesAllowed;
    final boolean loseAcknowledgement;
    final AtomicInteger executorEntries = new AtomicInteger();
    final AtomicInteger intentConflictRejections = new AtomicInteger();
    final AtomicInteger mutationCallbacks = new AtomicInteger();
    final AtomicInteger publicationsCreated = new AtomicInteger();
    final AtomicInteger lostCommitAcknowledgements = new AtomicInteger();

    public CampaignTarget(DataSource database, String scope, String campaignId, String businessKey,
                          boolean writesAllowed, boolean loseAcknowledgement) {
        this.database = database;
        this.scope = requireText(scope);
        this.campaignId = requireText(campaignId);
        this.businessKey = requireText(businessKey);
        this.writesAllowed = writesAllowed;
        this.loseAcknowledgement = loseAcknowledgement;
    }

    public record PublishInput(String campaignId, long expectedRevision, String contentDigest) {}

    public PublishInput input(ToolInvocation invocation) {
        if (!invocation.toolName().equals("publishCampaign")) throw new IllegalArgumentException("Wrong Tool");
        JsonNode body = JSON.readTree(invocation.input().raw());
        if (!body.isObject() || body.size() != 3 || !body.has("campaignId") || !body.has("expectedRevision")
                || !body.has("contentDigest") || !body.get("campaignId").isTextual()
                || !body.get("contentDigest").isTextual() || !body.get("expectedRevision").isIntegralNumber()
                || !body.get("expectedRevision").canConvertToLong())
            throw new IllegalArgumentException("Exact publish input is required");
        String campaign = body.get("campaignId").asText();
        String digest = body.get("contentDigest").asText();
        long revision = body.get("expectedRevision").longValue();
        if (!campaignId.equals(campaign) || revision < 1 || !digest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Publish input is outside the trusted target");
        return new PublishInput(campaign, revision, digest);
    }

    public BusinessOperation identity(ToolInvocation invocation) {
        PublishInput input = input(invocation);
        return BusinessOperation.of(scope, input.campaignId(), businessKey, invocation);
    }

    public PostgresBusinessReceipts receipts() { return new PostgresBusinessReceipts(database, scope, 5); }

    @Override
    public ToolResult execute(BusinessOperation operation, ToolInvocation invocation, DurableEffectContext attempt) {
        return execute(operation, invocation, attempt, () -> writesAllowed);
    }

    /** Current local grant is rechecked inside the target transaction before its first business mutation. */
    public ToolResult execute(BusinessOperation operation, ToolInvocation invocation, DurableEffectContext attempt,
            java.util.function.BooleanSupplier currentPermission) {
        java.util.Objects.requireNonNull(currentPermission);
        executorEntries.incrementAndGet();
        if (!writesAllowed) throw new AssertionError("Recovery cannot invoke a new WRITE");
        PublishInput input = input(invocation);
        if (!operation.equals(identity(invocation))) throw new IllegalArgumentException("Original operation mismatch");
        // query documents this exception specifically as a key bound to another exact intent.
        // Do not catch execute failures: a later concurrent conflict or lost ACK can remain UNKNOWN.
        try {
            receipts().query(operation);
        } catch (PostgresBusinessReceipts.BusinessConflictException intentConflict) {
            intentConflictRejections.incrementAndGet();
            return ToolResult.terminalFailure("campaign.intent_conflict",
                    "The business key belongs to another exact original intent");
        }
        DataSource targetDatabase = loseAcknowledgement ? commitAcknowledgementLoss(database) : database;
        String result = new PostgresBusinessReceipts(targetDatabase, scope, 5).execute(operation, connection -> {
            // The local policy is observed after connection/receipt admission and before this transaction's
            // first business mutation. It is not an atomic transaction with an external IAM authority.
            if (!currentPermission.getAsBoolean())
                return result("REJECTED", "AUTHORIZATION_REVOKED", input, null, null);
            mutationCallbacks.incrementAndGet();
            return publish(connection, input, operation).result().structuredJson().orElseThrow();
        });
        return ToolResult.success(result);
    }

    /** Same target transaction, now retaining explicit effect knowledge with the exact original result. */
    public BusinessProof executeReceipt(TargetResource resource, BusinessOperation operation, ToolInvocation invocation,
            java.util.function.BooleanSupplier currentPermission) {
        java.util.Objects.requireNonNull(currentPermission);
        executorEntries.incrementAndGet();
        if (!writesAllowed) throw new AssertionError("Recovery cannot invoke a new WRITE");
        PublishInput input = input(invocation);
        if (!operation.equals(identity(invocation)) || !resource.kind().equals("CAMPAIGN")
                || !resource.resourceId().equals(campaignId)) throw new IllegalArgumentException("Original target operation mismatch");
        try { receipts().queryReceipt(resource, operation); }
        catch (PostgresBusinessReceipts.BusinessConflictException conflict) {
            intentConflictRejections.incrementAndGet();
            return BusinessProof.result(operation, ToolResult.terminalFailure("campaign.intent_conflict",
                    "The original key belongs to another exact target intent"));
        }
        DataSource targetDatabase = loseAcknowledgement ? commitAcknowledgementLoss(database) : database;
        return new PostgresBusinessReceipts(targetDatabase, scope, 5).executeReceipt(resource, operation, connection -> {
            // This observation is inside the original resource/key transaction, before the first business write.
            // It is not atomic with an external IAM authority; it prevents the controlled admission-to-mutation gap.
            if (!currentPermission.getAsBoolean()) return rejected("AUTHORIZATION_REVOKED", input, null);
            mutationCallbacks.incrementAndGet();
            return publish(connection, input, operation);
        });
    }

    @Override
    public BusinessProof query(BusinessOperation operation, DurableEffectContext attempt) {
        return receipts().query(operation);
    }

    private PostgresBusinessReceipts.MutationResult publish(Connection connection, PublishInput input, BusinessOperation operation) throws SQLException {
        long revision;
        String state;
        String digest;
        String content;
        try (var query = connection.prepareStatement(
                "SELECT revision,state,content_digest,content_text FROM campaign_draft WHERE scope=? AND campaign_id=? FOR UPDATE")) {
            query.setQueryTimeout(5); query.setString(1, scope); query.setString(2, campaignId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return rejected("CAMPAIGN_NOT_FOUND", input, null);
                revision = rows.getLong(1); state = rows.getString(2); digest = rows.getString(3);
                content = rows.getString(4);
            }
        }
        if (revision != input.expectedRevision()) return rejected("STALE_REVISION", input, revision);
        if (!state.equals("DRAFT")) return rejected("ALREADY_PUBLISHED", input, revision);
        if (!digest.equals(input.contentDigest()) || !digest.equals(CampaignConsumer.sha(content.getBytes(StandardCharsets.UTF_8))))
            return rejected("CONTENT_DIGEST_CONFLICT", input, revision);
        try (var update = connection.prepareStatement(
                "UPDATE campaign_draft SET state='PUBLISHED',revision=revision+1 "
                        + "WHERE scope=? AND campaign_id=? AND state='DRAFT' AND revision=? AND content_digest=?")) {
            update.setQueryTimeout(5); update.setString(1, scope); update.setString(2, campaignId);
            update.setLong(3, input.expectedRevision()); update.setString(4, input.contentDigest());
            if (update.executeUpdate() != 1) throw new SQLException("Campaign conditional update was not unique");
        }
        UUID publication = UUID.randomUUID();
        try (var insert = connection.prepareStatement(
                "INSERT INTO campaign_publication(scope,campaign_id,business_key,publication_id,content_digest,from_revision,published_revision) "
                        + "VALUES(?,?,?,?,?,?,?)")) {
            insert.setQueryTimeout(5); insert.setString(1, scope); insert.setString(2, campaignId);
            insert.setString(3, operation.businessKey()); insert.setObject(4, publication);
            insert.setString(5, input.contentDigest()); insert.setLong(6, input.expectedRevision());
            insert.setLong(7, input.expectedRevision() + 1);
            if (insert.executeUpdate() != 1) throw new SQLException("Publication was not unique");
        }
        publicationsCreated.incrementAndGet();
        return new PostgresBusinessReceipts.MutationResult(BusinessReceipt.Knowledge.APPLIED,
                ToolResult.successJson(result("PUBLISHED", "CONDITIONAL_PUBLISH", input, input.expectedRevision() + 1, publication)));
    }

    private PostgresBusinessReceipts.MutationResult rejected(String reason, PublishInput input, Long actualRevision) {
        return new PostgresBusinessReceipts.MutationResult(BusinessReceipt.Knowledge.NOT_APPLIED,
                ToolResult.successJson(result("REJECTED", reason, input, actualRevision, null)));
    }

    private String result(String outcome, String reason, PublishInput input, Long actualRevision, UUID publication) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("outcome", outcome); result.put("reason", reason); result.put("campaignId", campaignId);
        result.put("businessKey", businessKey); result.put("contentDigest", input.contentDigest());
        result.put("expectedRevision", input.expectedRevision()); result.put("actualRevision", actualRevision);
        result.put("publicationId", publication == null ? null : publication.toString());
        return JSON.writeValueAsString(result);
    }

    private DataSource commitAcknowledgementLoss(DataSource source) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object value;
                    try { value = method.invoke(source, args); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                    if (!(value instanceof Connection connection)) return value;
                    return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (ignored, action, parameters) -> {
                                Object result;
                                try { result = action.invoke(connection, parameters); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                                if (action.getName().equals("commit") && lostCommitAcknowledgements.compareAndSet(0, 1))
                                    throw new SQLException("Owned fixture lost acknowledgement after actual target commit", "08006");
                                return result;
                            });
                });
    }

    static String requireText(String value) {
        if (value == null || value.isBlank() || value.length() > 256) throw new IllegalArgumentException("Trusted identity");
        return value;
    }
}
