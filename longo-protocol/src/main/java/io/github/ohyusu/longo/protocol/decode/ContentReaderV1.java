package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Exact message-content mapping shared with later material readers.
 */
final class ContentReaderV1 {
    private static final int MAX_TEXT_SCALARS = 4_194_304;
    private static final Set<String> NO_FIELDS = Set.of();
    private static final Set<String> NAME = Set.of("name");
    private static final Set<String> TEXT_FIELDS = Set.of("type", "text");
    private static final Set<String> RESOURCE_FIELDS = Set.of("type", "descriptor");
    private static final Set<String> EMBEDDED_FIELDS = Set.of("type", "mediaType", "dataBase64");
    private static final Set<String> REFERENCE_FIELDS = Set.of("type", "mediaType", "uri");
    private static final Set<String> REFERENCE_OPTIONAL = Set.of("name", "expiresAt");
    private static final Set<String> PROVIDER_FIELDS = Set.of("type", "mediaType", "providerId", "resourceId");

    private ContentReaderV1() {
    }

    static boolean validateMessageContent(RawJsonValue.ArrayValue content) {
        checkCount(content.elements().size());
        return validateParts(content, true);
    }

    static boolean validateToolParts(RawJsonValue.ArrayValue parts) {
        if (parts.elements().size() > 256) {
            throw JsonFields.invalid();
        }
        return validateParts(parts, false);
    }

    private static boolean validateParts(RawJsonValue.ArrayValue content, boolean allowProviderOwned) {
        boolean representable = true;
        for (RawJsonValue value : content.elements()) {
            RawJsonValue.ObjectValue block = JsonFields.object(value);
            String type = JsonFields.string(JsonFields.required(block, "type"));
            boolean blockRepresentable;
            switch (type) {
                case "text" -> {
                    JsonFields.exact(block, TEXT_FIELDS, NO_FIELDS);
                    String text = JsonFields.scalar(JsonFields.required(block, "text"), source -> WireScalars.unicode(source,
                            "text", MAX_TEXT_SCALARS));
                    blockRepresentable = text.length() <= MAX_TEXT_SCALARS;
                }
                case "resource" -> {
                    JsonFields.exact(block, RESOURCE_FIELDS, NO_FIELDS);
                    RawJsonValue.ObjectValue descriptor = JsonFields.object(JsonFields.required(block, "descriptor"));
                    if (!allowProviderOwned
                            && "providerOwned".equals(JsonFields.string(JsonFields.required(descriptor, "type")))) {
                        throw JsonFields.invalid();
                    }
                    blockRepresentable = validateResource(descriptor);
                }
                default -> throw JsonFields.invalid();
            }
            // Never short-circuit subsequent wire validation after a carrier gap.
            representable &= blockRepresentable;
        }
        return representable;
    }

    static List<MessageContent> readMessageContent(RawJsonValue.ArrayValue content) {
        checkCount(content.elements().size());
        List<MessageContent> result = new ArrayList<>(content.elements().size());
        for (RawJsonValue value : content.elements()) {
            RawJsonValue.ObjectValue block = JsonFields.object(value);
            String type = JsonFields.string(JsonFields.required(block, "type"));
            switch (type) {
                case "text" -> result.add(MessageContent.text(JsonFields.string(JsonFields.required(block, "text"))));
                case "resource" -> result.add(MessageContent.resource(
                        readResource(JsonFields.object(JsonFields.required(block, "descriptor")))));
                default -> throw JsonFields.invalid();
            }
        }
        return List.copyOf(result);
    }

    static List<ToolResultPayload.Part> readToolParts(RawJsonValue.ArrayValue parts) {
        List<ToolResultPayload.Part> result = new ArrayList<>(parts.elements().size());
        for (RawJsonValue value : parts.elements()) {
            RawJsonValue.ObjectValue block = JsonFields.object(value);
            String type = JsonFields.string(JsonFields.required(block, "type"));
            switch (type) {
                case "text" -> result.add(
                        new ToolResultPayload.Text(JsonFields.string(JsonFields.required(block, "text"))));
                case "resource" -> result.add(
                        new ToolResultPayload.Resource(
                                readResource(JsonFields.object(JsonFields.required(block, "descriptor")))));
                default -> throw JsonFields.invalid();
            }
        }
        return List.copyOf(result);
    }

