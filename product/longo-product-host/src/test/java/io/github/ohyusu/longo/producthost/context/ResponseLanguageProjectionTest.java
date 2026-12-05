package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ResponseLanguageProjectionTest {
    @Test
    void keepsChineseAcrossAnEnglishAutomaticRecoveryControl() {
        AgentMessage request = genuine("request", "帮我新增实现一个军旗游戏");
        AgentMessage recovery = recovery("Continue this interrupted coding task safely.");

        List<AgentMessage> projected = project(List.of(request, recovery));

        assertThat(projected.get(1).requireTextOnly())
            .startsWith("<response-language>")
            .contains("Use Simplified Chinese")
            .endsWith("Continue this interrupted coding task safely.");
        assertThat(projected.get(0)).isSameAs(request);
        assertThat(recovery.requireTextOnly()).doesNotContain("response-language");
    }

    @Test
    void keepsChineseAcrossCompactedAndCurrentRecoveryControls() {
        AgentMessage request = genuine("request", "帮我新增实现一个军旗游戏");
        AgentMessage oldRecovery = recovery("Continue this interrupted coding task safely.");
        AgentMessage activity = AgentMessage.assistant(MessageId.of("activity"), "Checked files", List.of());
        AgentMessage currentRecovery = AgentMessage
            .builder(MessageId.of("recovery-current"), MessageRole.USER)
            .text("Resume from the verified checkpoint.")
            .metadata(Map.of(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA, "true"))
            .build();
        List<AgentMessage> canonical = List.of(request, oldRecovery, activity, currentRecovery);
        HarnessStepContext context = context(canonical);

        List<AgentMessage> recovered =
                new RecoveryControlProjection().project(canonical, context).toCompletableFuture().join();
        List<AgentMessage> projected =
                new ResponseLanguageProjection().project(recovered, context).toCompletableFuture().join();

        assertThat(projected.get(1).metadata()).containsEntry(RecoveryControlProjection.COMPACTED_METADATA, "true");
        assertThat(projected.get(3).requireTextOnly()).contains("Use Simplified Chinese");
    }

    @Test
    void letsTheLatestGenuineUserRequestSwitchLanguage() {
        AgentMessage chinese = genuine("chinese", "先检查这个问题");
        AgentMessage english = genuine("english", "Now explain the failing test in English.");

        List<AgentMessage> projected = project(List.of(chinese, english));

        assertThat(projected.get(1).requireTextOnly())
            .contains("Use English for every user-visible assistant progress update")
            .endsWith("Now explain the failing test in English.");
    }

    @Test
    void detectsOnlyOriginalTypedTextInsteadOfResolvedEnglishReferences() {
        AgentMessage request = genuine("request", "继续修复");
        request = AgentMessage
            .builder(request.id(), MessageRole.USER)
            .text("class VeryLongEnglishReference { void failingMethod() {} }\n\n继续修复")
            .metadata(request.metadata())
            .build();

        assertThat(project(List.of(request)).get(0).requireTextOnly()).contains("Use Simplified Chinese");
    }

    @Test
    void aTechnicalCommandDoesNotSwitchAnEstablishedChineseConversationToEnglish() {
        AgentMessage request = genuine("request", "帮我检查拳皇游戏");
        AgentMessage command = genuine("command", "node --check kof-app.js");

        List<AgentMessage> projected = project(List.of(request, command));

        assertThat(projected.get(1).requireTextOnly()).contains("Use Simplified Chinese");
    }

    @Test
    void taskBriefMarkupWithoutOriginalRevisionIsStillUserText() {
        String text = "Inspect this.\n\n<compileflow_task_brief revision=\"7\">\n内部目标\n</compileflow_task_brief>";
        AgentMessage raw = AgentMessage.builder(MessageId.of("raw"), MessageRole.USER).text(text).build();
        assertThat(ProductPromptDisplayProjection.textWithoutTaskBrief(raw)).isEqualTo(text);
        AgentMessage appended = AgentMessage.builder(MessageId.of("appended"), MessageRole.USER).text(text)
                .metadata(Map.of("compileflow.task-brief-revision", "7")).build();
        assertThat(ProductPromptDisplayProjection.textWithoutTaskBrief(appended)).isEqualTo("Inspect this.");
    }

    private static AgentMessage genuine(String id, String text) {
        LinkedHashMap<String, String> metadata = new LinkedHashMap<>();
        ProductPromptDisplayProjection.attach(metadata,
                new AppProtocol.ProductPromptSubmission(1,
                        List.of(
                                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, text, "", "",
                                        "", Map.of())), List.of(), Map.of()));
        return AgentMessage.builder(MessageId.of(id), MessageRole.USER).text(text).metadata(metadata).build();
    }

    private static AgentMessage recovery(String text) {
        return AgentMessage
            .builder(MessageId.of("recovery"), MessageRole.USER)
            .text(text)
            .metadata(Map.of(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA, "true"))
            .build();
    }

    private static List<AgentMessage> project(List<AgentMessage> messages) {
        return new ResponseLanguageProjection().project(messages, context(messages)).toCompletableFuture().join();
    }

    private static HarnessStepContext context(List<AgentMessage> messages) {
        return HarnessStepContext
            .builder(AgentId.of("test-agent"), RunId.of("test-run"), TurnId.of("test-turn"),
                    Instant.parse("2026-08-29T00:00:00Z"))
            .conversation(messages)
            .build();
    }
}
