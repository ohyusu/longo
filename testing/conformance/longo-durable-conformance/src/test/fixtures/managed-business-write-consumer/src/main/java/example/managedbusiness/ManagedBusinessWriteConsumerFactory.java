package example.managedbusiness;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.material.ActorRef;
import io.github.ohyusu.longo.durable.material.BusinessReceipt;
import io.github.ohyusu.longo.durable.material.PreparedBusinessOperation;
import io.github.ohyusu.longo.durable.postgres.VerifiedBusinessDispatch;
import io.github.ohyusu.longo.durable.postgres.VerifiedBusinessReconciliation;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * An external application JAR, deliberately outside framework packages.
 * Only the deterministic model and application-owned target are test implementations.
 */
public final class ManagedBusinessWriteConsumerFactory implements ManagedApplicationFactory {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TOOL = "commit_invoice";
    static final String RESOURCE = "invoice-ledger";
    static final String SCOPE = "enterprise-invoice-receipts";
    static final Credential MODEL_CREDENTIAL = new Credential("probe-vault", "model");
    static final Credential TARGET_CREDENTIAL = new Credential("probe-vault", "invoice-ledger");
    static final ActorRef INITIATOR = new ActorRef("probe-identity", "initiator", ActorRef.Kind.SERVICE);
    static final ActorRef APPROVER = new ActorRef("probe-identity", "approver", ActorRef.Kind.SERVICE);
    static final ActorRef EXECUTOR = new ActorRef("probe-identity", "executor", ActorRef.Kind.SERVICE);
    private final Controls controls;

    public ManagedBusinessWriteConsumerFactory(Controls controls) {
        this.controls = Objects.requireNonNull(controls);
    }

    @Override public String definitionSchema() { return "example.managed-business-write/1"; }

    static byte[] definition(String version) {
        return InternalMaterialCodec.encode(Map.of("schema", "example.managed-business-write/1",
                "adapterVersion", version), 4096).bytes();
    }

    @Override public Description describe(byte[] original) {
        var value = JSON.readTree(original);
        if (!value.propertyNames().equals(Set.of("schema", "adapterVersion"))
                || !definitionSchema().equals(value.get("schema").stringValue())
                || !Set.of("v1", "v2").contains(value.get("adapterVersion").stringValue()))
            throw new IllegalArgumentException("Exact original consumer definition required");
        String version = value.get("adapterVersion").stringValue();
        ToolSpec spec = ToolSpec.builder(TOOL).description("Commit the exact original invoice to one fixed ledger.")
                .inputSchema("{\"type\":\"object\",\"properties\":{\"businessKey\":{\"type\":\"string\"},\"amount\":{\"type\":\"integer\"}},\"required\":[\"businessKey\",\"amount\"],\"additionalProperties\":false}")
                .outputSchema("{\"type\":\"object\",\"properties\":{\"receipt\":{\"type\":\"string\"},\"adapterVersion\":{\"type\":\"string\"}},\"required\":[\"receipt\",\"adapterVersion\"],\"additionalProperties\":false}")
                .build();
        return new Description("managed-business-consumer", version, "Commit the original invoice after exact approval.",
                new Model("probe-provider", "invoice-probe:1", "fixture", ControlledModel.class,
                        URI.create("http://127.0.0.1:1/not-opened"), "probe-provider", "fixture-account",
                        MODEL_CREDENTIAL, Duration.ofSeconds(120), ModelCapabilities.toolCallingModel()),
                List.of(),
                List.of(Resource.online(RESOURCE, "One fixed enterprise ledger",
                        new OnlineResource("INVOICE_LEDGER", "probe-business", "merchant", "invoices",
                                RESOURCE, TARGET_CREDENTIAL))),
                Map.of(), Map.of("adapterVersion", version), Optional.empty(),
                List.of(new BusinessWrite(spec, Duration.ofSeconds(60), RESOURCE, SCOPE, OriginalAdapter.class)));
    }

    @Override public Instance open(byte[] original, Credentials credentials) {
        Description description = describe(original);
        require(!credentials.resolve(MODEL_CREDENTIAL).isBlank(), "Model credential unavailable");
        require(!credentials.resolve(TARGET_CREDENTIAL).isBlank(), "Business credential unavailable");
        String version = description.metadata().get("adapterVersion");
        var declaration = description.businessWrites().get(0);
        Agent agent = Agent.builder().id(description.agentId()).version(description.version())
                .instructions(description.instructions()).model(new ControlledModel(controls, version))
                .tool(ManagedApplicationFactory.businessTool(declaration))
                .modelOptions(description.modelOptions()).metadata(description.metadata()).build();
        return new Instance(agent, () -> controls.closed.incrementAndGet(), Map.of(),
                Map.of(TOOL, new OriginalAdapter(controls, version)));
    }

