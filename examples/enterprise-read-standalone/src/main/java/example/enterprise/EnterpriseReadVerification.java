package example.enterprise;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.service.ManagedAgentService;
import io.github.ohyusu.longo.service.ManagedServiceLaunch;
import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Independent public-entry consumer with native PostgreSQL observation/adoption checks. No real enterprise credentials. */
public final class EnterpriseReadVerification {
    private EnterpriseReadVerification() { }

    static boolean hasFixtureArguments(String[] args, String databasePrefix) {
        if (args.length != 4 || !args[3].matches("[A-Z_][A-Z0-9_]*")) return false;
        var match = Pattern.compile("jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{1,5})/("
                + Pattern.quote(databasePrefix) + "[a-z0-9][a-z0-9_]{0,31})").matcher(args[1]);
        if (!match.matches() || !match.group(2).equals(args[2])) return false;
        int port = Integer.parseInt(match.group(1));
        return port >= 1024 && port <= 65535;
    }

    /** Arguments: new output directory, owned loopback JDBC database, fixture user, password environment name. */
    public static void main(String[] args) throws Exception {
        require(hasFixtureArguments(args, "longo_read_"), "EXPLICIT_OWNED_FIXTURE_REQUIRED");
        String password = Objects.requireNonNull(System.getenv(args[3]), "Fixture password environment is required");
        Path directory = Path.of(args[0]).toAbsolutePath(); Files.createDirectory(directory);
        EnterpriseReadAccess access = new EnterpriseReadAccess();
        EnterpriseReadFactory factory = new EnterpriseReadFactory();
        BusinessReportApi business = new BusinessReportApi(access);
        boolean businessMayClose = true;
        try {
            var prepared = ManagedApplications.prepare(factory, EnterpriseReadFactory.definition(business.uri()));
            prepared.write(directory.resolve("bundle"));
            writeHostFiles(directory, args[1], args[2], args[3], prepared.releaseRef());
            ManagedApplications.adminInstall(directory.resolve("install.json"));
            ManagedServiceLaunch launch = ManagedApplications.launch(factory, directory.resolve("host.json"), access);
            // Shutdown order is HTTP intake/readers, service workers, then borrowed application/source resources.
            ManagedAgentService service = null;
            try {
                service = ManagedAgentService.assemble(launch.domains(), launch.maximumDomains());
                businessMayClose = false;
                service.start();
                try (SessionHttpServer server = new SessionHttpServer(service, launch.authenticator(), launch.bindAddress(), 16, 128);
                     AgentClient client = AgentClient.open(options(server.uri(), access.currentToken::get, "alice"))) {
                    verify(client, server.uri(), access, business, factory, directory, args[1], args[2], password);
                }
            } finally {
                // If close cannot confirm its borrowers stopped, retain the resources they may still use.
                if (service != null) service.close();
                businessMayClose = true;
                launch.resources().close();
            }
        } finally {
            if (businessMayClose) business.close();
        }
    }

    public static void writeHostFiles(Path directory, String jdbc, String user, String passwordEnv, String release) throws Exception {
        byte[] key = new byte[32]; new java.security.SecureRandom().nextBytes(key);
        privateFile(directory.resolve("key.txt"), Base64.getEncoder().encodeToString(key));
        privateFile(directory.resolve("model.txt"), "controlled-model-fixture");
        privateFile(directory.resolve("read.txt"), "fixture-read-key-v1");
        Map<String, Object> source = Map.of("url", jdbc, "user", user, "password", Map.of("env", passwordEnv));
        Map<String, Object> host = new LinkedHashMap<>();
        host.put("schema", "cfa.managed-read-host/v1"); host.put("mode", "PREVIEW");
        host.put("scope", Map.of("authorityId", "enterprise-host", "tenantId", "merchant-a", "applicationId", "report-agent"));
        host.put("executionScope", "enterprise-read"); host.put("source", source);
        host.put("inboxKey", Map.of("file", "key.txt"));
        host.put("material", Map.of("namespace", "enterprise-read", "keyAuthorityId", "fixture-key-authority",
                "writeKeyId", "v1", "keys", List.of(Map.of("keyId", "v1", "secret", Map.of("file", "key.txt")))));
        host.put("releases", List.of(Map.of("bundle", "bundle", "credentials", List.of(
                Map.of("authorityId", "fixture", "logicalId", "model", "secret", Map.of("file", "model.txt")),
                Map.of("authorityId", "enterprise-secrets", "logicalId", "reports-reader", "secret", Map.of("file", "read.txt"))))));
        host.put("defaultReleaseRef", release); host.put("listen", Map.of("host", "127.0.0.1", "port", 0));
        // No static auth map: the same current enterprise callback authenticates HTTP and original-owner recovery.
        Files.write(directory.resolve("host.json"), tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsBytes(host));
        Files.write(directory.resolve("install.json"), InternalMaterialCodec.encode(
                Map.of("schema", "cfa.managed-read-install/v1", "source", source), 65536).bytes());
    }

