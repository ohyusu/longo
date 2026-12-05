package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertAll;

class ApprovalBrokerDeadlineTest {
    @Test
    void expiredSessionApprovalCannotInstallAuthorityForLaterCalls() {
        assertExpiredCannotGrant(AppProtocol.ApprovalScope.SESSION);
    }

    @Test
    void expiredProjectApprovalCannotPersistAuthorityForLaterCalls() {
        assertExpiredCannotGrant(AppProtocol.ApprovalScope.PROJECT);
    }

    @Test
    void currentApprovalPreservesTheExistingGrantDeliveryOrder() {
        for (AppProtocol.ApprovalScope scope : List.of(AppProtocol.ApprovalScope.SESSION,
                AppProtocol.ApprovalScope.PROJECT)) {
            MemoryProjectStore project = new MemoryProjectStore();
            SessionApprovalGrants grants = new SessionApprovalGrants(project);
            ApprovalBroker broker = new ApprovalBroker(true, grants, "session-current");
            broker.attach(ignored -> {});
            try {
                var pending = broker.request(request("approval-current", Instant.MAX)).toCompletableFuture();
                var decision = broker.claim(response("approval-current", scope));
                assertThat(pending).isNotCompleted();
                assertThat(grants.list("session-current")).isEmpty();

                decision.commit().run();

                assertThat(pending).isNotCompleted();
                assertThat(grants.list("session-current"))
                    .hasSize(scope == AppProtocol.ApprovalScope.PROJECT ? 1 : 0);
                decision.release().run();
                assertThat(pending.join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
                assertThat(grants.list("session-current")).hasSize(1);
            } finally {
                broker.close();
                grants.close();
            }
        }
    }

    private static void assertExpiredCannotGrant(AppProtocol.ApprovalScope scope) {
        MemoryProjectStore project = new MemoryProjectStore();
        SessionApprovalGrants grants = new SessionApprovalGrants(project);
        ApprovalBroker broker = new ApprovalBroker(true, grants, "session-expired");
        broker.attach(ignored -> {});
        try {
            var pending = broker.request(request("approval-expired", Instant.EPOCH)).toCompletableFuture();
            Throwable failure = catchThrowable(() -> {
                var decision = broker.claim(response("approval-expired", scope));
                // These are the exact callbacks invoked after the wire acknowledgement.
                decision.commit().run();
                decision.release().run();
            });

            assertAll(
                    () -> assertThat(failure).isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("expired"),
                    () -> assertThat(grants.list("session-expired")).isEmpty(),
                    () -> assertThat(project.list()).isEmpty(),
                    () -> assertThat(pending.getNow(null)).isNotNull()
                        .extracting(ApprovalDecision::outcome).isEqualTo(ApprovalDecision.Outcome.EXPIRED));
        } finally {
            broker.close();
            grants.close();
        }
    }

    private static AppProtocol.ApprovalRespondParams response(String id, AppProtocol.ApprovalScope scope) {
        return new AppProtocol.ApprovalRespondParams(id, AppProtocol.ApprovalOutcome.APPROVED, scope,
                "test-user", "Allow the offered reusable scope");
    }

    private static ApprovalRequest request(String id, Instant expiresAt) {
        Tool tool = Tool.builder("apply_patch")
            .description("Confined workspace patch")
            .inputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.WRITE)
            .timeout(Duration.ofMinutes(1))
            .synchronous((invocation, context) -> ToolResult.success("ok"))
            .build();
        return new ApprovalRequest(id, RunId.of("run-deadline"), TurnId.of("turn-deadline"),
                new ToolCall(ToolCallId.of("call-deadline"), "apply_patch", "{\"files\":[]}"),
                tool.spec(), tool.effectKind(), tool.timeout(), "human-exact-call", expiresAt);
    }

    private static final class MemoryProjectStore implements ProjectApprovalGrantStore {
        private final Map<String, Grant> grants = new LinkedHashMap<>();

        @Override
        public String namespace() {
            return "a".repeat(64);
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
            return grants.values().removeIf(grant -> grant.scopeId().equals(scopeId));
        }
    }
}
