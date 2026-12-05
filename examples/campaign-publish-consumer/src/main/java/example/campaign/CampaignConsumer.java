package example.campaign;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolResultResolution;
import io.github.ohyusu.longo.durable.admission.*;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.*;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.json.JsonMapper;

/** External application consumer. Its explicit CLI is also used by the independent JUnit carrier. */
public final class CampaignConsumer {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String ACTOR = "campaign-reviewer";
    static final String POLICY = "campaign.publish.exact.v1";
    static final String INPUT_SCHEMA = """
        {"type":"object","additionalProperties":false,"required":["campaignId","expectedRevision","contentDigest"],
         "properties":{"campaignId":{"type":"string"},"expectedRevision":{"type":"integer","minimum":1},
                       "contentDigest":{"type":"string","pattern":"^[0-9a-f]{64}$"}}}
        """;
    final Map<String,Object> configuration;
    final Path statePath;
    final Path outputPath;
    final Map<String,Object> state;
    final Map<String,Object> facts = new LinkedHashMap<>();
    final PGSimpleDataSource database;
    final String scope;
    final String artifactDigest;
    final String phase;
    final String trustedConfigurationDigest;
    final AtomicInteger blockedEvidenceReads = new AtomicInteger();

    CampaignConsumer(String phase, Path configurationPath, Path statePath, Path outputPath) throws Exception {
        this.phase = phase;
        this.configuration = object(configurationPath);
        this.statePath = statePath.toAbsolutePath().normalize();
        this.outputPath = outputPath.toAbsolutePath().normalize();
        check(!Files.exists(this.outputPath), "Phase output already exists; refusing before any action");
        check(!this.outputPath.equals(this.statePath)
                && !this.outputPath.equals(configurationPath.toAbsolutePath().normalize())
                && !this.statePath.equals(configurationPath.toAbsolutePath().normalize()), "Distinct CLI files required");
        this.state = Files.exists(this.statePath) ? object(this.statePath) : new LinkedHashMap<>();
        if (phase.equals("prepare")) check(!state.containsKey("runId"), "A new intent requires a new state file");
        scope = text(configuration, "scope");
        check(scope.matches("campaign_[a-z0-9_]+"), "Only an explicitly owned fixture scope is accepted");
        database = new PGSimpleDataSource();
        database.setURL(requiredEnvironment("CAMPAIGN_TEST_DB_URL"));
        database.setUser(requiredEnvironment("CAMPAIGN_TEST_DB_USER"));
        database.setPassword(requiredEnvironment("CAMPAIGN_TEST_DB_PASSWORD"));
        database.setConnectTimeout(3);
        database.setSocketTimeout(15);
        Path artifact = Path.of(CampaignConsumer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        check(Files.isRegularFile(artifact) && artifact.getFileName().toString().endsWith(".jar"),
                "The external Main must run from its packaged consumer JAR");
        artifactDigest = sha(Files.readAllBytes(artifact));
        trustedConfigurationDigest = trustedConfigurationDigest();
        if (!phase.equals("init") && !phase.equals("prepare")) {
            check(trustedConfigurationDigest.equals(text(state, "trustedConfigurationSha256")),
                    "Original trusted configuration changed");
            check(artifactDigest.equals(text(state, "consumerJarSha256")), "Original consumer artifact changed");
        }
        facts.put("trustedConfigurationSha256", trustedConfigurationDigest);
        facts.put("phase", phase); facts.put("pid", ProcessHandle.current().pid());
        facts.put("startedAt", Instant.now().toString()); facts.put("mode", text(configuration, "mode"));
        facts.put("consumerJarSha256", artifactDigest); facts.put("externalProviderRequests", 0);
        facts.put("publicationContract", "NONE"); facts.put("qualification", "PREVIEW");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            System.err.println("Usage: java -cp <consumer.jar:runtime-classpath> example.campaign.CampaignConsumer"
                    + " <init|prepare|approve|approve-loss|inspect-unknown|inspect-cancelled|recover|cancel|recover-cancel|material-cut|material-missing|material-restore|expire>"
                    + " <case.json> <state.json> <phase-result.json>");
            System.exit(2);
        }
        CampaignConsumer main = new CampaignConsumer(args[0], Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
        Throwable phaseFailure = null;
        try {
            main.execute();
            main.facts.put("passed", true);
            main.saveState();
        } catch (Throwable failure) {
            phaseFailure = failure;
            main.facts.put("passed", false);
            main.facts.put("failureType", failure.getClass().getName());
            main.facts.put("failureMessage", String.valueOf(failure.getMessage()));
            failure.printStackTrace();
            throw failure;
        } finally {
            try {
                main.facts.put("finishedAt", Instant.now().toString());
                Files.createDirectories(main.outputPath.getParent());
                Files.write(main.outputPath, JSON.writeValueAsBytes(main.facts), StandardOpenOption.CREATE_NEW);
            } catch (Throwable reportFailure) {
                if (phaseFailure == null) throw reportFailure;
                if (reportFailure != phaseFailure) phaseFailure.addSuppressed(reportFailure);
            }
        }
    }

    void execute() throws Exception {
        if (phase.equals("init")) { initialize(); return; }
        if (phase.equals("material-cut") || phase.equals("material-restore")) { materialMutation(); return; }
        boolean initial = phase.equals("prepare");
        boolean allowWrite = phase.equals("approve") || phase.equals("approve-loss");
        boolean loseAck = phase.equals("approve-loss");
        CampaignTarget target = new CampaignTarget(database, scope, text(configuration, "campaignId"),
                text(configuration, "businessKey"), allowWrite, loseAck);
        ControlledModel model = new ControlledModel(initial, text(configuration, "input"));
        PostgresDurableAgentInbox inbox = new PostgresDurableAgentInbox(database, scope,
                new SecretKeySpec(Files.readAllBytes(Path.of(text(configuration, "inboxKeyFile"))), "AES"));
        DurableEvidenceStore evidence = applicationEvidencePort(new PostgresDurableEvidenceStore(database, scope, 5));
        var deployment = deployment(model, target);
        String bindingDigest = DurableAgentBindingIdentity.create(deployment).digest();
        facts.put("deploymentBindingSha256", bindingDigest);
        if (!initial) check(bindingDigest.equals(text(state, "deploymentBindingSha256")),
                "Original semantic deployment binding changed");
        facts.put("hostCloseAttempted", false);
        facts.put("hostClosedSuccessfully", false);
        try (var host = new DurableAgentHost(new PostgresDurableStore(database), evidence,
                digest -> bindingDigest.equals(digest.value()) ? Optional.of(deployment) : Optional.empty(),
                inbox, Clock.systemUTC(), config -> config
                    .runtimeMode(ProcessRuntimeMode.valueOf(text(configuration, "mode")))
                    .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(200), "campaign-consumer"))
                    .shutdownTimeout(Duration.ofSeconds(5))
                    .worker(new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                            Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                    .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(50), 100)),
                DurableAgentPublication.NONE)) {
            switch (phase) {
                case "prepare" -> prepare(host, deployment, inbox);
                case "approve", "approve-loss" -> approve(host, inbox, target, loseAck);
                case "inspect-unknown" -> inspectUnknown(host);
                case "inspect-cancelled" -> inspectCancelled(host);
                case "recover", "recover-cancel" -> recover(host, target, phase.equals("recover-cancel"));
                case "cancel" -> cancel(host);
                case "material-missing" -> materialMissing(host);
                case "expire" -> expire(host, inbox);
                default -> throw new IllegalArgumentException("Unsupported phase");
            }
            facts.put("hostCloseAttempted", true);
        } finally {
            facts.put("controlledModelCalls", model.calls.get());
            facts.put("blockedEvidenceReads", blockedEvidenceReads.get());
            facts.put("targetExecutorEntries", target.executorEntries.get());
            facts.put("businessIntentConflictRejections", target.intentConflictRejections.get());
            facts.put("targetMutationCallbacksBeforeCommit", target.mutationCallbacks.get());
            facts.put("publicationInsertObservationsBeforeCommit", target.publicationsCreated.get());
            facts.put("lostCommitAcknowledgements", target.lostCommitAcknowledgements.get());
            // A thrown close is retained as a phase failure; this field never asserts success.
            facts.put("hostCloseAttempted", true);
            if (!initial) check(model.calls.get() == 0, "A resumed original must not call the controlled model");
        }
        facts.put("hostClosedSuccessfully", true);
        if (phase.equals("recover-cancel")) {
            check(target.executorEntries.get() == 0 && model.calls.get() == 0,
                    "Closing original cancelled recovery did not dispatch new work");
            check(observationCount("tool") == 1 && observationCount("tool:result") == 0,
                    "Cancelled recovery retains only original fact after Host close");
        }
    }

    DurableAgentDeployment deployment(ControlledModel model, CampaignTarget target) {
        Tool tool = Tool.builder("publishCampaign").description("Conditionally publish this exact campaign draft")
                .inputSchema(INPUT_SCHEMA).effect(EffectKind.WRITE).timeout(Duration.ofSeconds(30)).completesRun()
                .synchronous((invocation, context) -> { throw new AssertionError("Exact Durable binding is mandatory"); })
                .build();
        Agent agent = Agent.builder().id("campaign-publish-consumer").version("1")
                .instructions("Request the exact conditional campaign publication").model(model).tool(tool).build();
        ResolvedTool resolved = new ResolvedTool(ContributionIdentity.of("harness.agent:" + agent.id().value(), "1"), tool);
        boolean manual = Boolean.TRUE.equals(configuration.get("manualRecovery"));
        DurableToolBinding binding = manual
                ? BusinessToolBindings.manual(resolved, artifactDigest,
                    (invocation, attempt) -> target.execute(target.identity(invocation), invocation, attempt))
                : BusinessToolBindings.permanentReceipt(resolved, artifactDigest,
                    EffectRecoveryPlan.reconcile(2, 3, Duration.ofMillis(100), Duration.ofSeconds(30)),
                    target::identity, operation -> target.writesAllowed, target,
                    BusinessToolBindings.failRunOnConflict(new PostgresDurableStore(database)));
        long approvalSeconds = number(configuration, "approvalSeconds");
        DurableAgentHostPolicy policy = new DurableAgentHostPolicy(
                Optional.of(context -> CompletableFuture.completedFuture(
                    DurableToolAdmissionDecision.requireApproval("campaign.review", "Review exact conditional publish",
                            POLICY, Instant.now().plusSeconds(approvalSeconds)))),
                Optional.empty(), sha(("campaign-policy-v2:" + trustedConfigurationDigest).getBytes(StandardCharsets.UTF_8)));
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), artifactDigest,
                List.of(DurableModelBinding.agentDefault(agent, artifactDigest)), List.of(binding), policy);
    }

    void initialize() throws Exception {
        Flyway.configure().dataSource(database).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_evidence_schema_history").baselineOnMigrate(true)
                .baselineVersion("0").locations("classpath:db/longo/durable").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_business_schema_history").baselineOnMigrate(true)
                .baselineVersion("0").locations("classpath:db/longo-business/postgres").load().migrate();
        String ddl;
        try (var input = CampaignConsumer.class.getResourceAsStream("/business-schema.sql")) {
            check(input != null, "Business schema is packaged"); ddl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection c = database.getConnection(); Statement statement = c.createStatement()) { statement.execute(ddl); }
        try (Connection c = database.getConnection(); var insert = c.prepareStatement(
                "INSERT INTO campaign_draft(scope,campaign_id,revision,state,content_digest,content_text) VALUES(?,?,?,'DRAFT',?,?)")) {
            insert.setString(1, scope); insert.setString(2, text(configuration, "campaignId"));
            insert.setLong(3, number(configuration, "initialRevision"));
            String content = text(configuration, "content");
            insert.setString(4, sha(content.getBytes(StandardCharsets.UTF_8))); insert.setString(5, content);
            check(insert.executeUpdate() == 1, "One independent campaign draft is initialized");
        }
        facts.put("initialized", true);
    }

    void prepare(DurableAgentHost host, DurableAgentDeployment deployment, PostgresDurableAgentInbox inbox) throws Exception {
        check(!state.containsKey("runId"), "A new intent requires a new state file");
        state.clear();
        state.put("trustedConfigurationSha256", trustedConfigurationDigest);
        state.put("deploymentBindingSha256", DurableAgentBindingIdentity.create(deployment).digest());
        host.start();
        RunId run = host.agents().start(deployment, AgentRequest.text("Publish the reviewed campaign draft")
                .withLimits(RunLimits.builder().maxProviderTurns(1).maxToolCalls(1)
                        .maxDuration(Duration.ofMinutes(4)).build())).id();
        state.put("runId", run.value()); state.put("consumerJarSha256", artifactDigest);
        await(() -> !inbox.pending(run).isEmpty(), "original native approval pending");
        check(inbox.pending(run).size() == 1, "Exactly one pending approval");
        var pending = inbox.pending(run).get(0);
        var request = host.agents().approvalRequest(run, pending.requestRef(), pending.deadline());
        check(request.call().input().raw().equals(text(configuration, "input")), "Original final input is exact");
        check(request.call().toolName().equals("publishCampaign") && request.effectKind() == EffectKind.WRITE, "Exact WRITE");
        check(request.runId().equals(run) && request.approvalId().equals(pending.approvalId()), "Original approval identity");
        check(request.policy().equals(POLICY) && request.expiresAt().equals(pending.deadline()), "Original policy and deadline");
        Instant observedAt = Instant.now();
        check(observedAt.isBefore(pending.deadline()), "Original approval observed before its own deadline");
        state.put("approvalObservedAt", observedAt.toString());
        state.put("eventId", pending.eventId().toString()); state.put("approvalId", pending.approvalId());
        state.put("requestRef", pending.requestRef()); state.put("deadline", pending.deadline().toString());
        state.put("turnId", request.turnId().value()); state.put("callId", request.call().id().value());
        state.put("inputSha256", sha(request.call().input().raw().getBytes(StandardCharsets.UTF_8)));
        state.put("reviewViewSha256", reviewDigest(request, pending.requestRef()));
        facts.put("originalApprovalFrozen", true); facts.put("beforeApprovalPublicationCount", publicationCount());
        check(publicationCount() == (Boolean.TRUE.equals(configuration.get("existingPublication")) ? 1 : 0),
                "Preparing approval must not mutate the actual target");
    }

    void approve(DurableAgentHost host, PostgresDurableAgentInbox inbox, CampaignTarget target, boolean loseAck) throws Exception {
        RunId run = run();
        var pending = inbox.pending(run);
        check(pending.size() == 1, "Original pending approval survived a fresh JVM");
        var item = pending.get(0);
        check(item.eventId().toString().equals(text(state, "eventId"))
                && item.requestRef().equals(text(state, "requestRef"))
                && item.approvalId().equals(text(state, "approvalId"))
                && item.deadline().toString().equals(text(state, "deadline")), "Original event/ref/deadline are unchanged");
        var request = host.agents().approvalRequest(run, item.requestRef(), item.deadline());
        check(reviewDigest(request, item.requestRef()).equals(text(state, "reviewViewSha256")), "Original review view unchanged");
        check(request.call().input().raw().equals(text(configuration, "input")), "Approved final input unchanged");
        expect(SecurityException.class, () -> completeApproval(inbox, host, run, item.eventId(), "untrusted-caller"),
                "Consumer rejects unauthorized actor at the actual approval ingress");
        check(inbox.pending(run).equals(pending) && target.executorEntries.get() == 0,
                "Consumer actor rejection leaves original native approval unchanged");
        facts.put("consumerActorRejectedBeforeInbox", true);
        expect(IllegalArgumentException.class, () -> completeApproval(inbox, host, RunId.of(UUID.randomUUID().toString()),
                item.eventId(), ACTOR), "Longo Inbox associates the original event with its original Run");
        check(inbox.pending(run).equals(pending) && target.executorEntries.get() == 0,
                "Longo Inbox wrong-Run rejection leaves original approval unchanged");
        facts.put("inboxWrongRunRejected", true);
        if (configuration.containsKey("priorStateFile")) {
            Map<String,Object> prior = object(Path.of(text(configuration, "priorStateFile")));
            expect(IllegalArgumentException.class, () -> completeApproval(inbox, host, run,
                    UUID.fromString(text(prior, "eventId")), ACTOR), "An earlier Run approval cannot authorize this new intent");
            check(inbox.pending(run).equals(pending) && target.executorEntries.get() == 0,
                    "Wrong original event leaves this approval unchanged");
            facts.put("priorRunApprovalRejected", true);
        }
        check(Instant.now().isBefore(item.deadline()), "Normal approval occurs before original deadline");
        completeApproval(inbox, host, run, item.eventId(), ACTOR);
        completeApproval(inbox, host, run, item.eventId(), ACTOR);
        check(inbox.pending(run).isEmpty() && target.executorEntries.get() == 0,
                "Duplicate original completion does not execute before worker start");
        facts.put("originalEventCompletedTwice", true);
        host.start();
        if (loseAck) {
            await(() -> target.lostCommitAcknowledgements.get() == 1 && optionalTool(host, run).map(ActiveEffect::reviewRequired).orElse(false),
                    "committed target ACK loss reaches original native review");
            ActiveEffect effect = tool(host, run);
            check(!host.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status().isTerminal(),
                    "First executing JVM exits before original Run is settled");
            saveEffect(effect);
            facts.put("originalRunUnsettledAtExit", true); facts.put("originalEffectReviewRequiredAtExit", true);
        } else {
            await(() -> host.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status().isTerminal(),
                    "native original business execution terminal");
            recordResult(host, run);
        }
    }

    void inspectUnknown(DurableAgentHost host) {
        RunId run = run(); ActiveEffect effect = tool(host, run);
        check(effect.reviewRequired() && effect.effectId().equals(text(state, "effectId"))
                && effect.reviewRevision() == number(state, "reviewRevision"), "Same original effect and review fence still need review");
        check(!host.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status().isTerminal(),
                "Fresh JVM observes original Run still unsettled");
        facts.put("originalRunStillUnsettled", true); facts.put("originalEffectStillReviewRequired", true);
        facts.put("reviewRevision", effect.reviewRevision());
    }

    void recover(DurableAgentHost host, CampaignTarget target, boolean cancelled) throws Exception {
        RunId run = run();
        ProcessRun before = host.operator().getRun(new ProcessRunId(run.value())).orElseThrow();
        ActiveEffect effect = tool(host, run);
        check(effect.effectId().equals(text(state, "effectId")), "Only the original effect may be confirmed");
        if (!cancelled) check(effect.reviewRevision() == number(state, "reviewRevision"),
                "Original review fence is unchanged before confirmation");
        ToolInvocation original = host.recovery().toolInvocation(run, effect.effectId());
        check(original.runId().equals(run) && original.callId().value().equals(text(state, "callId"))
                && original.turnId().value().equals(text(state, "turnId"))
                && sha(original.input().raw().getBytes(StandardCharsets.UTF_8)).equals(text(state, "inputSha256")),
                "Recovery uses the exact original final invocation");
        BusinessOperation operation = target.identity(original);
        BusinessProof proof = target.receipts().query(operation);
        check(proof.operation().equals(operation) && proof.kind() == BusinessProof.Kind.OPERATION_RESULT,
                "Actual target proves the exact original business operation");
        ToolResult result = proof.result().orElseThrow();
        if (cancelled) {
            check(before.status() == ProcessRunStatus.CANCELLED && !before.activeWork().isEmpty(), "Committed cancel with unsettled fact");
            long oldRevision = number(state, "preCancelReviewRevision");
            check(effect.reviewRevision() > oldRevision, "Cancellation advances original review fence");
            Throwable stale = expect(RuntimeException.class,
                    () -> host.recovery().confirmToolResult(resolution(original, effect, result, oldRevision)),
                    "Old native review revision is rejected");
            check(messages(stale).contains("Effect review revision changed"), "Exact stale-revision rejection");
            facts.put("staleOriginalReviewRejected", true);
        } else {
            Map<String,Object> changed = new LinkedHashMap<>(JSON.readValue(original.input().raw(), Map.class));
            changed.put("contentDigest", "f".repeat(64));
            ToolInvocation altered = new ToolInvocation(original.runId(), original.turnId(), original.callId(),
                    original.toolName(), ToolInput.json(JSON.writeValueAsString(changed)), original.context());
            expect(IllegalArgumentException.class, () -> host.recovery().confirmToolResult(
                    resolution(altered, effect, result, effect.reviewRevision())), "Altered original final invocation is rejected");
            facts.put("alteredRecoveryObjectRejected", true);
        }
        ProcessRun settled;
        try (var operations = new CampaignOperations(this, host, target, effect)) {
            settled = operations.reconcile();
        }
        check(target.executorEntries.get() == 0, "Original proof confirmation never invokes another WRITE");
        if (cancelled) {
            check(settled.status() == ProcessRunStatus.CANCELLED
                    && Objects.equals(settled.completedAt(), before.completedAt())
                    && Objects.equals(settled.termination(), before.termination())
                    && settled.activeWork().isEmpty(), "Original cancel remains exact while Effect fact is settled");
            check(observationCount("tool") == 1 && observationCount("tool:result") == 0,
                    "Original fact retained without new low-level result selection");
            host.start();
            check(host.agents().result(run) instanceof DurableAgentResult.Cancelled, "Public result remains cancelled");
            facts.put("cancelledLifecycleUnchanged", true); facts.put("newResultSelectionCount", 0);
            facts.put("scopeExcludesManagedSessionHistoryAdoption", true);
        } else {
            host.start();
            await(() -> !(host.agents().result(run) instanceof DurableAgentResult.NotCompleted), "Original confirmed result completes");
            check(host.agents().result(run) instanceof DurableAgentResult.Completed, "Known original Agent result");
            var complete = (DurableAgentResult.Completed) host.agents().result(run);
            check(complete.result().termination() == RunTermination.COMPLETED, "Original successful result");
            check(complete.result().text().equals(target.receipts().canonicalReceipt(operation).orElseThrow()),
                    "Completed result is byte-exact original business receipt");
            recordResult(host, run);
        }
        facts.put("originalEffectId", effect.effectId()); facts.put("confirmedReviewRevision", effect.reviewRevision());
        facts.put("originalBusinessIntentDigest", operation.intentDigest());
    }

    void cancel(DurableAgentHost host) throws Exception {
        RunId run = run(); ActiveEffect old = tool(host, run);
        state.put("preCancelReviewRevision", old.reviewRevision());
        host.start(); host.agents().cancel(run);
        await(() -> host.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status() == ProcessRunStatus.CANCELLED,
                "Original Run cancellation");
        ProcessRun cancelled = host.operator().getRun(new ProcessRunId(run.value())).orElseThrow();
        state.put("cancelledAt", String.valueOf(cancelled.completedAt()));
        state.put("cancelledTermination", String.valueOf(cancelled.termination()));
        facts.put("originalRunCancelled", true);
    }

    void materialMutation() throws Exception {
        String effect = text(state, "effectId");
        if (phase.equals("material-cut")) {
            String digest;
            try (Connection c=database.getConnection(); var q=c.prepareStatement(
                    "SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='tool:request'")) {
                q.setString(1,scope); q.setString(2,text(state,"runId")); q.setString(3,effect);
                try(var rows=q.executeQuery()) { check(rows.next(),"Original request receipt exists"); digest=rows.getString(1);
                    check(!rows.next(),"Exactly one original request receipt"); }
            }
            var evidence=new PostgresDurableEvidenceStore(database,scope,5);
            byte[] original=evidence.get(digest); check(sha(original).equals(digest),"Original content hash matches identity");
            Path backup=statePath.getParent().resolve("original-material-"+digest+".bin");
            Files.write(backup,original,StandardOpenOption.CREATE_NEW);
            state.put("materialDigest",digest);state.put("materialBackup",backup.toString());
            Path marker = materialMarker(digest);
            Files.write(marker, JSON.writeValueAsBytes(Map.of("scope", scope, "runId", text(state, "runId"),
                    "effectId", effect, "digest", digest)), StandardOpenOption.CREATE_NEW);
            check(Arrays.equals(evidence.get(digest), original), "Underlying original material remains byte-exact");
            facts.put("originalBytesRetainedPrivately",true);facts.put("materialDigest",digest);
            facts.put("originalStorageBytesUnchanged", true);
            facts.put("faultBoundary", "APPLICATION_EVIDENCE_PORT_READ_UNAVAILABLE");
        } else {
            String digest=text(state,"materialDigest");byte[] original=Files.readAllBytes(Path.of(text(state,"materialBackup")));
            check(sha(original).equals(digest),"Only the retained exact bytes may be restored");
            var evidence=new PostgresDurableEvidenceStore(database,scope,5);
            check(Arrays.equals(evidence.get(digest),original),"Underlying original bytes equal retained backup before availability restoration");
            verifyMaterialMarker(object(materialMarker(digest)));
            Files.delete(materialMarker(digest));
            check(Arrays.equals(evidence.get(digest),original),"Restored read returns the same original bytes");
            facts.put("sameByteReadAvailabilityRestored",true);facts.put("materialDigest",digest);
            facts.put("originalStorageBytesUnchanged", true);
            facts.put("faultBoundary", "APPLICATION_EVIDENCE_PORT_READ_UNAVAILABLE");
        }
        facts.put("fixtureFaultInjectionOnly",true);
    }

    Path materialMarker(String digest) {
        check(digest.matches("[0-9a-f]{64}"), "Exact original digest marker");
        return statePath.getParent().resolve("unavailable-original-" + digest + ".json");
    }
    void verifyMaterialMarker(Map<String,Object> marker) {
        check(text(marker, "scope").equals(scope) && text(marker, "runId").equals(text(state, "runId"))
                && text(marker, "effectId").equals(text(state, "effectId"))
                && text(marker, "digest").equals(text(state, "materialDigest")),
                "Application fault marker identifies only this original scope/Run/Effect/digest");
    }
    DurableEvidenceStore applicationEvidencePort(DurableEvidenceStore delegate) throws Exception {
        if (!state.containsKey("materialDigest")) return delegate;
        String unavailable = text(state, "materialDigest");
        if (!Files.exists(materialMarker(unavailable))) return delegate;
        verifyMaterialMarker(object(materialMarker(unavailable)));
        return new DurableEvidenceStore() {
            public void put(String digest, byte[] content) { delegate.put(digest, content); }
            public byte[] get(String digest) {
                if (digest.equals(unavailable)) {
                    blockedEvidenceReads.incrementAndGet();
                    throw new IllegalStateException("Original material unavailable at application evidence port");
                }
                return delegate.get(digest);
            }
            public Optional<String> receipt(String run, String effect, String operation, String requestDigest) {
                return delegate.receipt(run, effect, operation, requestDigest);
            }
            public void confirm(String run, String effect, String operation, String requestDigest, String resultDigest) {
                delegate.confirm(run, effect, operation, requestDigest, resultDigest);
            }
        };
    }

    void materialMissing(DurableAgentHost host) {
        ActiveEffect effect=tool(host,run());
        Throwable failure=expect(RuntimeException.class,()->host.recovery().toolInvocation(run(),effect.effectId()),
                "Unavailable original material cannot be reconstructed from a current request");
        check(messages(failure).toLowerCase(Locale.ROOT).contains("unavailable"),"Exact missing-material failure");
        ActiveEffect after = tool(host, run());
        check(after.effectId().equals(text(state,"effectId")) && after.reviewRevision()==number(state,"reviewRevision"),
                "Failed material lookup did not replace original effect or review revision");
        facts.put("reviewRevisionAfterMissingLookup", after.reviewRevision());
        check(after.reviewRequired()
                && !host.operator().getRun(new ProcessRunId(run().value())).orElseThrow().status().isTerminal(),
                "Original effect remains unknown and Run unsettled");
        check(observationCount("tool")==0 && observationCount("tool:result")==0,"No invented Tool result or selection");
        check(blockedEvidenceReads.get() > 0, "Real original recovery read reached the exact unavailable evidence port");
        facts.put("missingMaterialRemainedUnknown",true);facts.put("workersStarted",false);
        facts.put("faultBoundary", "APPLICATION_EVIDENCE_PORT_READ_UNAVAILABLE");
    }

    void expire(DurableAgentHost host,PostgresDurableAgentInbox inbox)throws Exception {
        RunId run=run();Instant deadline=Instant.parse(text(state,"deadline"));
        check(!inbox.pending(run).isEmpty(),"Original expiring approval exists before expiry check");
        var request=host.agents().approvalRequest(run,text(state,"requestRef"),deadline);
        check(reviewDigest(request,text(state,"requestRef")).equals(text(state,"reviewViewSha256")),"Exact original expiry view");
        host.start();
        while(Instant.now().isBefore(deadline.plusMillis(200)))Thread.sleep(20);
        facts.put("originalDeadline",deadline.toString());facts.put("lateApprovalAttemptAt",Instant.now().toString());
        trustedActor(ACTOR);
        Throwable rejection=expect(RuntimeException.class,()->inbox.complete(run,UUID.fromString(text(state,"eventId")),
                DurableToolApprovalDecision.approve(ACTOR,"Late original approval"),host.agents()),"Expired approval cannot authorize dispatch");
        facts.put("lateApprovalRejectionType",rejection.getClass().getName());
        await(()->host.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status().isTerminal(),"Natural approval deadline terminal");
        check(publicationCount()==0,"Expired approval has zero actual publication");
        check(observationCount("tool:request")==0,"No native WRITE invocation was begun after expiry");
        var completed = host.agents().result(run);
        check(completed instanceof DurableAgentResult.Completed, "Expired approval has an observable Agent result");
        var result = ((DurableAgentResult.Completed) completed).result();
        check(result.termination() == RunTermination.REJECTED
                && result.terminalFailure().orElseThrow().reasonCode().equals("approval.expired"),
                "Original natural approval deadline produced exact REJECTED/approval.expired");
        facts.put("naturalDeadlineElapsed",true); facts.put("approvalExpiryReasonCode", "approval.expired");
        recordResult(host,run);
    }

    ToolResultResolution resolution(ToolInvocation original,ActiveEffect effect,ToolResult result,long revision){
        trustedActor(ACTOR);
        return new ToolResultResolution(original,effect.effectId(),revision,result,new AuditPrincipal(ACTOR),
                "Verified exact original conditional publication receipt","campaign-recovery");
    }
    void completeApproval(PostgresDurableAgentInbox inbox, DurableAgentHost host, RunId run, UUID event, String actor) {
        trustedActor(actor);
        inbox.complete(run, event, DurableToolApprovalDecision.approve(actor,
                "Reviewed exact campaign, content digest and expected revision"), host.agents());
    }
    void inspectCancelled(DurableAgentHost host) {
        ProcessRun current = host.operator().getRun(new ProcessRunId(run().value())).orElseThrow();
        check(current.status() == ProcessRunStatus.CANCELLED && current.activeWork().isEmpty()
                && String.valueOf(current.completedAt()).equals(text(state, "cancelledAt"))
                && String.valueOf(current.termination()).equals(text(state, "cancelledTermination")),
                "Fresh JVM observes exact cancelled lifecycle and settled original Effect");
        check(host.agents().result(run()) instanceof DurableAgentResult.Cancelled, "Original public result stays Cancelled");
        check(observationCount("tool") == 1 && observationCount("tool:result") == 0, "No later low-level selection");
        facts.put("cancelledLifecycleUnchanged", true); facts.put("newResultSelectionCount", 0);
    }
    String trustedConfigurationDigest() throws Exception {
        return sha(JSON.writeValueAsBytes(List.of("campaign-trusted-v1", text(configuration, "scope"),
                text(configuration, "campaignId"), text(configuration, "businessKey"), text(configuration, "input"),
                text(configuration, "mode"), Boolean.TRUE.equals(configuration.get("manualRecovery")),
                number(configuration, "approvalSeconds"), POLICY,
                sha(Files.readAllBytes(Path.of(text(configuration, "inboxKeyFile")))))));
    }
    void trustedActor(String actor){if(!ACTOR.equals(actor))throw new SecurityException("Consumer denied untrusted actor");}
    RunId run(){check(artifactDigest.equals(text(state,"consumerJarSha256")),"The original consumer artifact is pinned");return RunId.of(text(state,"runId"));}
    Optional<ActiveEffect> optionalTool(DurableAgentHost host,RunId run){
        return host.operator().listActiveWork(ActiveWorkQuery.firstPage(new ProcessRunId(run.value()),100)).items().stream()
                .filter(ActiveEffect.class::isInstance).map(ActiveEffect.class::cast).filter(e->e.elementId().equals("tool")).findFirst();
    }
    ActiveEffect tool(DurableAgentHost host,RunId run){return optionalTool(host,run).orElseThrow(()->new AssertionError("Original active Tool effect missing"));}
    void saveEffect(ActiveEffect effect){state.put("effectId",effect.effectId());state.put("reviewRevision",effect.reviewRevision());}
    void recordResult(DurableAgentHost host,RunId run){
        var result=host.agents().result(run);facts.put("publicResultType",result.getClass().getSimpleName());
        facts.put("processStatus",host.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status().name());
        if(result instanceof DurableAgentResult.Completed complete){
            facts.put("agentTermination",complete.result().termination().name());
            facts.put("terminalReasonCode", complete.result().terminalFailure().map(f -> f.reasonCode()).orElse(""));
            facts.put("resultText",complete.result().text());
            facts.put("resultTextSha256",sha(complete.result().text().getBytes(StandardCharsets.UTF_8)));
        }
    }
    long observationCount(String operation){
        try(Connection c=database.getConnection();var q=c.prepareStatement("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation=?")){
            q.setString(1,scope);q.setString(2,text(state,"runId"));q.setString(3,operation);
            try(var rows=q.executeQuery()){rows.next();return rows.getLong(1);}
        }catch(SQLException e){throw new IllegalStateException(e);}
    }
    long publicationCount(){
        try(Connection c=database.getConnection();var q=c.prepareStatement("SELECT count(*) FROM campaign_publication WHERE scope=? AND campaign_id=?")){
            q.setString(1,scope);q.setString(2,text(configuration,"campaignId"));try(var rows=q.executeQuery()){rows.next();return rows.getLong(1);}
        }catch(SQLException e){throw new IllegalStateException(e);}
    }
    String reviewDigest(DurableToolApprovalRequest r,String ref){
        return sha(JSON.writeValueAsBytes(List.of(ref,r.approvalId(),r.runId().value(),r.turnId().value(),r.call().id().value(),
                r.call().toolName(),r.call().input().raw(),r.effectKind().name(),r.policy(),r.expiresAt().toString())));
    }
    void saveState()throws Exception{
        Files.createDirectories(statePath.getParent());Path temp=statePath.resolveSibling(statePath.getFileName()+".tmp");
        Files.write(temp,JSON.writeValueAsBytes(state));Files.move(temp,statePath,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }
    static final class ControlledModel implements AgentModel{
        final boolean allowed;final String input;final AtomicInteger calls=new AtomicInteger();
        ControlledModel(boolean allowed,String input){this.allowed=allowed;this.input=input;}
        public String id(){return "controlled-campaign-model-v1";}
        public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
        public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
            int attempt = calls.incrementAndGet();
            if(!allowed || attempt!=1)throw new AssertionError("Only the initial controlled model call is permitted");
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("campaign-proposal"),"",
                    List.of(new ToolCall(ToolCallId.of("publish-call"),"publishCampaign",input)))));
        }
    }
    static void await(BooleanSupplier condition,String description)throws Exception{
        long deadline=System.nanoTime()+Duration.ofSeconds(40).toNanos();
        while(System.nanoTime()<deadline){if(condition.getAsBoolean())return;Thread.sleep(20);}
        throw new AssertionError("Timed out: "+description);
    }
    @FunctionalInterface interface ThrowingAction { void run() throws Exception; }
    static Throwable expect(Class<? extends Throwable> type,ThrowingAction action,String description){
        try{action.run();}catch(Throwable failure){if(type.isInstance(failure))return failure;
            throw new AssertionError(description+"; wrong exception "+failure.getClass(),failure);}
        throw new AssertionError(description+"; no rejection");
    }
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static String messages(Throwable t){StringBuilder s=new StringBuilder();for(Throwable p=t;p!=null;p=p.getCause())s.append(p.getMessage()).append(" ");return s.toString();}
    static String requiredEnvironment(String name){String value=System.getenv(name);if(value==null||value.isBlank())throw new IllegalArgumentException("Required environment name: "+name);return value;}
    static String text(Map<String,Object> map,String key){Object value=map.get(key);if(!(value instanceof String s)||s.isBlank())throw new IllegalArgumentException("Required text field: "+key);return s;}
    static long number(Map<String,Object> map,String key){Object value=map.get(key);if(!(value instanceof Number n))throw new IllegalArgumentException("Required number field: "+key);return n.longValue();}
    @SuppressWarnings("unchecked") static Map<String,Object> object(Path path)throws Exception{return new LinkedHashMap<>(JSON.readValue(Files.readAllBytes(path),Map.class));}
    static String sha(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception e){throw new IllegalStateException(e);}}
}
