package io.github.ohyusu.longo.openai;

import com.openai.models.responses.ResponseOutputMessage;

/** Selects the portable assistant text while the continuation retains every original output item. */
final class OpenAiAssistantOutput {
    private final StringBuilder commentary = new StringBuilder();
    private final StringBuilder answer = new StringBuilder();
    private ResponseOutputMessage lastCommentary;
    private ResponseOutputMessage answerMessage;
    private boolean refusal;

    void accept(ResponseOutputMessage message) {
        var phase = message.phase().orElse(ResponseOutputMessage.Phase.FINAL_ANSWER);
        StringBuilder target;
        if (phase.equals(ResponseOutputMessage.Phase.COMMENTARY)) {
            lastCommentary = message;
            target = commentary;
        } else if (phase.equals(ResponseOutputMessage.Phase.FINAL_ANSWER)) {
            if (answerMessage != null) {
                throw new IllegalArgumentException("OpenAI returned more than one answer message");
            }
            answerMessage = message;
            target = answer;
        } else {
            throw new IllegalArgumentException("OpenAI returned an unknown assistant message phase");
        }
        for (var content : message.content()) {
            if (content.isOutputText()) {
                target.append(content.asOutputText().text());
            } else if (content.isRefusal()) {
                refusal = true;
                target.append(content.asRefusal().refusal());
            } else {
                throw new IllegalArgumentException("OpenAI returned an unknown message content type");
            }
        }
    }

    String text() {
        return (answerMessage == null ? commentary : answer).toString();
    }

    String messageId(String fallback) {
        var selected = answerMessage == null ? lastCommentary : answerMessage;
        return selected == null ? fallback : selected.id();
    }

    boolean commentaryOnly() {
        return answerMessage == null && lastCommentary != null;
    }

    boolean refused() {
        return refusal;
    }
}
