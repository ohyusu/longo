package example.enterprise;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.service.ManagedAgentService;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

/** Actual online READ followed by a pending model; revocation must hide already-buffered derived text. */
public final class ManagedProgressDisclosureVerification {
    private ManagedProgressDisclosureVerification() { }
    public static void main(String[] args) throws Exception {
        require(EnterpriseReadVerification.hasFixtureArguments(args, "longo_progress_"), "EXPLICIT_OWNED_PROGRESS_FIXTURE_REQUIRED");
        require(System.getenv(args[3]) != null, "FIXTURE_PASSWORD_ENVIRONMENT_REQUIRED");
        Path directory = Path.of(args[0]).toAbsolutePath(); Files.createDirectory(directory);
        var access = new EnterpriseReadAccess();
        var factory = new Factory();
        var business = new BusinessReportApi(access);
        boolean businessMayClose = true;
        try {
            byte[] definition = EnterpriseReadFactory.definition(business.uri());
            var prepared = ManagedApplications.prepare(factory, definition);
            prepared.write(directory.resolve("bundle"));
            EnterpriseReadVerification.writeHostFiles(directory, args[1], args[2], args[3], prepared.releaseRef());
            ManagedApplications.adminInstall(directory.resolve("install.json"));
            var launch = ManagedApplications.launch(factory, directory.resolve("host.json"), access);
            ManagedAgentService service = null;
            try {
                service = ManagedAgentService.assemble(launch.domains(), launch.maximumDomains());
                businessMayClose = false;
                service.start();
                try (var server = new SessionHttpServer(service, launch.authenticator(), launch.bindAddress(), 4, 16);                        var client = AgentClient.open(ClientOptions.of(server.uri(), access.currentToken::get,
                                "enterprise-idp", "alice", ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(10), 4_194_304, 16_777_216))) {
                    try { verify(client, factory, access, business, directory); }
                    finally {
                        access.resourceAllowed.set(true);
                        factory.response.complete(ModelResponse.completed(
                                AgentMessage.assistant(MessageId.of("final"), "Report result adopted.", List.of())));
                    }
                }
            } finally {
                // Retain both application and business dependencies if worker shutdown is unconfirmed.
                if (service != null) service.close();
                businessMayClose = true;
                launch.resources().close();
            }
        } finally {
            if (businessMayClose) business.close();
        }
    }

