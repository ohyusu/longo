package io.github.ohyusu.longo.appserver.protocol;

import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptItem;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AppCarrierToStringTest {
    private static final String SECRET = "CF_SECRET_SENTINEL_91F3";

    @Test
    void promptTranscriptAndEventCarriersDoNotRenderPayloads() {
        AppProtocol.ProductPromptSubmission prompt = new AppProtocol.ProductPromptSubmission(1,
                List.of(
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, SECRET, "", "", "",
                                Map.of())), List.of(), Map.of("secret", SECRET));
        AppProtocol.SessionTranscriptItem protocolItem = new AppProtocol.SessionTranscriptItem(1, "run-app-carrier",
                "message-app-carrier", AppProtocol.SessionTranscriptRole.USER, SECRET, false, false, List.of(),
                List.of(), false, List.of(), false, "", "", "", "", Instant.EPOCH.toString());
        AppProtocol.AppEvent event = new AppProtocol.AppEvent(1, "event-app-carrier", "", "run-app-carrier", "", "", 1,
                Instant.EPOCH.toString(), "run/completed", true, Map.of("secret", SECRET));
        CodeSessionTranscriptItem codeItem = new CodeSessionTranscriptItem(1, RunId.of("run-app-carrier"),
                MessageId.of("message-app-carrier"), MessageRole.USER, SECRET, false, false, List.of(), List.of(), false,
                List.of(), false, "", "", "", "", Instant.EPOCH);
        CodeSessionInputOccurrence occurrence = new CodeSessionInputOccurrence(RunId.of("run-app-carrier"),
                AgentMessage.user(MessageId.of("input-app-carrier"), SECRET));

        assertThat(List.of(prompt, prompt.parts().get(0), protocolItem, event, codeItem, occurrence,
                new CodePromptResolution(SECRET, Map.of("secret", SECRET))))
            .allSatisfy(carrier -> assertThat(carrier.toString()).doesNotContain(SECRET));
    }
}
