package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.core.ExecutionIdGenerator;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AgentLoopRunHandleTest {
    @Test
    void resourceControlsRemainAcceptedWithAndWithoutDisplayPreview() {
        List<MessageContent> content = List.of(MessageContent.text("before"),
                MessageContent.resource(ResourceDescriptor.embedded("image/png", new byte[] {1})),
                MessageContent.text("after"));
        for (Map<String, String> metadata :
                List.of(Map.<String, String>of(), Map.of("compileflow.runtime.control.display-preview", "attachment"))) {
            AgentMessage message =
                    AgentMessage
                .builder(MessageId.of("control"), MessageRole.USER)
                .content(content)
                .metadata(metadata)
                .build();
            AgentLoopRunHandle handle = handle();
            assertThat(handle.steer(message).toCompletableFuture().join().accepted()).isTrue();
            assertThat(handle.drainSteering()).containsExactly(message);
            assertThat(AgentLoopRunHandle.controlAttributes(message).get("preview"))
                .isEqualTo(metadata.isEmpty() ? "before[resource]after" : "attachment");
            assertThat(handle.followUp(message).toCompletableFuture().join().accepted()).isTrue();
            assertThat(handle.drainCompletionInputs().messages()).containsExactly(message);
        }
    }

    @Test
    void previewKeepsEmptyTextAndBoundsUnicodeWithoutChangingAcceptedContent() {
        assertThat(AgentLoopRunHandle.controlAttributes(AgentMessage.user(MessageId.of("empty"), "")))
            .containsEntry("preview", "")
            .containsEntry("truncated", "false");
        AgentMessage exact = AgentMessage.user(MessageId.of("long"), "🙂".repeat(2_000));
        Map<String, String> attributes = AgentLoopRunHandle.controlAttributes(exact);
        assertThat(attributes).containsEntry("preview", "🙂".repeat(1_024)).containsEntry("truncated", "true");
        AgentLoopRunHandle handle = handle();
        assertThat(handle.steer(exact).toCompletableFuture().join().accepted()).isTrue();
        assertThat(handle.drainSteering()).containsExactly(exact);
    }

    @Test
    void pendingCapacityIsSharedAcrossPlacementsAndRefusalDoesNotEvictAcceptedInputs() {
        AgentLoopRunHandle handle = handle();
        var steering = new java.util.ArrayList<AgentMessage>();
        var followUps = new java.util.ArrayList<AgentMessage>();
        for (int index = 0; index < 512; index++) {
            AgentMessage steer = AgentMessage.user(MessageId.of("steer-" + index), "s");
            AgentMessage follow = AgentMessage.user(MessageId.of("follow-" + index), "f");
            steering.add(steer);
            followUps.add(follow);
            assertThat(handle.steer(steer).toCompletableFuture().join().accepted()).isTrue();
            assertThat(handle.followUp(follow).toCompletableFuture().join().accepted()).isTrue();
        }
        AgentMessage excess = AgentMessage.user(MessageId.of("excess"), "must not be retained");
        assertThat(handle.steer(excess).toCompletableFuture().join().accepted()).isFalse();
        assertThat(handle.followUp(excess).toCompletableFuture().join().accepted()).isFalse();
        assertThat(handle.drainSteering()).containsExactlyElementsOf(steering);
        assertThat(handle.followUp(excess).toCompletableFuture().join().accepted()).isTrue();
        followUps.add(excess);
        assertThat(handle.drainCompletionInputs().messages()).containsExactlyElementsOf(followUps);
        assertThat(handle.cancel("stop").toCompletableFuture().join().accepted()).isTrue();
    }

    @Test
    void embeddedResourcesConsumeTheSharedPendingSizeAndClaimReleasesOnlyItsPlacement() {
        AgentMessage attachment = AgentMessage.builder(MessageId.of("attachment"), MessageRole.USER)
                .content(List.of(MessageContent.resource(
                        ResourceDescriptor.embedded("image/png", new byte[8 * 1024 * 1024]))))
                .build();
        AgentMessage follow = AgentMessage.user(MessageId.of("small-follow-up"), "retained");
        AgentLoopRunHandle handle = handle();
        assertThat(handle.steer(attachment).toCompletableFuture().join().accepted()).isTrue();
        assertThat(handle.followUp(follow).toCompletableFuture().join().accepted()).isTrue();
        assertThat(handle.followUp(attachment).toCompletableFuture().join().accepted()).isFalse();
        assertThat(handle.drainSteering()).containsExactly(attachment);
        assertThat(handle.followUp(attachment).toCompletableFuture().join().accepted()).isTrue();
        assertThat(handle.drainCompletionInputs().messages()).containsExactly(follow, attachment);
    }

    @Test
    void metadataCountsTowardPendingSizeEvenWhenTheVisibleTextIsEmpty() {
        var metadata = new java.util.LinkedHashMap<String, String>();
        for (int index = 0; index < 8; index++) metadata.put("k" + index, "m".repeat(8_180));
        AgentLoopRunHandle handle = handle();
        var accepted = new java.util.ArrayList<AgentMessage>();
        for (int index = 0; index < 256; index++) {
            AgentMessage message = AgentMessage.builder(MessageId.of("metadata-" + index), MessageRole.USER)
                    .text("").metadata(metadata).build();
            assertThat(handle.steer(message).toCompletableFuture().join().accepted()).isTrue();
            accepted.add(message);
        }
        AgentMessage excess = AgentMessage.builder(MessageId.of("metadata-excess"), MessageRole.USER)
                .text("").metadata(metadata).build();
        assertThat(handle.steer(excess).toCompletableFuture().join().accepted()).isFalse();
        assertThat(handle.drainSteering()).containsExactlyElementsOf(accepted);
        assertThat(handle.steer(excess).toCompletableFuture().join().accepted()).isTrue();
    }

    @Test
    void terminalSettlementReleasesBothPendingPayloadsAndTheirCapacity() {
        RunControlInbox inbox = RunControlInbox.inMemory();
        AgentMessage attachment = AgentMessage.builder(MessageId.of("settlement-attachment"), MessageRole.USER)
                .content(List.of(MessageContent.resource(
                        ResourceDescriptor.embedded("image/png", new byte[8 * 1024 * 1024]))))
                .build();
        inbox.offer(RunControlInbox.Placement.STEERING, attachment);
        inbox.offer(RunControlInbox.Placement.FOLLOW_UP,
                AgentMessage.user(MessageId.of("settlement-follow-up"), "pending"));
        inbox.settleRun(io.github.ohyusu.longo.api.runtime.RunTermination.CANCELLED);
        // Re-admit before any claim can release capacity on settlement's behalf.
        inbox.offer(RunControlInbox.Placement.FOLLOW_UP, attachment);
        assertThat(inbox.claim(RunControlInbox.Placement.STEERING)).isEmpty();
        assertThat(inbox.claim(RunControlInbox.Placement.FOLLOW_UP)).containsExactly(attachment);
    }

    private static AgentLoopRunHandle handle() {
        RunId run = RunId.of("run-controls");
        ReplayEventPublisher<AgentEvent> publisher = new ReplayEventPublisher<>(Runnable::run);
        RunEventEmitter events =
                new RunEventEmitter(run, Clock.systemUTC(), ExecutionIdGenerator.uuid(), publisher, 100, 1_024);
        return new AgentLoopRunHandle(run, publisher, events, RunControlInbox.inMemory());
    }
}