    private static void verify(AgentClient client, Factory factory, EnterpriseReadAccess access,
            BusinessReportApi business, Path directory) throws Exception {
        var parent = ParentScopeRef.of(await(client.creationScope()).scope());
        var created = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("disclosure-create"))));
        SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
        try (var handle = client.session(session)) {
            var admitted = accepted(await(handle.submit(SubmitRequest.text("Read the report and stream a draft"), CommandKey.of("disclosure-submit"))));
            TurnRef turn = ((CommandReceipt.TurnAccepted) admitted.result()).turnRef();
            require(factory.entered.await(20, TimeUnit.SECONDS), "MODEL_AFTER_REAL_ONLINE_READ_DID_NOT_ENTER");
            var active = prefix(handle, turn);
            require(active.text().contains("controlled-sensitive-report") && business.acceptedReads.get() == 1,
                    "PREVIEW_MUST_BE_DERIVED_FROM_ACTUAL_AUTHORIZED_HTTP_READ");
            require(factory.calls.get() == 2 && !factory.response.isDone(), "EXPECTED_ONE_READ_AND_PENDING_SECOND_MODEL");
            access.resourceAllowed.set(false);
            factory.sink.get().accept(new ModelStreamEvent.OutputTextDelta(" more sensitive derived text after revocation"));
            for (int i = 0; i < 3; i++) {
                var hidden = await(handle.modelProgress(turn));
                require(hidden.turnRef().equals(turn) && hidden.preview().isEmpty(), "REVOKED_SOURCE_MUST_HIDE_CACHED_AND_NEW_PREFIX");
                require(await(handle.turn(turn)).turn().progress().state() != TurnView.Progress.State.TERMINAL,
                        "PAYLOAD_BLIND_TURN_STATUS_MUST_REMAIN_READABLE");
            }
            require(factory.calls.get() == 2 && business.acceptedReads.get() == 1
                    && !factory.response.isCancelled() && !factory.response.isDone(),
                    "DISCLOSURE_READ_MUST_NOT_CANCEL_REDISPATCH_OR_ADOPT_EXECUTION");
            access.resourceAllowed.set(true);
            var restored = prefix(handle, turn);
            require(restored.observationId().equals(active.observationId()) && factory.calls.get() == 2,
                    "CURRENT_REGRANT_READS_ORIGINAL_OBSERVATION_WITHOUT_REPLAY");
            factory.response.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("final"), "Report result adopted.", List.of())));
            terminal(handle, turn);
            byte[] bytes = InternalMaterialCodec.encode(Map.of("passed", true,
                    "scenarios", List.of("actual-http-online-read-feeds-pending-model-prefix",
                            "resource-revocation-hides-existing-and-later-prefix-while-status-remains-readable",
                            "current-resource-regrant-rereads-original-observation-without-redispatch",
                            "original-execution-remains-independent-of-display-permission"),
                    "businessHttpReads", "1", "providerCalls", "2", "productionQualification", "NOT_EVALUATED"), 16384).bytes();
            Files.write(directory.resolve("progress-disclosure-result.json"), bytes);
            System.out.println(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /** Keeps the existing real HTTP reader and replaces only the controlled verification model. */
    public static final class Factory implements ManagedApplicationFactory {
        private final EnterpriseReadFactory original = new EnterpriseReadFactory();
        final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<Consumer<ModelStreamEvent>> sink = new AtomicReference<>();
        public String definitionSchema() { return original.definitionSchema(); }
        public Description describe(byte[] bytes) {
            var d = original.describe(bytes); var m = d.model();
            return new Description(d.agentId(), d.version(), d.instructions(),
                    new Model(m.providerId(), "controlled-after-read", m.providerModelId(), AfterReadModel.class,
                            m.endpoint(), m.endpointAuthorityId(), m.accountId(), m.credential(), Duration.ofSeconds(60), m.capabilities()),
                    d.tools(), d.resources(), d.modelOptions(), d.metadata(), d.outputSchema());
        }
        public Instance open(byte[] bytes, Credentials credentials) {
            var borrowed = original.open(bytes, credentials);
            var d = describe(bytes);
            try {
                var agent = Agent.builder().id(d.agentId()).version(d.version()).instructions(d.instructions())
                        .model(new AfterReadModel(this)).tools(borrowed.agent().tools()).build();
                return new Instance(agent, borrowed::close, borrowed.onlineReaders());
            } catch (RuntimeException | Error failure) {
                try { borrowed.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }
    }

    public static final class AfterReadModel implements AgentModel {
        private final Factory owner;
        AfterReadModel(Factory owner) { this.owner = owner; }
        public String id() { return "controlled-after-read"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
            int call = owner.calls.incrementAndGet();
            var observed = request.messages().stream().filter(message -> message.role() == MessageRole.TOOL).findFirst();
            if (observed.isEmpty()) {
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("read-proposal"), "", List.of(new ToolCall(ToolCallId.of("read-report"),
                                EnterpriseReadFactory.SPEC.name(), "{\"period\":\"today\"}")))));
            }
            String original = observed.orElseThrow().toolResultPayload().orElseThrow().structuredJson().orElseThrow();
            require(original.contains("controlled-sensitive-report") && call == 2, "ORIGINAL_ONLINE_READ_RESULT_REQUIRED");
            owner.sink.set(sink);
            sink.accept(new ModelStreamEvent.OutputTextDelta("Uncommitted report preview: " + original));
            owner.entered.countDown();
            return owner.response;
        }
    }

    private static ModelProgressResponse.Preview prefix(SessionHandle handle, TurnRef turn) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            var value = await(handle.modelProgress(turn)).preview();
            if (value.isPresent() && value.orElseThrow().text().contains("controlled-sensitive-report")) return value.orElseThrow();
            Thread.sleep(20);
        } while (System.nanoTime() < until);
        throw new IllegalStateException("ORIGINAL_PREVIEW_NOT_VISIBLE");
    }
    private static void terminal(SessionHandle handle, TurnRef turn) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            var value = await(handle.turn(turn));
            if (value.turn().progress().state() == TurnView.Progress.State.TERMINAL) {
                require(value.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED,
                        "ORIGINAL_RESULT_ADOPTION_REQUIRED");
                return;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < until);
        throw new IllegalStateException("ORIGINAL_TURN_DID_NOT_SETTLE");
    }
    private static CommandReceipt accepted(CommandReply<?> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "ACCEPTANCE_UNCONFIRMED_KEEP_ORIGINAL_KEY");
        return ((CommandReply.Accepted<?>) reply).receipt();
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(15, TimeUnit.SECONDS); }
    private static void require(boolean value, String code) { if (!value) throw new IllegalStateException(code); }
}