    private static boolean validateResource(RawJsonValue.ObjectValue descriptor) {
        String type = JsonFields.string(JsonFields.required(descriptor, "type"));
        switch (type) {
            case "embedded" -> JsonFields.exact(descriptor, EMBEDDED_FIELDS, NAME);
            case "reference" -> JsonFields.exact(descriptor, REFERENCE_FIELDS, REFERENCE_OPTIONAL);
            case "providerOwned" -> JsonFields.exact(descriptor, PROVIDER_FIELDS, NAME);
            default -> throw JsonFields.invalid();
        }
        JsonFields.scalar(JsonFields.required(descriptor, "mediaType"), WireScalars::mediaType);
        boolean representable = true;
        Optional<RawJsonValue> name = JsonFields.optional(descriptor, "name");
        if (name.isPresent()) {
            String exactName = JsonFields.scalar(name.get(), WireScalars::displayName);
            // This is only the current carrier's capacity predicate. Never use
            // the trimmed value as content or as a wire-validation substitute.
            representable = exactName.length() <= 1_024 && !exactName.trim().isEmpty();
        }
        switch (type) {
            case "embedded" -> JsonFields.scalar(JsonFields.required(descriptor, "dataBase64"),
                    WireScalars::decodeBase64);
            case "reference" -> {
                uri(JsonFields.required(descriptor, "uri"));
                JsonFields.optional(descriptor, "expiresAt").ifPresent(JsonFields::microInstant);
            }
            case "providerOwned" -> {
                String provider = identity(JsonFields.required(descriptor, "providerId"), 256);
                String resource = identity(JsonFields.required(descriptor, "resourceId"), 1_024);
                representable &= provider.length() <= 256;
                representable &= resource.length() <= 1_024;
            }
            default -> throw JsonFields.invalid();
        }
        return representable;
    }

    static boolean validateReference(RawJsonValue.ObjectValue descriptor) {
        if (!"reference".equals(JsonFields.string(JsonFields.required(descriptor, "type")))) {
            throw JsonFields.invalid();
        }
        return validateResource(descriptor);
    }

    static ResourceDescriptor.Reference readReference(RawJsonValue.ObjectValue descriptor) {
        if (!"reference".equals(JsonFields.string(JsonFields.required(descriptor, "type")))) {
            throw JsonFields.invalid();
        }
        return (ResourceDescriptor.Reference) readResource(descriptor);
    }

    private static ResourceDescriptor readResource(RawJsonValue.ObjectValue descriptor) {
        String type = JsonFields.string(JsonFields.required(descriptor, "type"));
        String mediaType = JsonFields.string(JsonFields.required(descriptor, "mediaType"));
        Optional<String> name = JsonFields.optional(descriptor, "name").map(JsonFields::string);
        return switch (type) {
            case "embedded" -> ResourceDescriptor.embedded(mediaType,
                    JsonFields.scalar(JsonFields.required(descriptor, "dataBase64"), WireScalars::decodeBase64), name);
            case "reference" -> new ResourceDescriptor.Reference(uri(JsonFields.required(descriptor, "uri")), mediaType,
                    JsonFields.optional(descriptor, "expiresAt").map(JsonFields::microInstant), name);
            case "providerOwned" -> new ResourceDescriptor.ProviderOwned(JsonFields.string(JsonFields.required(descriptor,
                            "providerId")), JsonFields.string(JsonFields.required(descriptor, "resourceId")), mediaType,
                    name);
            default -> throw JsonFields.invalid();
        };
    }

    private static String identity(RawJsonValue value, int maxScalars) {
        String text = JsonFields.scalar(value, source -> WireScalars.unicode(source, "resourceIdentity", maxScalars));
        if (text.isEmpty()) {
            throw JsonFields.invalid();
        }
        return text;
    }

    private static URI uri(RawJsonValue value) {
        String text = JsonFields.scalar(value, source -> WireScalars.unicode(source, "uri", 8_192));
        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException failure) {
            throw JsonFields.invalid();
        }
        String lexical;
        try {
            lexical = WireScalars.uri(uri);
        } catch (IllegalArgumentException failure) {
            throw JsonFields.invalid();
        }
        if (!text.equals(lexical)) {
            throw JsonFields.invalid();
        }
        return uri;
    }

    private static void checkCount(int count) {
        if (count < 1 || count > 256) {
            throw JsonFields.invalid();
        }
    }
}