    public static final class ControlledModel implements AgentModel {
        private final Controls controls;
        private final String version;
        public ControlledModel(Controls controls, String version) { this.controls = controls; this.version = version; }
        @Override public String id() { return "invoice-probe:1"; }
        @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            context.cancellationToken().throwIfCancellationRequested();
            String key = request.messages().stream().flatMap(message -> message.content().stream())
                    .filter(part -> part instanceof MessageContent.Text)
                    .map(part -> ((MessageContent.Text) part).value()).filter(text -> text.startsWith("INVOICE:"))
                    .map(text -> text.substring("INVOICE:".length())).findFirst().orElseThrow();
            String run = context.runId().value();
            controls.runForKey.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>()).addIfAbsent(run);
            int call = controls.modelCalls.computeIfAbsent(run, ignored -> new AtomicInteger()).incrementAndGet();
            controls.modelVersions.add(version);
            if (call == 1) {
                String input = finalInput(key);
                ToolCall tool = ToolCall.json(ToolCallId.of("invoice-call"), TOOL, input, Map.of());
                return CompletableFuture.completedFuture(ModelResponse.completed(
                        AgentMessage.assistant(MessageId.of("invoice-proposal"), "", List.of(tool))));
            }
            require(call == 2, "Original provider request was redispatched");
            controls.finalModels.incrementAndGet();
            return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("invoice-done"), "INVOICE_CONFIRMED:" + key, List.of())));
        }
    }

    /** Each instance belongs to the exact definition/publication that opened it. */
    public static final class OriginalAdapter implements ManagedBusinessAdapter {
        private final Controls controls;
        private final String version;
        private final PostgresBusinessReceipts receipts;
        public OriginalAdapter(Controls controls, String version) {
            this.controls = controls; this.version = version;
            this.receipts = new PostgresBusinessReceipts(controls.database, SCOPE, 5);
        }
        @Override public BusinessOperation identify(ToolCall finalCall, CommandIntentInput.Submit originalSubmit) {
            require(!controls.forbidIdentify.get(), "Recovery recomputed the original business identity");
            controls.identifies.incrementAndGet();
            var input = JSON.readTree(finalCall.input().raw());
            String key = input.get("businessKey").stringValue();
            String request = JSON.readTree(CommandIntentCodec.encodeRequest(originalSubmit).bytes())
                    .get("input").get("content").get(0).get("text").stringValue();
            require(request.equals("INVOICE:" + key), "Business key did not belong to original accepted request");
            require(finalCall.toolName().equals(TOOL) && finalCall.input().raw().equals(finalInput(key)),
                    "Unexpected final approved arguments");
            return new BusinessOperation(SCOPE, RESOURCE, key,
                    BusinessOperation.digest(SCOPE, RESOURCE, key, TOOL, "Json", finalCall.input().raw()));
        }
        @Override public boolean permitsDispatch(VerifiedBusinessDispatch original) {
            verify(original);
            return controls.allowWrites.get();
        }
        @Override public BusinessProof execute(VerifiedBusinessDispatch original, DurableEffectContext attempt) {
            require(!controls.forbidExecute.get(), "Recovery redispatched the original WRITE");
            verify(original);
            controls.executes.incrementAndGet();
            String key = original.prepared().operation().businessKey();
            BusinessProof result = receipts.executeReceipt(original.prepared().resource(), original.prepared().operation(), connection -> {
                // A real target rechecks authority inside its actual mutation transaction.
                require(controls.allowWrites.get() && Instant.now().isBefore(original.deadline()),
                        "New write authority expired at the mutation boundary");
                try (var statement = connection.prepareStatement(
                        "INSERT INTO consumer_invoice(business_key,amount,adapter_version) VALUES (?,120,?)")) {
                    statement.setQueryTimeout(5); statement.setString(1, key); statement.setString(2, version);
                    statement.executeUpdate();
                }
                controls.mutations.incrementAndGet();
                String body = new String(InternalMaterialCodec.encode(
                        Map.of("receipt", "invoice:" + key, "adapterVersion", version), 4096).bytes(), StandardCharsets.UTF_8);
                return new PostgresBusinessReceipts.MutationResult(BusinessReceipt.Knowledge.APPLIED, ToolResult.successJson(body));
            });
            String receiptDigest = result.receipt().orElseThrow().digest();
            String retainedDigest = controls.receiptDigests.putIfAbsent(key, receiptDigest);
            require(retainedDigest == null || retainedDigest.equals(receiptDigest), "Replay replaced the original typed target receipt");
            String acknowledgementKey = controls.loseAcknowledgement.get();
            if (key.equals(acknowledgementKey) && controls.loseAcknowledgement.compareAndSet(acknowledgementKey, null)) {
                controls.committed.complete(original.prepared());
                try {
                    if (!controls.releaseAcknowledgement.await(30, TimeUnit.SECONDS))
                        throw new AssertionError("Host did not finish the bounded ACK-loss checkpoint");
                } catch (InterruptedException expectedDuringClose) {
                    controls.acknowledgementInterrupted.complete(null);
                    Thread.currentThread().interrupt();
                }
                return BusinessProof.unresolved(original.prepared().operation(), BusinessProof.Kind.UNKNOWN);
            }
            return result;
        }
        @Override public boolean permitsReceipt(VerifiedBusinessReconciliation original) {
            require(original.approval().submitTrust().actor().equals(INITIATOR), "Receipt query replaced original initiator");
            require(original.approval().approverTrust().actor().equals(APPROVER), "Receipt query replaced actual original approver");
            require(original.executor().equals(EXECUTOR), "Receipt query replaced original service executor");
            return controls.allowReceipts.get();
        }
        @Override public BusinessProof queryReceipt(VerifiedBusinessReconciliation original) {
            controls.queries.computeIfAbsent(version, ignored -> new AtomicInteger()).incrementAndGet();
            require(original.prepared().operation().equals(BusinessOperation.of(SCOPE, RESOURCE,
                    original.prepared().operation().businessKey(), original.invocation())),
                    "Receipt query changed original final input identity");
            return receipts.queryReceipt(original.prepared().resource(), original.prepared().operation());
        }
        @Override public String viewRef(CommandIntentInput.IntentActor viewer) {
            return InternalMaterialCodec.encode(Map.of("schema", "example.business-view/1",
                    "version", version, "readable", controls.allowDisclosure.get()), 4096).digest();
        }
        @Override public boolean permitsDisclosure(CommandIntentInput.IntentActor viewer, PreparedBusinessOperation original) {
            return controls.allowDisclosure.get();
        }
        private void verify(VerifiedBusinessDispatch original) {
            require(original.approval().preparedOperation().digest().equals(original.prepared().digest()),
                    "Approval was not bound to exact original preparation");
            require(original.approval().submitTrust().actor().equals(INITIATOR), "Initiator identity changed");
            require(original.approval().approverTrust().actor().equals(APPROVER), "Actual approver identity changed");
            require(original.executor().equals(EXECUTOR), "Executor identity changed");
            require(original.prepared().finalInput().equals(original.invocation().input().raw()),
                    "Approved final arguments changed before dispatch");
            controls.verifiedDispatch.set(original);
        }
    }

    public static final class Controls {
        final DataSource database;
        final AtomicBoolean allowWrites = new AtomicBoolean(true), allowReceipts = new AtomicBoolean(true),
                allowDisclosure = new AtomicBoolean(true), forbidIdentify = new AtomicBoolean(), forbidExecute = new AtomicBoolean();
        final AtomicInteger identifies = new AtomicInteger(), executes = new AtomicInteger(), mutations = new AtomicInteger(),
                finalModels = new AtomicInteger(), closed = new AtomicInteger();
        final ConcurrentMap<String, AtomicInteger> modelCalls = new ConcurrentHashMap<>(), queries = new ConcurrentHashMap<>();
        final ConcurrentMap<String, String> receiptDigests = new ConcurrentHashMap<>();
        final ConcurrentMap<String, CopyOnWriteArrayList<String>> runForKey = new ConcurrentHashMap<>();
        final List<String> modelVersions = new CopyOnWriteArrayList<>();
        final AtomicReference<String> loseAcknowledgement = new AtomicReference<>();
        final CompletableFuture<PreparedBusinessOperation> committed = new CompletableFuture<>();
        final CompletableFuture<Void> acknowledgementInterrupted = new CompletableFuture<>();
        final CountDownLatch releaseAcknowledgement = new CountDownLatch(1);
        final AtomicReference<VerifiedBusinessDispatch> verifiedDispatch = new AtomicReference<>();
        public Controls(DataSource database) { this.database = Objects.requireNonNull(database); }
    }

    static String finalInput(String key) {
        return "{\"businessKey\":\"" + key + "\",\"amount\":120}";
    }
    static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}