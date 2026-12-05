package io.github.ohyusu.longo.producthost.context;

import java.util.Locale;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Pins user-visible assistant language to the latest genuine user request.
 *
 * <p>The instruction exists only in the Provider projection: it never changes
 * the canonical Session journal or the user bubble. Automatic recovery controls
 * are deliberately excluded from language detection because they are Host
 * protocol, even though their durable wire role is {@link MessageRole#USER}.</p>
 */
public final class ResponseLanguageProjection implements ContextProjector {
    private static final String OPEN = "<response-language>";
    private static final String CLOSE = "</response-language>";
    private static final String ZH = OPEN + "\n"
            + "Use Simplified Chinese for every user-visible assistant progress update and final reply in this turn, "
            + "unless the user explicitly requests another language. Keep code, identifiers, paths, commands, and "
            + "untranslated technical terms in their original form.\n" + CLOSE;
    private static final String EN = OPEN + "\n"
            + "Use English for every user-visible assistant progress update and final reply in this turn, unless the "
            + "user explicitly requests another language. Keep code, identifiers, paths, commands, and untranslated "
            + "technical terms in their original form.\n" + CLOSE;

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("response-language-projection", "1");
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        int target = latestUser(messages);
        Language language = latestGenuineUserLanguage(messages);
        if (target < 0 || language == Language.UNSPECIFIED) {
            return CompletableFuture.completedFuture(messages);
        }
        AgentMessage current = messages.get(target);
        String text = current.requireTextOnly();
        if (hasLeadingLanguageBlock(text)) {
            return CompletableFuture.completedFuture(messages);
        }
        String block = language == Language.CHINESE ? ZH : EN;
        AgentMessage.Builder builder =
                AgentMessage
            .builder(current.id(), current.role())
            .text(block + "\n\n" + text)
            .metadata(current.metadata());
        current.inResponseTo().ifPresent(builder::inResponseTo);
        AgentMessage projected = builder.build();
        ArrayList<AgentMessage> effective = new ArrayList<>(messages);
        effective.set(target, projected);
        return CompletableFuture.completedFuture(List.copyOf(effective));
    }

    private static int latestUser(List<AgentMessage> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index).role() == MessageRole.USER) {
                return index;
            }
        }
        return -1;
    }

    private static Language latestGenuineUserLanguage(List<AgentMessage> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            AgentMessage message = messages.get(index);
            if (message.role() != MessageRole.USER || automaticRecoveryControl(message)) {
                continue;
            }
            Language language = inferLanguage(userAuthoredText(message));
            if (language != Language.UNSPECIFIED) {
                return language;
            }
        }
        return Language.UNSPECIFIED;
    }

    private static boolean automaticRecoveryControl(AgentMessage message) {
        return "true".equals(message.metadata().get(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA))
                || "true".equals(message.metadata().get(RecoveryControlProjection.COMPACTED_METADATA));
    }

    private static String userAuthoredText(AgentMessage message) {
        return ProductPromptDisplayProjection
            .decode(message.metadata())
            .map(ProductPromptDisplayProjection.Display::text)
            .orElseGet(() -> ProductPromptDisplayProjection.textWithoutTaskBrief(message));
    }

    private static Language inferLanguage(String text) {
        String visible = text.strip();
        if (visible.isEmpty() || technicalCommandOnly(visible)) {
            return Language.UNSPECIFIED;
        }
        int han = 0;
        int latin = 0;
        for (int offset = 0; offset < text.length(); ) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                han++;
            } else if (codePoint <= 0x7f && Character.isLetter(codePoint)) {
                latin++;
            }
        }
        if (han >= 2 || han == 1 && latin == 0) {
            return Language.CHINESE;
        }
        if (han == 0 && latin >= 2) {
            return Language.ENGLISH;
        }
        return Language.UNSPECIFIED;
    }

    /**
     * A pasted command is work input, not a request to switch the conversation language.
     */
    private static boolean technicalCommandOnly(String text) {
        if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0 || text.length() > 512) {
            return false;
        }
        String first = text.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        return Set
            .of("node", "npm", "npx", "pnpm", "yarn", "bun", "deno", "mvn", "mvnw", "gradle", "gradlew", "git", "java",
                    "javac", "python", "python3", "pytest", "cargo", "go", "make", "cmake", "sh", "bash", "zsh",
                    "./mvnw", "./gradlew", "./verify.sh")
            .contains(first);
    }

    private static boolean hasLeadingLanguageBlock(String text) {
        return text.stripLeading().startsWith(OPEN) && text.contains(CLOSE);
    }

    private enum Language {
        CHINESE,
        ENGLISH,
        UNSPECIFIED
    }
}
