package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;

/**
 * One Java-issued attachment fact safe for USER transcript display.
 */
public record CodeSessionTranscriptPromptAttachment(String kind, String label, String mediaType, long bytes) {
    public CodeSessionTranscriptPromptAttachment {
        AppProtocol.SessionTranscriptPromptAttachment validated =
                new AppProtocol.SessionTranscriptPromptAttachment(kind, label, mediaType, bytes);
        kind = validated.kind();
        label = validated.label();
        mediaType = validated.mediaType();
        bytes = validated.bytes();
    }
}
