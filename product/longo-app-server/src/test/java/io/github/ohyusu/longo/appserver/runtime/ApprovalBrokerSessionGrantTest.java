package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolValues;
import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApprovalBrokerSessionGrantTest {
    @Test
    void capacityRaceAfterAcknowledgementRejectsOnlyTheLosingApproval() {
        ProjectApprovalGrantStore durable = new InMemoryProjectStore() {
            @Override
            public boolean grant(Grant grant) {
                if (list().size() >= MAX_GRANTS) {
                    throw new CapacityExceededException();
                }
                return super.grant(grant);
            }
        };
        for (int index = 0; index < 63; index++) {
            durable.grant(
                    new ProjectApprovalGrantStore.Grant("compileflow/project-grant/v2/" + durable.namespace()
                            + "/fixture/" + index, "grant_" + String.format("%032x", index),
                            ProjectApprovalGrantStore.Kind.EXACT_CALL, "fixture", "tester", Instant.now()));
        }
        SessionApprovalGrants grants = new SessionApprovalGrants(durable);
        ApprovalBroker first = new ApprovalBroker(true, grants, "race-first");
        ApprovalBroker second = new ApprovalBroker(true, grants, "race-second");
        first.attach(ignored -> {});
        second.attach(ignored -> {});
        var a = first.request(request("approval-race-a", "call-a", "run_command", "{\"argv\":[\"a\"]}"));
        var b = second.request(request("approval-race-b", "call-b", "run_command", "{\"argv\":[\"b\"]}"));
        var accepted = first.claim(
                new AppProtocol.ApprovalRespondParams("approval-race-a", AppProtocol.ApprovalOutcome.APPROVED,
                        AppProtocol.ApprovalScope.PROJECT, "tester", "approve"));
        var conflicted = second.claim(
                new AppProtocol.ApprovalRespondParams("approval-race-b", AppProtocol.ApprovalOutcome.APPROVED,
                        AppProtocol.ApprovalScope.PROJECT, "tester", "approve"));
        accepted.commit().run();
        conflicted.commit().run();
        accepted.release().run();
        conflicted.release().run();
        assertThat(durable.list()).hasSize(64);
        assertThat(a.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
        assertThat(b.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.REJECTED);
        assertThat(conflicted.decision().reason()).contains("capacity", "no grant");
        assertThat(conflicted.scope()).isEqualTo(AppProtocol.ApprovalScope.ONCE);
        assertThat(conflicted.selectedOffer()).isNull();
        ApprovalRequest request = conflicted.request();
        var receipt = new CodeApprovalReceipt("race-second", request.runId(), request.turnId(),
                request.call().id().value(), request.approvalId(), request.call().toolName(), "a".repeat(64),
                request.effectKind(), request.policy(), request.expiresAt(), CodeApprovalReceipt.Outcome.REJECTED,
                conflicted.decision().actor(), conflicted.decision().reason(), conflicted.decision().decidedAt(),
                CodeApprovalReceipt.Scope.valueOf(conflicted.scope().name()), false, "", "");
        assertThat(receipt.outcome()).isEqualTo(CodeApprovalReceipt.Outcome.REJECTED);
        var next = second.request(request("approval-race-c", "call-c", "run_command", "{\"argv\":[\"c\"]}"));
        var once = second.claim(
                new AppProtocol.ApprovalRespondParams("approval-race-c", AppProtocol.ApprovalOutcome.APPROVED,
                        AppProtocol.ApprovalScope.ONCE, "tester", "approve once"));
        once.commit().run();
        once.release().run();
        assertThat(next.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
    }

    @Test
    void reusableGrantIsBoundToTheApprovalAuthorityContract() {
        SessionApprovalGrants grants = new SessionApprovalGrants();
        ApprovalRequest workspaceV1 = request("approval-workspace-v1", "call-workspace-v1", "apply_patch",
                patch("Policy.java"), "compileflow.product.workspace-write/v1", "Test write", Duration.ofMinutes(1));
        ApprovalRequest workspaceV2 = request("approval-workspace-v2", "call-workspace-v2", "apply_patch",
                patch("Policy.java"), "compileflow.product.workspace-write/v2", "Test write", Duration.ofMinutes(1));

        assertThat(grants.offers("session-authority", workspaceV1).session().key())
            .isNotEqualTo(grants.offers("session-authority", workspaceV2).session().key());

        ApprovalRequest commandV1 = request("approval-command-v1", "call-command-v1", "run_command",
                "{\"argv\":[\"mvn\",\"test\"]}", "compileflow.product.command/v1/boundary-one", "Test command",
                Duration.ofMinutes(1));
        ApprovalRequest changedToolContract = request("approval-command-v2", "call-command-v2", "run_command",
                "{\"argv\":[\"mvn\",\"test\"]}", "compileflow.product.command/v1/boundary-one",
                "Changed command contract", Duration.ofMinutes(2));
        ApprovalRequest changedExecutionBoundary = request("approval-command-v3", "call-command-v3", "run_command",
                "{\"argv\":[\"mvn\",\"test\"]}", "compileflow.product.command/v1/boundary-two", "Test command",
                Duration.ofMinutes(1));

        String commandKey = grants.offers("session-authority", commandV1).session().key();
        assertThat(grants.offers("session-authority", changedToolContract).session().key()).isNotEqualTo(commandKey);
        assertThat(grants.offers("session-authority", changedExecutionBoundary).session().key()).isNotEqualTo(
                commandKey);
        assertThat(grants.offers("session-authority", commandV1).session().key()).isEqualTo(commandKey);
    }

    @Test
    void legacyProjectGrantSchemaIsNotSilentlyReused() {
        assertThatThrownBy(() -> new ProjectApprovalGrantStore.Grant("compileflow/project-grant/v1/" + "a".repeat(64)
                + "/tool/workspace-write", "grant_" + "b".repeat(32), ProjectApprovalGrantStore.Kind.TOOL,
                "Legacy broad grant", "legacy-user", Instant.EPOCH))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Runtime-issued project grant key");
    }

    @Test
    void olderWorkspaceWriteContractGrantCannotAuthorizeTheCurrentProduct() {
        InMemoryProjectStore durable = new InMemoryProjectStore();
        SessionApprovalGrants grants = new SessionApprovalGrants(durable);
        ApprovalRequest request = request("approval-contract", "call-contract", "apply_patch", patch("Contract.java"),
                "compileflow.product.workspace-write/v1", "Test write", Duration.ofMinutes(1));
        SessionApprovalGrants.Offer current = grants.offers("session-contract", request).project();
        String oldAuthority = sha256(
                "compileflow/workspace-write-approval-authority/v1\n" + request.policy() + "\n" + request
                    .effectKind()
                    .name());
        String oldKey = "compileflow/project-grant/v2/" + durable.namespace() + "/authority/" + oldAuthority
                + "/tool/workspace-write";
        durable.grant(
                new ProjectApprovalGrantStore.Grant(oldKey, "grant_" + "c".repeat(32),
                        ProjectApprovalGrantStore.Kind.TOOL, "Old write grant", "old-user", Instant.EPOCH));

        assertThat(current.key()).isNotEqualTo(oldKey);
        assertThat(grants.active("session-contract", new SessionApprovalGrants.Offers(null, current))).isEmpty();
    }

    @Test
    void runtimeOwnsOneFileChangeGrantAcrossBothStructuredWriteTools() {
        SessionApprovalGrants grants = new SessionApprovalGrants();
        List<ApprovalBroker.Notice> notices = new ArrayList<>();
        ApprovalBroker first = new ApprovalBroker(true, grants, "session-one");
        first.attach(notices::add);

        var pending = first.request(request("approval-one", "call-one", "apply_patch", patch("A.java")));
        assertThat(pending.toCompletableFuture()).isNotCompleted();
        ApprovalBroker.Notice offered = notices.get(0);
        assertThat(offered.autoApproved()).isFalse();
        assertThat(offered.sessionOffer()).isNotNull();
        assertThat(offered.sessionOffer().kind()).isEqualTo("TOOL");
        assertThat(offered.sessionOffer().label()).isEqualTo("All file changes in this Runtime Session");

        ApprovalBroker.Decision decision = first.claim(
                new AppProtocol.ApprovalRespondParams("approval-one", AppProtocol.ApprovalOutcome.APPROVED,
                        AppProtocol.ApprovalScope.SESSION, "test-user",
                        "Allow workspace patches for this Runtime Session"));
        assertThat(pending.toCompletableFuture()).isNotCompleted();
        decision.release().run();
        assertThat(pending.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
        first.close();

        notices.clear();
        ApprovalBroker nextTask = new ApprovalBroker(true, grants, "session-one");
        nextTask.attach(notices::add);
        var automatic = nextTask.request(
                request("approval-two", "call-two", "write_file",
                        "{\"path\":\"src/B.java\",\"expectedSha256\":\"absent\",\"content\":\"x\"}"));
        assertThat(automatic.toCompletableFuture()).isNotCompleted();
        notices.get(0).release().run();
        ApprovalDecision auto = automatic.toCompletableFuture().join();

        assertThat(auto.outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
        assertThat(auto.actor()).isEqualTo("compileflow-session-grant");
        assertThat(notices)
            .singleElement()
            .satisfies(notice -> {
                assertThat(notice.autoApproved()).isTrue();
                assertThat(notice.sessionOffer().scopeId()).isEqualTo(offered.sessionOffer().scopeId());
            });
        assertThat(grants.list("session-one"))
            .singleElement()
            .satisfies(grant -> {
                assertThat(grant.scopeId()).isEqualTo(offered.sessionOffer().scopeId());
                assertThat(grant.kind()).isEqualTo("TOOL");
                assertThat(grant.actor()).isEqualTo("test-user");
            });

        notices.clear();
        ApprovalBroker disconnectedAuto = new ApprovalBroker(true, grants, "session-one");
        disconnectedAuto.attach(notices::add);
        var unreleased = disconnectedAuto.request(
                request("approval-unreleased", "call-unreleased", "apply_patch", patch("Unreleased.java")));
        assertThat(unreleased.toCompletableFuture()).isNotCompleted();
        disconnectedAuto.close();
        assertThat(unreleased.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.REJECTED);
        notices.get(0).release().run();
        assertThat(unreleased.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.REJECTED);

        assertThat(grants.revoke("session-one", offered.sessionOffer().scopeId())).isTrue();
        assertThat(grants.list("session-one")).isEmpty();

        ApprovalBroker afterRevocation = new ApprovalBroker(true, grants, "session-one");
        afterRevocation.attach(ignored -> {});
        assertThat(afterRevocation
            .request(request("approval-four", "call-four", "apply_patch", patch("D.java")))
            .toCompletableFuture())
            .isNotCompleted();

        ApprovalBroker otherSession = new ApprovalBroker(true, grants, "session-two");
        otherSession.attach(ignored -> {});
        assertThat(otherSession
            .request(request("approval-three", "call-three", "apply_patch", patch("C.java")))
            .toCompletableFuture())
            .isNotCompleted();
    }

    @Test
    void unsafeReasonsAreRejectedBeforeClaimingThePendingApproval() {
        ApprovalBroker broker = new ApprovalBroker(true, new SessionApprovalGrants(), "session-reason");
        broker.attach(ignored -> {});
        var pending = broker.request(request("approval-reason", "call-reason", "run_command", "{}"));
        try {
            for (String reason : List.of("unsafe" + (char) 0 + "reason", "unsafe" + (char) 0x85 + "reason",
                    "unsafe" + (char) 0x202E + "reason", "unsafe" + (char) 0xD800 + "reason",
                    "unsafe" + (char) 0xDC00 + "reason", "unsafe" + (char) 0x2028 + "reason",
                    "unsafe" + (char) 0x2029 + "reason", "line\r\nbreak", "", "r".repeat(1_025))) {
                assertThatThrownBy(() -> broker.claim(new AppProtocol.ApprovalRespondParams("approval-reason",
                        AppProtocol.ApprovalOutcome.DENIED, AppProtocol.ApprovalScope.ONCE, "local-user", reason)))
                    .isInstanceOf(IllegalArgumentException.class);
                assertThat(broker.isPending("approval-reason")).isTrue();
                assertThat(pending.toCompletableFuture()).isNotCompleted();
            }
            String reason = "Use the read-only command.\n\tKeep the workspace unchanged.";
            AppProtocol.ApprovalRespondParams response = new AppProtocol.ApprovalRespondParams("approval-reason",
                    AppProtocol.ApprovalOutcome.DENIED, AppProtocol.ApprovalScope.ONCE, "local-user", " " + reason + " ");
            assertThat(response.reason()).isEqualTo(reason);
            var accepted = broker.claim(response);
            accepted.commit().run();
            accepted.release().run();
            assertThat(pending.toCompletableFuture().join().reason()).isEqualTo(reason);
            assertThatThrownBy(() -> AppProtocolValues.requireApprovalReason(" " + reason))
                .isInstanceOf(IllegalArgumentException.class);
        } finally {
            broker.close();
        }
    }

    @Test
    void nonPatchGrantMatchesOnlyTheExactCommandArguments() {
        assertThatThrownBy(() -> new AppProtocol.ApprovalRespondParams("approval-unsafe-actor",
                AppProtocol.ApprovalOutcome.APPROVED, AppProtocol.ApprovalScope.SESSION, "unsafe\u2028actor",
                "Invalid audit actor"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("display-safe");

        SessionApprovalGrants grants = new SessionApprovalGrants();
        ApprovalBroker first = new ApprovalBroker(true, grants, "session-command");
        first.attach(ignored -> {});
        String arguments = "{\"argv\":[\"mvn\",\"test\"]}";
        var pending = first.request(request("approval-command-one", "call-command-one", "run_command", arguments));
        first
            .claim(
                    new AppProtocol.ApprovalRespondParams("approval-command-one", AppProtocol.ApprovalOutcome.APPROVED,
                            AppProtocol.ApprovalScope.SESSION, "test-user", "Allow this exact verification command"))
            .release()
            .run();
        assertThat(pending.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);

        ApprovalBroker nextTask = new ApprovalBroker(true, grants, "session-command");
        nextTask.attach(notice -> notice.release().run());
        assertThat(nextTask
            .request(request("approval-command-two", "call-command-two", "run_command", arguments))
            .toCompletableFuture()
            .join()
            .outcome())
            .isEqualTo(ApprovalDecision.Outcome.APPROVED);
        assertThat(nextTask
            .request(
                    request("approval-command-three", "call-command-three", "run_command",
                            "{\"argv\":[\"mvn\",\"deploy\"]}"))
            .toCompletableFuture())
            .isNotCompleted();
    }

    @Test
    void exactCallGrantPreservesEveryAdmittedArgumentCodeUnit() {
        String approvedArguments = "{\"argv\":[\"?\"]}";
        String differentArguments = "{\"argv\":[\"" + (char) 0xD800 + "\"]}";
        ApprovalRequest approved = request(
                "approval-exact-first", "call-exact-first", "run_command", approvedArguments);
        ApprovalRequest different = request(
                "approval-exact-different", "call-exact-different", "run_command", differentArguments);
        OfflineJsonSchemaValidator validator = new OfflineJsonSchemaValidator();
        assertThat(approvedArguments).isNotEqualTo(differentArguments);
        assertThat(validator.validateToolArguments(approved.tool(), approved.call().input()).valid()).isTrue();
        assertThat(validator.validateToolArguments(different.tool(), different.call().input()).valid()).isTrue();

        SessionApprovalGrants grants = new SessionApprovalGrants();
        ApprovalBroker first = new ApprovalBroker(true, grants, "session-exact");
        first.attach(ignored -> {});
        var initiallyPending = first.request(approved);
        first.claim(new AppProtocol.ApprovalRespondParams("approval-exact-first", AppProtocol.ApprovalOutcome.APPROVED,
                AppProtocol.ApprovalScope.SESSION, "test-user", "Allow exactly these arguments")).release().run();
        assertThat(initiallyPending.toCompletableFuture().join().outcome())
            .isEqualTo(ApprovalDecision.Outcome.APPROVED);

        List<ApprovalBroker.Notice> notices = new ArrayList<>();
        ApprovalBroker next = new ApprovalBroker(true, grants, "session-exact");
        next.attach(notice -> {
            notices.add(notice);
            notice.release().run();
        });
        var repeated = next.request(request(
                "approval-exact-repeat", "call-exact-repeat", "run_command", approvedArguments));
        assertThat(repeated.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
        assertThat(notices.get(notices.size() - 1).autoApproved()).isTrue();

        var requiresApproval = next.request(different);
        assertThat(requiresApproval.toCompletableFuture()).isNotCompleted();
        assertThat(notices.get(notices.size() - 1).autoApproved()).isFalse();
    }

    @Test
    void retainedLossyExactCallGrantCannotAuthorizeDifferentArguments() {
        String oldArguments = "{\"argv\":[\"" + (char) 0xD800 + "\"]}";
        ApprovalRequest old = request("approval-old-exact", "call-old-exact", "run_command", oldArguments);
        assertThat(new OfflineJsonSchemaValidator().validateToolArguments(old.tool(), old.call().input()).valid())
            .isTrue();
        InMemoryProjectStore durable = new InMemoryProjectStore();
        String oldAuthority = sha256("compileflow/exact-call-approval-authority/v1\n" + old.policy() + "\n"
                + AgentDefinitionDigests.tool(old.tool(), old.effectKind(), old.timeout()));
        String oldKey = "compileflow/project-grant/v2/" + durable.namespace() + "/authority/" + oldAuthority
                + "/exact/run_command/" + sha256("Json\n" + oldArguments);
        durable.grant(new ProjectApprovalGrantStore.Grant(oldKey, "grant_" + sha256(oldKey).substring(0, 32),
                ProjectApprovalGrantStore.Kind.EXACT_CALL, "Retained exact call", "test-user", Instant.EPOCH));

        SessionApprovalGrants restarted = new SessionApprovalGrants(durable);
        ApprovalBroker broker = new ApprovalBroker(true, restarted, "session-after-restart");
        List<ApprovalBroker.Notice> notices = new ArrayList<>();
        broker.attach(notice -> {
            notices.add(notice);
            notice.release().run();
        });
        var current = broker.request(request(
                "approval-new-exact", "call-new-exact", "run_command", "{\"argv\":[\"?\"]}"));
        assertThat(current.toCompletableFuture()).isNotCompleted();
        assertThat(notices.get(notices.size() - 1).autoApproved()).isFalse();
        assertThat(durable.list()).hasSize(1);
    }

    @Test
    void projectGrantIsDurableBeforeReleaseAndSurvivesRuntimeRestart() {
        InMemoryProjectStore durable = new InMemoryProjectStore();
        SessionApprovalGrants firstRuntime = new SessionApprovalGrants(durable);
        List<ApprovalBroker.Notice> notices = new ArrayList<>();
        ApprovalBroker first = new ApprovalBroker(true, firstRuntime, "session-project-one");
        first.attach(notices::add);

        var pending =
                first.request(
                        request("approval-project-one", "call-project-one", "apply_patch", patch("ProjectA.java")));
        ApprovalBroker.Notice offered = notices.get(0);
        assertThat(offered.projectOffer()).isNotNull();
        assertThat(offered.projectOffer().lifetime()).isEqualTo(SessionApprovalGrants.Lifetime.PROJECT);

        ApprovalBroker.Decision decision = first.claim(
                new AppProtocol.ApprovalRespondParams("approval-project-one", AppProtocol.ApprovalOutcome.APPROVED,
                        AppProtocol.ApprovalScope.PROJECT, "project-owner",
                        "Always allow workspace patches in this project"));
        assertThat(pending.toCompletableFuture()).isNotCompleted();
        assertThat(durable.list()).isEmpty();
        decision.commit().run();
        assertThat(durable.list())
            .singleElement()
            .satisfies(grant -> {
                assertThat(grant.scopeId()).isEqualTo(offered.projectOffer().scopeId());
                assertThat(grant.kind()).isEqualTo(ProjectApprovalGrantStore.Kind.TOOL);
            });
        decision.release().run();
        assertThat(pending.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
        firstRuntime.close();

        SessionApprovalGrants restartedRuntime = new SessionApprovalGrants(durable);
        notices.clear();
        ApprovalBroker afterRestart = new ApprovalBroker(true, restartedRuntime, "session-project-two");
        afterRestart.attach(notice -> {
            notices.add(notice);
            notice.release().run();
        });
        ApprovalDecision automatic = afterRestart
            .request(request("approval-project-two", "call-project-two", "apply_patch", patch("ProjectB.java")))
            .toCompletableFuture()
            .join();

        assertThat(automatic.actor()).isEqualTo("compileflow-project-grant");
        assertThat(notices)
            .singleElement()
            .satisfies(notice -> {
                assertThat(notice.autoApproved()).isTrue();
                assertThat(notice.autoApprovedLifetime()).isEqualTo(SessionApprovalGrants.Lifetime.PROJECT);
            });
        assertThat(restartedRuntime.list("session-project-two"))
            .singleElement()
            .satisfies(grant -> assertThat(grant.lifetime()).isEqualTo(SessionApprovalGrants.Lifetime.PROJECT));
        assertThat(restartedRuntime.revoke("session-project-two", offered.projectOffer().scopeId())).isTrue();
        assertThat(durable.list()).isEmpty();
    }

    @Test
    void failedProjectPersistenceAfterAcknowledgementDoesNotReleaseToolExecution() {
        ProjectApprovalGrantStore failing = new InMemoryProjectStore() {
            @Override
            public boolean grant(Grant grant) {
                throw new IllegalStateException("durable write failed");
            }
        };
        SessionApprovalGrants grants = new SessionApprovalGrants(failing);
        ApprovalBroker broker = new ApprovalBroker(true, grants, "session-project-failure");
        broker.attach(ignored -> {});
        var pending = broker.request(
                request("approval-project-failure", "call-project-failure", "apply_patch", patch("Failure.java")));
        AppProtocol.ApprovalRespondParams response = new AppProtocol.ApprovalRespondParams("approval-project-failure",
                AppProtocol.ApprovalOutcome.APPROVED, AppProtocol.ApprovalScope.PROJECT, "project-owner",
                "Persist project authorization");

        ApprovalBroker.Decision decision = broker.claim(response);
        assertThatThrownBy(() -> decision.commit().run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("durable write failed");
        assertThat(broker.isPending("approval-project-failure")).isFalse();
        assertThat(pending.toCompletableFuture()).isNotCompleted();
        broker.close();
        assertThat(pending.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.REJECTED);
    }

    @Test
    void disconnectBeforeAcknowledgementNeverInstallsAProjectGrant() {
        InMemoryProjectStore durable = new InMemoryProjectStore();
        SessionApprovalGrants grants = new SessionApprovalGrants(durable);
        ApprovalBroker broker = new ApprovalBroker(true, grants, "session-project-disconnect");
        broker.attach(ignored -> {});
        var pending = broker.request(
                request("approval-project-disconnect", "call-project-disconnect", "apply_patch",
                        patch("Disconnect.java")));
        ApprovalBroker.Decision decision = broker.claim(
                new AppProtocol.ApprovalRespondParams("approval-project-disconnect",
                        AppProtocol.ApprovalOutcome.APPROVED, AppProtocol.ApprovalScope.PROJECT, "project-owner",
                        "Persist only after acknowledged delivery"));
        assertThat(durable.list()).isEmpty();

        broker.close();

        assertThat(durable.list()).isEmpty();
        assertThat(pending.toCompletableFuture().join().outcome()).isEqualTo(ApprovalDecision.Outcome.REJECTED);
        assertThatThrownBy(decision.commit()::run).isInstanceOf(IllegalStateException.class);
    }

    private static ApprovalRequest request(String approvalId, String callId, String toolName, String arguments) {
        return request(approvalId, callId, toolName, arguments, "human-exact-call", "Test write", Duration.ofMinutes(1));
    }

    private static ApprovalRequest request(String approvalId, String callId, String toolName, String arguments,
            String policy, String description, Duration timeout) {
        Tool tool = Tool
            .builder(toolName)
            .description(description)
            .inputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.WRITE)
            .timeout(timeout)
            .synchronous((invocation, context) -> ToolResult.success("ok"))
            .build();
        return new ApprovalRequest(approvalId, RunId.of("run-session-grant"), TurnId.of("turn-session-grant"),
                new ToolCall(ToolCallId.of(callId), toolName, arguments), tool.spec(), tool.effectKind(), tool.timeout(),
                policy, Instant.now().plusSeconds(60));
    }

    private static String patch(String path) {
        return "{\"files\":[{\"path\":\"src/" + path + "\",\"expectedSha256\":\"absent\",\"content\":\"x\"}]}";
    }

    private static String sha256(String value) {
        try {
            return HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static class InMemoryProjectStore implements ProjectApprovalGrantStore {
        private static final String NAMESPACE = "a".repeat(64);
        private final Map<String, Grant> grants = new LinkedHashMap<>();

        @Override
        public String namespace() {
            return NAMESPACE;
        }

        @Override
        public boolean contains(String key) {
            return grants.containsKey(key);
        }

        @Override
        public List<Grant> list() {
            return List.copyOf(grants.values());
        }

        @Override
        public boolean grant(Grant grant) {
            return grants.putIfAbsent(grant.key(), grant) == null;
        }

        @Override
        public boolean revoke(String scopeId) {
            String key = grants
                .entrySet()
                .stream()
                .filter(entry -> entry.getValue().scopeId().equals(scopeId))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
            return key != null && grants.remove(key) != null;
        }
    }
}
