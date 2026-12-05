package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Shared first-party content nodes, not an independent material format.
 */
final class ContentNodes {
    private static final int MAX_PARTS = 256;
    private static final int MAX_TEXT_SCALARS = 4_194_304;

    private ContentNodes() {
    }

    static List<MessageContent> copyMessageContent(List<MessageContent> source) {
        Objects.requireNonNull(source, "content");
        checkContentCount(source.size());
        List<MessageContent> copy = new ArrayList<>();
        for (MessageContent block : source) {
            if (copy.size() == MAX_PARTS) {
                throw new IllegalArgumentException("content must contain between 1 and 256 blocks");
            }
            copy.add(Objects.requireNonNull(block, "content block"));
        }
        checkContentCount(copy.size());
        return List.copyOf(copy);
    }

    private static void checkContentCount(int count) {
        if (count < 1 || count > MAX_PARTS) {
            throw new IllegalArgumentException("content must contain between 1 and 256 blocks");
        }
    }

    static void includeMessageContent(Budget budget, List<MessageContent> content) {
        for (MessageContent block : content) {
            if (block instanceof MessageContent.Text text) {
                budget.include(text.value());
            } else if (block instanceof MessageContent.Resource resource) {
                includeResource(budget, resource.descriptor());
            } else {
                throw new IllegalArgumentException("unsupported message content kind");
            }
        }
    }

    static void includeToolParts(Budget budget, List<ToolResultPayload.Part> parts) {
        for (ToolResultPayload.Part part : parts) {
            if (part instanceof ToolResultPayload.Text text) {
                budget.include(text.value());
            } else if (part instanceof ToolResultPayload.Resource resource) {
                includeResource(budget, resource.descriptor());
            } else {
                throw new IllegalArgumentException("unsupported tool content kind");
            }
        }
    }

    private static void includeResource(Budget budget, ResourceDescriptor descriptor) {
        budget.include(descriptor.mediaType());
        descriptor.name().ifPresent(budget::include);
        if (descriptor instanceof ResourceDescriptor.Reference reference) {
            budget.include(reference.uri().toString());
        } else if (descriptor instanceof ResourceDescriptor.ProviderOwned providerOwned) {
            budget.include(providerOwned.providerId());
            budget.include(providerOwned.resourceId());
        }
        // Keep this preflight allocation-free for embedded resource bytes.
    }

    static RestrictedJcs.Value messageContent(List<MessageContent> content) {
        List<RestrictedJcs.Value> blocks = new ArrayList<>(content.size());
        for (MessageContent block : content) {
            if (block instanceof MessageContent.Text text) {
                blocks.add(text(text.value()));
            } else if (block instanceof MessageContent.Resource resource) {
                blocks.add(resourcePart(resource.descriptor(), true));
            } else {
                throw new IllegalArgumentException("unsupported message content kind");
            }
        }
        return RestrictedJcs.array(blocks);
    }

    static RestrictedJcs.Value toolParts(List<ToolResultPayload.Part> parts) {
        List<RestrictedJcs.Value> nodes = new ArrayList<>(parts.size());
        for (ToolResultPayload.Part part : parts) {
            if (part instanceof ToolResultPayload.Text text) {
                nodes.add(text(text.value()));
            } else if (part instanceof ToolResultPayload.Resource resource) {
                nodes.add(resourcePart(resource.descriptor(), false));
            } else {
                throw new IllegalArgumentException("unsupported tool content kind");
            }
        }
        return RestrictedJcs.array(nodes);
    }

    private static RestrictedJcs.Value text(String value) {
        return RestrictedJcs.object(Map.of("type", RestrictedJcs.string("text"), "text",
                RestrictedJcs.string(WireScalars.unicode(value, "text", MAX_TEXT_SCALARS))));
    }

    private static RestrictedJcs.Value resourcePart(ResourceDescriptor descriptor, boolean allowProviderOwned) {
        return RestrictedJcs.object(Map.of("type", RestrictedJcs.string("resource"), "descriptor",
                resource(descriptor, allowProviderOwned)));
    }

    static RestrictedJcs.Value referenceResource(ResourceDescriptor.Reference descriptor) {
        return resource(descriptor, false);
    }

    private static RestrictedJcs.Value resource(ResourceDescriptor descriptor, boolean allowProviderOwned) {
        Objects.requireNonNull(descriptor, "descriptor");
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("mediaType", RestrictedJcs.string(WireScalars.mediaType(descriptor.mediaType())));
        descriptor
            .name()
            .ifPresent(name -> fields.put("name", RestrictedJcs.string(WireScalars.displayName(name))));
        if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
            fields.put("type", RestrictedJcs.string("embedded"));
            // Retrieve one owned byte copy only when this node is written. Do
            // not allocate Base64 strings for every resource before the bound.
            fields.put("dataBase64", RestrictedJcs.base64(embedded::data));
        } else if (descriptor instanceof ResourceDescriptor.Reference reference) {
            fields.put("type", RestrictedJcs.string("reference"));
            fields.put("uri", RestrictedJcs.string(WireScalars.uri(reference.uri())));
            reference
                .expiresAt()
                .ifPresent(instant -> fields.put("expiresAt", RestrictedJcs.string(WireScalars.microInstant(instant))));
        } else if (descriptor instanceof ResourceDescriptor.ProviderOwned providerOwned) {
            if (!allowProviderOwned) {
                throw new IllegalArgumentException("tool content cannot grant Provider-owned resource authority");
            }
            fields.put("type", RestrictedJcs.string("providerOwned"));
            fields.put("providerId", identity(providerOwned.providerId(), "providerId", 256));
            fields.put("resourceId", identity(providerOwned.resourceId(), "resourceId", 1_024));
        } else {
            throw new IllegalArgumentException("unsupported resource kind");
        }
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value identity(String value, String name, int maxScalars) {
        WireScalars.unicode(value, name, maxScalars);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return RestrictedJcs.string(value);
    }

    /**
     * Conservative byte lower bound, checked before Unicode scans and nodes.
     * Actual escapes, Base64 and envelope overhead remain the writer's bound.
     */
    static final class Budget {
        private long remaining;

        Budget(int maxBytes) {
            if (maxBytes < 0) {
                throw new IllegalArgumentException("maxBytes must not be negative");
            }
            remaining = maxBytes;
        }

        void include(String exactText) {
            Objects.requireNonNull(exactText, "budget text");
            if (exactText.length() > remaining) {
                throw new IllegalArgumentException("canonical material exceeds its encoded byte limit");
            }
            remaining -= exactText.length();
        }
    }
}
