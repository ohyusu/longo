package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.util.ArrayList;
import java.util.List;

/** The leading SYSTEM message is recreated by the runner, while the journal keeps its message IDs. */
final class CheckpointSource {
    private static final MessageId SYSTEM_ID = MessageId.of("checkpoint-system");

    private CheckpointSource() {
    }

    static List<AgentMessage> forDigest(List<AgentMessage> messages, int formatVersion) {
        if (formatVersion == 1 || messages.isEmpty() || messages.get(0).role() != MessageRole.SYSTEM) {
            return messages;
        }
        AgentMessage system = messages.get(0);
        // Preserve text-part boundaries and metadata even when the run-local ID changes.
        var source = new ArrayList<>(messages);
        source.set(0, AgentMessage.builder(SYSTEM_ID, MessageRole.SYSTEM)
                .content(system.content()).metadata(system.metadata()).build());
        return source;
    }
}
