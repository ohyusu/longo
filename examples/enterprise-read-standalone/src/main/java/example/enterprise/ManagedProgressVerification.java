package example.enterprise;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.service.ManagedAgentService;
import io.github.ohyusu.longo.service.application.ManagedApplicationAccess;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

/**
 * Public Managed application assembly, real PostgreSQL and HTTP, with a controlled pending model.
 * No progress delivery is supplied by the author: the service owns its default bounded observation.
 */
public final class ManagedProgressVerification {
    private static final String PREFIX = "正在生成，尚未提交。";
    private static final ModelResponse FINAL = ModelResponse.completed(
            AgentMessage.assistant(MessageId.of("committed-answer"), "durable committed answer", List.of()));
    private ManagedProgressVerification() { }

    /** Arguments: new output directory, owned loopback JDBC database, fixture user, password environment name. */
    public static void main(String[] args) throws Exception {
        require(EnterpriseReadVerification.hasFixtureArguments(args, "longo_progress_"), "EXPLICIT_OWNED_PROGRESS_FIXTURE_REQUIRED");
        String password = Objects.requireNonNull(System.getenv(args[3]), "Fixture password environment required");
        Path directory = Path.of(args[0]).toAbsolutePath(); Files.createDirectory(directory);
        Factory factory = new Factory(); Access access = new Access();
        var prepared = ManagedApplications.prepare(factory, Factory.DEFINITION);
        prepared.write(directory.resolve("bundle"));
        writeHost(directory, args[1], args[2], args[3], prepared.releaseRef());
        ManagedApplications.adminInstall(directory.resolve("install.json"));
        var launch = ManagedApplications.launch(factory, directory.resolve("host.json"), access);
        ManagedAgentService service = null;
        try {
            service = ManagedAgentService.assemble(launch.domains(), launch.maximumDomains());
            service.start();
            try (SessionHttpServer server = new SessionHttpServer(service, launch.authenticator(), launch.bindAddress(), 4, 16);
                    AgentClient client = AgentClient.open(options(server.uri(), () -> "alice-token", "alice"))) {
                try { verify(client, server.uri(), factory, access, directory, args[1], args[2], password); }
                finally { factory.response.complete(FINAL); }
            }
        } finally {
            // A failed close retains dependencies that the same original workers may still use.
            if (service != null) service.close();
            launch.resources().close();
        }
    }

