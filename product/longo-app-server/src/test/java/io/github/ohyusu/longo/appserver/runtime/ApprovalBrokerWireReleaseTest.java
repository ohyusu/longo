package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ApprovalBrokerWireReleaseTest {
    @Test
    void closedBrokerCannotInstallSessionAuthorityFromALateWireCallback() throws Exception {
        SessionApprovalGrants grants = new SessionApprovalGrants();
        ApprovalBroker broker = new ApprovalBroker(true, grants, "session-wire");
        broker.attach(ignored -> {});
        var pending = broker.request(request("late")).toCompletableFuture();
        var decision = broker.claim(response("late"));
        CountDownLatch enteredFlush = new CountDownLatch(1);
        CountDownLatch releaseFlush = new CountDownLatch(1);
        CountDownLatch callbackFinished = new CountDownLatch(1);
        AtomicReference<IOException> transportFailure = new AtomicReference<>();
        OutputStream paused = new OutputStream() {
            @Override
            public void write(int value) {}

            @Override
            public void flush() throws IOException {
                enteredFlush.countDown();
                try {
                    if (!releaseFlush.await(3, TimeUnit.SECONDS)) {
                        throw new IOException("Test did not release the pending flush");
                    }
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IOException(failure);
                }
            }
        };
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(paused, transportFailure::set);
        try {
            writer.send(receipt(), () -> {
                try {
                    decision.release().run();
                } finally {
                    callbackFinished.countDown();
                }
            });
            assertThat(enteredFlush.await(3, TimeUnit.SECONDS)).isTrue();
            // AppServerRuntime performs this on EOF before draining its Writer.
            broker.close();
            assertThat(pending.join().outcome()).isEqualTo(ApprovalDecision.Outcome.REJECTED);
            releaseFlush.countDown();
            assertThat(callbackFinished.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(transportFailure.get()).isNull();
            assertThat(grants.list("session-wire")).isEmpty();
        } finally {
            releaseFlush.countDown();
            writer.close();
            broker.close();
            grants.close();
        }
    }

    @Test
    void failedSessionGrantReleaseRemainsOwnedUntilTransportCleanup() throws Exception {
        SessionApprovalGrants grants = new SessionApprovalGrants();
        String session = "session-capacity";
        for (int index = 0; index < SessionApprovalGrants.MAX_SESSION_GRANTS - 1; index++) {
            var offer = grants.offers(session, request("retained-" + index)).session();
            grants.grant(session, offer, "previous-user", Instant.EPOCH);
        }
        ApprovalBroker first = new ApprovalBroker(true, grants, session);
        ApprovalBroker losing = new ApprovalBroker(true, grants, session);
        first.attach(ignored -> {});
        losing.attach(ignored -> {});
        var accepted = first.request(request("accepted")).toCompletableFuture();
        var pending = losing.request(request("capacity-conflict")).toCompletableFuture();
        var acceptedDecision = first.claim(response("accepted"));
        var losingDecision = losing.claim(response("capacity-conflict"));
        acceptedDecision.release().run();
        assertThat(accepted.join().outcome()).isEqualTo(ApprovalDecision.Outcome.APPROVED);
        CountDownLatch disconnected = new CountDownLatch(1);
        AtomicReference<IOException> transportFailure = new AtomicReference<>();
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure -> {
            transportFailure.set(failure);
            // This is the existing Runtime disconnect owner after a callback fails.
            losing.close();
            disconnected.countDown();
        });
        try {
            writer.send(receipt(), losingDecision.release());
            assertThat(disconnected.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(transportFailure.get()).hasMessageContaining("post-write")
                .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(grants.list(session)).hasSize(SessionApprovalGrants.MAX_SESSION_GRANTS);
            assertThat(pending.getNow(null)).isNotNull()
                .extracting(ApprovalDecision::outcome).isEqualTo(ApprovalDecision.Outcome.REJECTED);
        } finally {
            writer.close();
            first.close();
            losing.close();
            grants.close();
        }
    }

    private static byte[] receipt() {
        return ProtocolJson.result("approval-receipt", new AppProtocol.Acknowledgement(true, "Decision delivered"));
    }

    private static AppProtocol.ApprovalRespondParams response(String id) {
        return new AppProtocol.ApprovalRespondParams(id, AppProtocol.ApprovalOutcome.APPROVED,
                AppProtocol.ApprovalScope.SESSION, "test-user", "Allow exactly this command");
    }

    private static ApprovalRequest request(String id) {
        Tool tool = Tool.builder("run_command")
            .description("One exact command")
            .inputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.WRITE)
            .timeout(Duration.ofMinutes(1))
            .synchronous((invocation, context) -> ToolResult.success("ok"))
            .build();
        return new ApprovalRequest(id, RunId.of("run-wire"), TurnId.of("turn-wire"),
                new ToolCall(ToolCallId.of("call-" + id), "run_command", "{\"command\":\"" + id + "\"}"),
                tool.spec(), tool.effectKind(), tool.timeout(), "human-exact-call", Instant.MAX);
    }
}
