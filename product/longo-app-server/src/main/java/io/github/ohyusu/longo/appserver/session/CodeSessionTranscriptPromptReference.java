package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;

/**
 * One Java-issued structured reference safe for USER transcript display.
 */
public record CodeSessionTranscriptPromptReference(String type, String label) {
    public CodeSessionTranscriptPromptReference {
        AppProtocol.SessionTranscriptPromptReference validated =
                new AppProtocol.SessionTranscriptPromptReference(type, label);
        type = validated.type();
        label = validated.label();
    }
}