    private static void verify(AgentClient client, URI uri, Factory factory, Access access,
            Path directory, String jdbc, String user, String password) throws Exception {
        List<String> passed = new ArrayList<>();
        var parent = ParentScopeRef.of(await(client.creationScope()).scope());
        var created = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("progress-create"))));
        SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
        try (SessionHandle handle = client.session(session)) {
            CommandKey key = CommandKey.of("progress-submit");
            var admitted = accepted(await(handle.submit(SubmitRequest.text("Generate a controlled answer"), key)));
            TurnRef turn = ((CommandReceipt.TurnAccepted) admitted.result()).turnRef();
            require(factory.entered.await(15, TimeUnit.SECONDS), "ORIGINAL_MODEL_DID_NOT_ENTER");
            var active = preview(handle, turn, p -> p.text().equals(PREFIX));
            require(!active.observationClosed() && !factory.response.isDone(), "PREVIEW_MUST_PRECEDE_PROVIDER_RESULT");
            require(await(handle.turn(turn)).turn().progress().state() != TurnView.Progress.State.TERMINAL,
                    "PREVIEW_MUST_NOT_COMPLETE_ORIGINAL_TURN");
            require(runId(jdbc, user, password, turn).equals(factory.context.get().runId().value()),
                    "PREVIEW_MUST_JOIN_ORIGINAL_NATIVE_RUN");
            passed.add("default-managed-assembly-exposes-authorized-prefix-before-final-provider-result");

            for (int i = 0; i < 4; i++) {
                var reread = await(handle.modelProgress(turn)).preview().orElseThrow();
                require(reread.observationId().equals(active.observationId()) && reread.text().equals(PREFIX),
                        "REREADS_MUST_NOT_DUPLICATE_PREFIX");
            }
            require(factory.calls.get() == 1 && !factory.response.isCancelled(), "OBSERVATION_MUST_NOT_REDISPATCH_OR_CANCEL_MODEL");
            passed.add("repeated-current-preview-reads-preserve-one-original-provider-dispatch");

            URI target = uri.resolve("/v1/sessions/" + session.sessionId() + "/turns/" + turn.turnId() + "/model-progress");
            try (HttpClient ownedHttp = HttpClient.newHttpClient()) {
                var deniedRequest = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer bob-token").header("CFA-Command-Scope", session.scope()).GET().build();
                var denied = ownedHttp.send(deniedRequest, HttpResponse.BodyHandlers.ofString());
                require((denied.statusCode() == 403 || denied.statusCode() == 404) && !denied.body().contains(PREFIX),
                        "OTHER_OWNER_MUST_NOT_READ_PREVIEW");
                access.canRead.set(false);
                var revokedRequest = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer alice-token").header("CFA-Command-Scope", session.scope()).GET().build();
                require(ownedHttp.send(revokedRequest, HttpResponse.BodyHandlers.ofString()).statusCode() == 403,
                        "CURRENT_READ_REVOCATION_MUST_STOP_PREVIEW");
                access.canRead.set(true);
            }
            passed.add("original-turn-owner-and-current-read-permission-protect-preview");

            factory.sink.get().accept(new ModelStreamEvent.OutputTextDelta("第二段预览。"));
            var second = preview(handle, turn, p -> p.throughSequence() > active.throughSequence());
            require(second.text().equals(PREFIX + "第二段预览。") && !second.text().contains("not-public"),
                    "ONLY_OUTPUT_TEXT_MAY_APPEAR_IN_PUBLIC_PREVIEW");
            require(factory.calls.get() == 1 && !factory.response.isDone(), "PREVIEW_POLLING_CANNOT_OWN_EXECUTION");
            passed.add("cumulative-text-excludes-provider-metadata-and-uncommitted-tool-arguments");

            factory.response.complete(FINAL);
            var closed = preview(handle, turn, ModelProgressResponse.Preview::observationClosed);
            require(closed.observationId().equals(active.observationId()), "CLOSE_MUST_KEEP_ORIGINAL_OBSERVATION");
            var completed = terminal(handle, turn);
            require(completed.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED,
                    "ORIGINAL_AUTHORITY_MUST_CONFIRM_COMPLETION");
            var outputs = await(handle.outputs(OutputCursor.first(completed), PageReadLimits.maximum()));
            boolean finalPresent = false;
            for (OutputRef output : outputs.items()) {
                if (output.kind() != OutputRef.Kind.MESSAGE) continue;
                var content = (PublicContent.Message) await(handle.content(PublicMaterialRef.from(output), ContentReadOptions.of(65536)));
                for (var part : content.content()) {
                    if (part instanceof io.github.ohyusu.longo.api.content.MessageContent.Text text) {
                        require(!text.value().contains(PREFIX), "PREVIEW_MUST_NOT_BECOME_COMMITTED_OUTPUT");
                        if (text.value().equals("durable committed answer")) finalPresent = true;
                    }
                }
            }
            // The output inventory is authoritative; display prefix is never inserted as a committed assistant message.
            require(finalPresent, "EXACT_COMMITTED_PROVIDER_RESULT_REQUIRED");
            var lookup = await(handle.command(key));
            require(lookup.status() == CommandLookup.Status.FOUND
                    && lookup.commandView().orElseThrow().receipt().commandRef().equals(admitted.commandRef()),
                    "PROGRESS_MUST_KEEP_ORIGINAL_SUBMISSION_RECEIPT");
            require(factory.calls.get() == 1, "FINAL_ADOPTION_MUST_NOT_RESTART_PROVIDER");
            passed.add("observation-close-and-final-turn-adoption-remain-separate-original-facts");
        }
        byte[] bytes = InternalMaterialCodec.encode(Map.of("passed", true, "scenarios", passed,
                "providerCalls", Integer.toString(factory.calls.get()), "scope", "controlled-native-postgresql-and-http",
                "productionQualification", "NOT_EVALUATED"), 16384).bytes();
        Files.write(directory.resolve("progress-result.json"), bytes);
        System.out.println(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Controlled author: ordinary public application declaration with no observer configuration. */
    public static final class Factory implements ManagedApplicationFactory {
        static final byte[] DEFINITION = "{\"schema\":\"example.managed-progress/v1\",\"published\":{\"value\":\"fixture\"}}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        static final Duration WINDOW = Duration.ofSeconds(60);
        static final String INSTRUCTIONS = "Answer using the controlled provider result.";
        static final ToolSpec SPEC = ToolSpec.builder("read_published").description("Read the exact fixture value")
                .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}")
                .outputSchema("{\"type\":\"object\"}").build();
        final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<ModelCallContext> context = new AtomicReference<>();
        final AtomicReference<Consumer<ModelStreamEvent>> sink = new AtomicReference<>();
        public String definitionSchema() { return "example.managed-progress/v1"; }
        public Description describe(byte[] bytes) {
            require(Arrays.equals(bytes, DEFINITION), "EXACT_PUBLISHED_DEFINITION_REQUIRED");
            return new Description("progress-agent", "v1", INSTRUCTIONS,
                    new Model("controlled", "controlled-progress", "fixture-progress", PendingModel.class,
                            URI.create("http://127.0.0.1:1/model"), "fixture-endpoint", "fixture-account",
                            new Credential("fixture", "model"), WINDOW, ModelCapabilities.toolCallingModel()),
                    List.of(new ReadTool(SPEC, WINDOW, "published")),
                    List.of(new Resource("published", "The complete original fixture value")),
                    Map.of(), Map.of(), Optional.empty());
        }
        public Instance open(byte[] bytes, Credentials credentials) {
            var declaration = describe(bytes);
            var tool = new Tool(SPEC, EffectKind.READ_ONLY, WINDOW,
                    (request, execution) -> CompletableFuture.completedFuture(ToolResult.successJson("{\"value\":\"fixture\"}")));
            return new Instance(Agent.builder().id(declaration.agentId()).version(declaration.version())
                    .instructions(INSTRUCTIONS).model(new PendingModel(this)).tools(List.of(tool)).build(), () -> {});
        }
    }

    /** Emits display fragments while its original result remains pending. */
    public static final class PendingModel implements AgentModel {
        private final Factory owner;
        PendingModel(Factory owner) { this.owner = owner; }
        public String id() { return "controlled-progress"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
            owner.calls.incrementAndGet(); owner.context.set(context); owner.sink.set(sink);
            sink.accept(new ModelStreamEvent.OutputTextDelta(PREFIX));
            sink.accept(new ModelStreamEvent.ProviderEvent("fixture.metadata", Map.of("detail", "not-public")));
            sink.accept(new ModelStreamEvent.ToolCallDelta(0, "draft", "read_published", "{\"not-public\":", false));
            owner.entered.countDown();
            return owner.response;
        }
    }

    private static final class Access implements ManagedApplicationAccess {
        static final IntentActor ALICE = new IntentActor("fixture-idp", "alice", ActorKind.HUMAN);
        static final String OWNER = "sha256:" + "b".repeat(64);
        final AtomicBoolean canRead = new AtomicBoolean(true);
        public Optional<SessionPrincipal> authenticate(String token) {
            if ("alice-token".equals(token)) return currentOwner(ALICE, OWNER);
            if ("bob-token".equals(token)) return Optional.of(new SessionPrincipal("fixture-tenant", "progress-app",
                    new IntentActor("fixture-idp", "bob", ActorKind.HUMAN), "sha256:" + "c".repeat(64),
                    Set.of(SessionPrincipal.Permission.READ)));
            return Optional.empty();
        }
        public Optional<SessionPrincipal> currentOwner(IntentActor actor, String binding) {
            if (!ALICE.equals(actor) || !OWNER.equals(binding)) return Optional.empty();
            var permissions = EnumSet.of(SessionPrincipal.Permission.CREATE_SESSION, SessionPrincipal.Permission.SUBMIT);
            if (canRead.get()) permissions.add(SessionPrincipal.Permission.READ);
            return Optional.of(new SessionPrincipal("fixture-tenant", "progress-app", ALICE, OWNER, permissions));
        }
    }

    private static void writeHost(Path directory, String jdbc, String user, String passwordEnv, String release) throws Exception {
        byte[] key = new byte[32]; new java.security.SecureRandom().nextBytes(key);
        privateFile(directory.resolve("key.txt"), Base64.getEncoder().encodeToString(key));
        privateFile(directory.resolve("model.txt"), "controlled-fixture-secret");
        var source = Map.of("url", jdbc, "user", user, "password", Map.of("env", passwordEnv));
        Map<String, Object> host = new LinkedHashMap<>();
        host.put("schema", "cfa.managed-read-host/v1"); host.put("mode", "PREVIEW");
        host.put("scope", Map.of("authorityId", "progress-host", "tenantId", "fixture-tenant", "applicationId", "progress-app"));
        host.put("executionScope", "managed-progress"); host.put("source", source);
        host.put("inboxKey", Map.of("file", "key.txt"));
        host.put("material", Map.of("namespace", "managed-progress", "keyAuthorityId", "fixture-key-authority",
                "writeKeyId", "v1", "keys", List.of(Map.of("keyId", "v1", "secret", Map.of("file", "key.txt")))));
        host.put("releases", List.of(Map.of("bundle", "bundle", "credentials",
                List.of(Map.of("authorityId", "fixture", "logicalId", "model", "secret", Map.of("file", "model.txt"))))));
        host.put("defaultReleaseRef", release); host.put("listen", Map.of("host", "127.0.0.1", "port", 0));
        Files.write(directory.resolve("host.json"), tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsBytes(host));
        Files.write(directory.resolve("install.json"), InternalMaterialCodec.encode(
                Map.of("schema", "cfa.managed-read-install/v1", "source", source), 65536).bytes());
    }

    private static String runId(String jdbc, String user, String password, TurnRef turn) throws Exception {
        try (Connection connection = DriverManager.getConnection(jdbc, user, password);
                PreparedStatement query = connection.prepareStatement("SELECT run_id::text FROM cfa_durable_submission WHERE session_id=? AND turn_id=?")) {
            query.setString(1, turn.sessionRef().sessionId()); query.setString(2, turn.turnId()); query.setQueryTimeout(5);
            try (ResultSet rows = query.executeQuery()) {
                require(rows.next(), "ORIGINAL_NATIVE_RUN_REQUIRED"); String run = rows.getString(1);
                require(!rows.next(), "ORIGINAL_NATIVE_RUN_MUST_BE_UNIQUE"); return run;
            }
        }
    }
    private static ModelProgressResponse.Preview preview(SessionHandle handle, TurnRef turn,
            java.util.function.Predicate<ModelProgressResponse.Preview> condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        do {
            var preview = await(handle.modelProgress(turn)).preview();
            if (preview.isPresent() && condition.test(preview.orElseThrow())) return preview.orElseThrow();
            Thread.sleep(20);
        } while (System.nanoTime() < end);
        throw new IllegalStateException("EXPECTED_PREVIEW_BOUNDARY_DID_NOT_ARRIVE");
    }
    private static TurnResponse terminal(SessionHandle handle, TurnRef turn) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            var value = await(handle.turn(turn));
            if (value.turn().progress().state() == TurnView.Progress.State.TERMINAL) return value;
            Thread.sleep(20);
        } while (System.nanoTime() < end);
        throw new IllegalStateException("ORIGINAL_TURN_DID_NOT_SETTLE");
    }
    private static ClientOptions options(URI uri, java.util.function.Supplier<String> token, String subject) {
        return ClientOptions.of(uri, token, "fixture-idp", subject, ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(10), 4_194_304, 16_777_216);
    }
    private static void privateFile(Path path, String value) throws Exception {
        Files.writeString(path, value); Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
    }
    private static CommandReceipt accepted(CommandReply<?> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "ACCEPTANCE_UNCONFIRMED_KEEP_ORIGINAL_KEY");
        return ((CommandReply.Accepted<?>) reply).receipt();
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(15, TimeUnit.SECONDS); }
    private static void require(boolean value, String code) { if (!value) throw new IllegalStateException(code); }
}