    private static void verify(AgentClient client, URI uri, EnterpriseReadAccess access, BusinessReportApi business,
            EnterpriseReadFactory factory, Path directory, String jdbc, String user, String password) throws Exception {
        List<String> passed = new ArrayList<>();
        var parent = ParentScopeRef.of(await(client.creationScope()).scope());
        CommandReceipt created = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), key("create-normal"))));
        SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
        try (SessionHandle handle = client.session(session)) {
            CommandKey originalKey = key("normal");
            CommandReceipt admitted = accepted(await(handle.submit(SubmitRequest.text("Read daily sales"), originalKey)));
            TurnRef turn = ((CommandReceipt.TurnAccepted) admitted.result()).turnRef();
            TurnResponse completed = terminal(handle, turn);
            require(completed.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED, "NORMAL_NOT_COMPLETED");
            require(business.acceptedReads.get() == 1, "ONE_REAL_HTTP_READ_REQUIRED");
            OutputCursor originalCursor = OutputCursor.first(completed);
            OutputPage outputs = await(handle.outputs(originalCursor, PageReadLimits.maximum()));
            OutputRef payload = outputs.items().stream().filter(item -> item.kind() == OutputRef.Kind.TOOL_RESULT).findFirst().orElseThrow();
            PublicMaterialRef material = PublicMaterialRef.from(payload);
            var content = (PublicContent.ToolResult) await(handle.content(material, ContentReadOptions.of(65536)));
            require(content.payload().structuredJson().orElseThrow().contains("controlled-sensitive-report"), "REAL_BUSINESS_PAYLOAD_REQUIRED");
            passed.add("real-http-trusted-actor-and-original-public-material");

            try (AgentClient bob = AgentClient.open(options(uri, () -> "fixture-bob", "bob")); SessionHandle other = bob.session(session)) {
                denied(other.turn(turn));
            }
            passed.add("different-owner-cannot-read-original-session");

            access.currentToken.set("fixture-token-v2");
            try (AgentClient old = AgentClient.open(options(uri, () -> "fixture-token-v1", "alice"))) { denied(old.creationScope()); }
            CommandLookup recovered = await(handle.command(originalKey));
            require(recovered.status() == CommandLookup.Status.FOUND
                    && Arrays.equals(CommandReceiptCodec.encode(admitted).bytes(), CommandReceiptCodec.encode(recovered.commandView().orElseThrow().receipt()).bytes()),
                    "TOKEN_ROTATION_MUST_KEEP_ORIGINAL_RECEIPT");
            passed.add("token-rotation-keeps-exact-owner-and-original-receipt");

            Map<String, String> receiptsBefore = originalReceipts(jdbc, user, password, turn);
            access.resourceAllowed.set(false);
            denied(handle.content(material, ContentReadOptions.of(65536)));
            denied(handle.outputs(originalCursor, PageReadLimits.maximum()));
            TurnResponse restricted = await(handle.turn(turn));
            OutputPage hidden = await(handle.outputs(OutputCursor.first(restricted), PageReadLimits.maximum()));
            require(hidden.items().isEmpty(), "CURRENT_VIEW_MUST_HIDE_DEPENDENT_HISTORY");
            require(receiptsBefore.equals(originalReceipts(jdbc, user, password, turn)), "DISCLOSURE_MUST_NOT_REWRITE_ORIGINAL_RECEIPTS");
            passed.add("resource-revocation-hides-historical-material-and-old-page");

            access.resourceAllowed.set(true);
            privateFile(directory.resolve("read.txt"), "fixture-read-key-v2"); business.credential.set("fixture-read-key-v2");
            CommandReceipt next = accepted(await(handle.submit(SubmitRequest.text("Read with rotated business credential"), key("credential-rotation"))));
            terminal(handle, ((CommandReceipt.TurnAccepted) next.result()).turnRef());
            require(business.acceptedReads.get() == 2, "CURRENT_BUSINESS_CREDENTIAL_MUST_BE_USED");
            passed.add("business-credential-resolved-again-per-dispatch");
        }

        // A model cannot choose another resource or inject an actor into the adapter invocation.
        int beforeForgery = business.acceptedReads.get();
        SessionRef forgedSession = create(client, parent, "forged");
        try (SessionHandle handle = client.session(forgedSession)) {
            var receipt = accepted(await(handle.submit(SubmitRequest.text("forge-resource"), key("forged-submit"))));
            terminal(handle, ((CommandReceipt.TurnAccepted) receipt.result()).turnRef());
            require(business.acceptedReads.get() == beforeForgery, "MODEL_ARGUMENTS_MUST_NOT_CHANGE_TARGET_OR_ACTOR");
        }
        passed.add("model-resource-and-actor-forgery-refused-before-http");

        // Denied current resource must stop before a model or business read is dispatched.
        access.resourceAllowed.set(false);
        int modelsBefore = factory.modelCalls.values().stream().mapToInt(java.util.concurrent.atomic.AtomicInteger::get).sum();
        SessionRef deniedSession = create(client, parent, "denied");
        try (SessionHandle handle = client.session(deniedSession)) {
            var receipt = accepted(await(handle.submit(SubmitRequest.text("No current report grant"), key("denied-submit"))));
            terminal(handle, ((CommandReceipt.TurnAccepted) receipt.result()).turnRef());
        }
        require(business.acceptedReads.get() == beforeForgery
                && factory.modelCalls.values().stream().mapToInt(java.util.concurrent.atomic.AtomicInteger::get).sum() == modelsBefore,
                "REVOKED_GRANT_MUST_STOP_NEW_DISPATCH");
        passed.add("current-resource-denial-stops-new-external-dispatch");

        access.resourceAllowed.set(true);
        SessionRef lateSession = create(client, parent, "late");
        try (SessionHandle handle = client.session(lateSession)) {
            BusinessReportApi.Hold hold = business.holdNext();
            var receipt = accepted(await(handle.submit(SubmitRequest.text("Hold the business read until revocation"), key("late-submit"))));
            TurnRef turn = ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
            try {
                require(hold.entered.await(15, TimeUnit.SECONDS), "REAL_HTTP_READ_DID_NOT_ENTER");
                access.resourceAllowed.set(false);
            } finally { hold.release.countDown(); }
            TurnResponse stopped = terminal(handle, turn);
            var termination = stopped.turn().progress().termination().orElseThrow();
            require(termination.reason() == TurnView.Termination.Reason.FAILED,
                    "REVOKED_LATE_RESULT_REQUIRES_FAILED_TURN");
            String run = runId(jdbc, user, password, turn);
            require("read.resource-forbidden".equals(nativeTerminationCode(jdbc, user, password, run)),
                    "REVOKED_LATE_RESULT_REQUIRES_ORIGINAL_RESOURCE_STOP");
            require(factory.modelCalls.get(run).get() == 1, "LATE_RESULT_MUST_NOT_REACH_ANOTHER_MODEL_CALL");
            Map<String, String> original = originalReceipts(jdbc, user, password, turn);
            boolean retainedObservation = original.entrySet().stream().anyMatch(entry -> {
                if (!entry.getKey().endsWith("/tool")) return false;
                String selected = original.get(entry.getKey() + ":result");
                return selected != null && !selected.equals(entry.getValue());
            });
            require(retainedObservation, "ORIGINAL_OBSERVATION_AND_DISTINCT_STOP_SELECTION_REQUIRED");
            access.resourceAllowed.set(true);
            terminal(handle, turn);
            require(original.equals(originalReceipts(jdbc, user, password, turn)) && factory.modelCalls.get(run).get() == 1,
                    "RESTORING_PERMISSION_MUST_NOT_REWRITE_ORIGINAL_SELECTION");
            passed.add("late-observation-retained-with-distinct-native-stop-selection");
        }
        Map<String, Object> result = Map.of("passed", true, "scenarios", passed, "businessHttpReads", Integer.toString(business.acceptedReads.get()),
                "modelCalls", Integer.toString(factory.modelCalls.values().stream().mapToInt(java.util.concurrent.atomic.AtomicInteger::get).sum()),
                "scope", "controlled-loopback-http-and-native-postgresql", "productionQualification", "NOT_EVALUATED");
        byte[] bytes = InternalMaterialCodec.encode(result, 16384).bytes(); Files.write(directory.resolve("result.json"), bytes);
        System.out.println(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
    }

    private static SessionRef create(AgentClient client, ParentScopeRef parent, String name) throws Exception {
        var receipt = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), key("create-" + name))));
        return ((CommandReceipt.SessionCreated) receipt.result()).sessionRef();
    }
    private static TurnResponse terminal(SessionHandle handle, TurnRef turn) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        do {
            TurnResponse response = await(handle.turn(turn));
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) return response;
            Thread.sleep(40);
        } while (System.nanoTime() < until);
        throw new IllegalStateException("ORIGINAL_TURN_DID_NOT_SETTLE");
    }
    private static Map<String, String> originalReceipts(String jdbc, String user, String password, TurnRef turn) throws Exception {
        String run = runId(jdbc, user, password, turn); Map<String, String> receipts = new TreeMap<>();
        try (Connection connection = DriverManager.getConnection(jdbc, user, password);
             PreparedStatement query = connection.prepareStatement("SELECT effect_id,operation,result_digest FROM cfa_durable_receipt WHERE run_id=? ORDER BY effect_id,operation")) {
            query.setString(1, run); query.setQueryTimeout(5);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) receipts.put(rows.getString(1) + "/" + rows.getString(2), rows.getString(3)); }
        }
        return receipts;
    }
    /** Reads the same original Run's verified emission envelope; public termination is a separate lifecycle view. */
    private static String nativeTerminationCode(String jdbc, String user, String password, String run) throws Exception {
        String result = null;
        try (Connection connection = DriverManager.getConnection(jdbc, user, password)) {
            connection.setReadOnly(true);
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT payload,digest FROM cfa_durable_session_fact WHERE run_id=?::uuid "
                            + "AND origin_kind='EMISSION' AND schema_id='compileflow-agent.accepted-fact/v1' ORDER BY emission_seq")) {
                query.setString(1, run); query.setQueryTimeout(5);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        byte[] envelope = rows.getBytes(1);
                        require(io.github.ohyusu.longo.durable.evidence.EvidenceDigests.sha256(envelope).equals(rows.getString(2)),
                                "ORIGINAL_EMISSION_DIGEST_REQUIRED");
                        byte[] payload = com.alibaba.compileflow.durable.spi.store.DurableStore.Envelope.fromStoredBytes(envelope).payload();
                        var fact = tools.jackson.databind.json.JsonMapper.builder().build().readTree(payload);
                        require(fact.path("schemaVersion").asInt(-1) == 1 && run.equals(fact.path("runId").asText()),
                                "ORIGINAL_EMISSION_RUN_REQUIRED");
                        if (fact.path("outcome").path("terminal").asBoolean(false)) {
                            require(result == null, "ONE_ORIGINAL_TERMINAL_EMISSION_REQUIRED");
                            result = fact.path("outcome").path("reasonCode").asText();
                        }
                    }
                }
            }
        }
        require(result != null, "ORIGINAL_TERMINAL_EMISSION_REQUIRED");
        return result;
    }

    private static String runId(String jdbc, String user, String password, TurnRef turn) throws Exception {
        try (Connection connection = DriverManager.getConnection(jdbc, user, password);
             PreparedStatement query = connection.prepareStatement("SELECT run_id::text FROM cfa_durable_submission WHERE session_id=? AND turn_id=?")) {
            query.setString(1, turn.sessionRef().sessionId()); query.setString(2, turn.turnId()); query.setQueryTimeout(5);
            try (ResultSet rows = query.executeQuery()) { require(rows.next(), "ORIGINAL_RUN_REQUIRED"); String run = rows.getString(1); require(!rows.next(), "ORIGINAL_RUN_MUST_BE_UNIQUE"); return run; }
        }
    }
    private static ClientOptions options(URI uri, java.util.function.Supplier<String> token, String subject) {
        return ClientOptions.of(uri, token, "enterprise-idp", subject, ClientOptions.ActorKind.HUMAN,
                Duration.ofSeconds(15), 4_194_304, 16_777_216);
    }
    private static void privateFile(Path path, String value) throws Exception {
        Files.writeString(path, value); Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
    }
    private static CommandKey key(String value) { return CommandKey.of("enterprise-read-" + value); }
    private static CommandReceipt accepted(CommandReply<?> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "ACCEPTANCE_UNCONFIRMED_KEEP_ORIGINAL_KEY");
        return ((CommandReply.Accepted<?>) reply).receipt();
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(20, TimeUnit.SECONDS); }
    private static void denied(CompletionStage<?> stage) throws Exception {
        try { await(stage); throw new IllegalStateException("CURRENT_AUTHORITY_EXPECTED_DENIAL"); }
        catch (ExecutionException expected) {
            require(expected.getCause() instanceof ReadFailure, "DENIAL_MUST_BE_CLASSIFIED_READ_FAILURE");
        }
    }
    private static void require(boolean condition, String code) { if (!condition) throw new IllegalStateException(code); }
}
