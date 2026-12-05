package io.github.ohyusu.longo.producthost.context;

import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamConstraintsException;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bounded Product-owned display facts for restoring structured USER prompts.
 *
 * <p>The canonical Agent message remains text-first. The Java Product Host writes this display-only projection under
 * a reserved metadata prefix after reference and attachment resolution succeeds. The metadata travels with the canonical
 * message as Java-issued display facts; it does not carry an independently verifiable cryptographic signature.
 */
public final class ProductPromptDisplayProjection {
    public static final String METADATA_KEY = "compileflow.product.prompt.display-v2";
    private static final int MAX_ENCODED_CHARACTERS = 4_096;
    private static final int MAX_DISPLAY_TEXT_CHARACTERS = 3_072;
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(6)
            .maxDocumentLength(MAX_ENCODED_CHARACTERS)
            .maxTokenCount(512)
            .maxStringLength(MAX_ENCODED_CHARACTERS)
            .maxNameLength(32)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper
        .builder(JSON)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .build();

    private ProductPromptDisplayProjection() {
    }

    /**
     * Adds a display-only projection when one prompt contains typed Product input.
     */
    public static void attach(Map<String, String> metadata, AppProtocol.ProductPromptSubmission submission) {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(submission, "submission");
        StringBuilder originalText = new StringBuilder();
        submission
            .parts()
            .stream()
            .filter(part -> part.kind() == AppProtocol.ProductPromptPartKind.TEXT)
            .forEach(part -> originalText.append(part.text()));
        String text = originalText.length() > MAX_DISPLAY_TEXT_CHARACTERS
                ? prefix(originalText.toString(), MAX_DISPLAY_TEXT_CHARACTERS)
                : originalText.toString();
        ArrayList<Reference> references = new ArrayList<>();
        submission
            .parts()
            .stream()
            .filter(part -> part.kind() == AppProtocol.ProductPromptPartKind.REFERENCE)
            .forEach(part -> references.add(new Reference(part.referenceType(), part.referenceLabel())));
        ArrayList<Attachment> attachments = new ArrayList<>();
        submission
            .attachments()
            .forEach(item -> attachments.add(new Attachment(item.kind(), item.label(), item.mediaType(), item.bytes())));
        if (text.isEmpty() && references.isEmpty() && attachments.isEmpty()) {
            return;
        }
        boolean truncated = originalText.length() > text.length();
        while (true) {
            Display display = new Display(2, text, references, attachments, truncated);
            String encoded = encode(display);
            if (readable(encoded)) {
                if (metadata.putIfAbsent(METADATA_KEY, encoded) != null) {
                    throw new IllegalArgumentException("Product prompt display metadata is already claimed");
                }
                return;
            }
            truncated = true;
            if (text.length() > 256) {
                text = prefix(text, text.length() / 2);
            } else if (!attachments.isEmpty()) {
                attachments.remove(attachments.size() - 1);
            } else if (!references.isEmpty()) {
                references.remove(references.size() - 1);
            } else if (!text.isEmpty()) {
                text = "";
            } else {
                throw new IllegalStateException("Empty Product prompt display projection exceeds its bound");
            }
        }
    }

    /**
     * Decodes Java-issued display facts from one committed USER message.
     */
    public static Optional<Display> decode(Map<String, String> metadata) {
        Objects.requireNonNull(metadata, "metadata");
        String encoded = metadata.get(METADATA_KEY);
        if (encoded == null) {
            return Optional.empty();
        }
        if (encoded.isEmpty() || encoded.length() > MAX_ENCODED_CHARACTERS) {
            throw new IllegalArgumentException("Product prompt display projection is outside its bound");
        }
        try {
            Display display = MAPPER.readValue(encoded, Display.class);
            if (display == null) {
                throw new IllegalArgumentException("Product prompt display projection has an invalid identity");
            }
            return Optional.of(display);
        } catch (JacksonException invalid) {
            throw new IllegalArgumentException("Product prompt display projection is invalid", invalid);
        }
    }

    /** Returns raw user text without the exact Java-issued Task Brief suffix, if present. */
    public static String textWithoutTaskBrief(AgentMessage message) {
        String resolved = message.requireTextOnly();
        String revision = message.metadata().get("compileflow.task-brief-revision");
        if (revision == null || revision.isBlank()) {
            return resolved;
        }
        String marker = "\n\n<compileflow_task_brief revision=\"" + revision + "\">";
        int start = resolved.lastIndexOf(marker);
        return start >= 0 && resolved.endsWith("\n</compileflow_task_brief>") ? resolved.substring(0, start) : resolved;
    }

    private static boolean readable(String encoded) {
        if (encoded.length() > MAX_ENCODED_CHARACTERS) {
            return false;
        }
        try {
            MAPPER.readValue(encoded, Display.class);
            return true;
        } catch (StreamConstraintsException oversized) {
            return false;
        }
    }

    private static String encode(Display display) {
        try {
            return MAPPER.writeValueAsString(display);
        } catch (JacksonException impossible) {
            throw new IllegalStateException("Product prompt display projection could not be encoded", impossible);
        }
    }

    private static String prefix(String value, int maximumCharacters) {
        int end = Math.min(value.length(), maximumCharacters);
        if (end > 0 && end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))
                && Character.isLowSurrogate(value.charAt(end))) {
            end--;
        }
        return value.substring(0, end);
    }

    public record Display(int schemaVersion, String text, List<Reference> references, List<Attachment> attachments,
            boolean truncated) {
        public Display {
            if (schemaVersion != 2 || text == null) {
                throw new IllegalArgumentException("Product prompt display projection has an invalid identity");
            }
            if (text.length() > MAX_DISPLAY_TEXT_CHARACTERS) {
                throw new IllegalArgumentException("Product prompt display text exceeds its bound");
            }
            references = List.copyOf(Objects.requireNonNull(references, "references"));
            attachments = List.copyOf(Objects.requireNonNull(attachments, "attachments"));
            if (references.size() > 256 || attachments.size() > 32 || references.stream().anyMatch(Objects::isNull)
                    || attachments.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Product prompt display projection exceeds its item bound");
            }
            if (text.isEmpty() && references.isEmpty() && attachments.isEmpty() && !truncated) {
                throw new IllegalArgumentException("Product prompt display projection has an invalid identity");
            }
        }
    }

    public record Reference(String type, String label) {
        public Reference {
            AppProtocol.SessionTranscriptPromptReference validated =
                    new AppProtocol.SessionTranscriptPromptReference(type, label);
            type = validated.type();
            label = validated.label();
        }
    }

    public record Attachment(String kind, String label, String mediaType, long bytes) {
        public Attachment {
            AppProtocol.SessionTranscriptPromptAttachment validated =
                    new AppProtocol.SessionTranscriptPromptAttachment(kind, label, mediaType, bytes);
            kind = validated.kind();
            label = validated.label();
            mediaType = validated.mediaType();
            bytes = validated.bytes();
        }
    }
}
