package io.github.ohyusu.longo.api.identity;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Explicit, structurally framed semantic projection of one exact model request.
 *
 * <p>Shared by first-party artifacts, not an application extension or a portable
 * persistence format. Consumers retain their own outer identity domains. Ordered
 * values stay ordered, maps are sorted, and every optional has a presence bit.
 * Option numbers use exact decimal value equality; raw Tool input and schema text
 * are never parsed or normalized. Java implementation class names are not identity.</p>
 */
public final class ModelRequestProjection {
    private ModelRequestProjection() {
    }

    /**
     * Adds the complete request projection to a caller-owned digest.
     *
     * @param digest consumer's domain-separated digest
     * @param request immutable exact request
     */
    public static void update(MessageDigest digest, ModelRequest request) {
        updateAndCount(digest, request);
    }

    /**
     * Appends exactly the same projection as {@link #update} and counts the bytes appended.
     *
     * @param digest caller-owned digest, which remains open for further updates
     * @param request exact model request
     * @return number of bytes appended by this request
     */
    public static long updateAndCount(MessageDigest digest, ModelRequest request) {
        return encode(new Encoder(Objects.requireNonNull(digest, "digest")), request);
    }

    /**
     * Measures the exact framed projection without hashing or materializing its text.
     *
     * @param request exact model request
     * @return number of bytes that {@link #update} would append
     */
    public static long encodedSize(ModelRequest request) {
        return encode(new Encoder(null), request);
    }

    private static long encode(Encoder out, ModelRequest request) {
        Objects.requireNonNull(request, "request");
        out.scoped = request.messages().stream().anyMatch(message ->
                message.providerContinuation().flatMap(value -> value.routeFingerprint()).isPresent());
        out.text(out.scoped ? "compileflow-model-request/v2" : "compileflow-model-request/v1");
        out.number(request.messages().size());
        request.messages().forEach(out::message);
        out.number(request.tools().size());
        for (var tool : request.tools()) {
            out.text(tool.name());
            out.text(tool.description());
            if (tool.inputContract() instanceof ToolInputContract.JsonSchema json) {
                out.tag(0);
                out.text(json.schema());
                out.text(json.dialect().uri());
            } else {
                out.tag(1);
                var grammar = ((ToolInputContract.FreeForm) tool.inputContract()).grammar();
                out.presence(grammar);
                grammar.ifPresent(value -> {
                    out.text(value.syntax().name());
                    out.text(value.definition());
                });
            }
            out.text(tool.outputSchemaDialect().uri());
            out.optionalText(tool.outputJsonSchema());
        }
        out.option(request.options());
        out.presence(request.outputSchema());
        request.outputSchema().ifPresent(schema -> {
            out.text(schema.name());
            out.text(schema.description());
            out.text(schema.schema());
            out.text(schema.dialect().uri());
        });
        return out.size;
    }

    private static final class Encoder {
        private final MessageDigest digest;
        private final byte[] textBuffer;
        private long size;
        private boolean scoped;

        private Encoder(MessageDigest digest) {
            this.digest = digest;
            textBuffer = digest == null ? null : new byte[4096];
        }

        private void message(AgentMessage message) {
            text(message.id().value());
            text(message.role().name());
            number(message.content().size());
            for (var part : message.content()) {
                if (part instanceof MessageContent.Text value) {
                    tag(0);
                    text(value.value());
                } else {
                    tag(1);
                    resource(((MessageContent.Resource) part).descriptor());
                }
            }
            number(message.toolCalls().size());
            for (var call : message.toolCalls()) {
                text(call.id().value());
                text(call.toolName());
                tag(call.input() instanceof ToolInput.Json ? 0 : 1);
                text(call.input().raw());
                metadata(call.metadata());
            }
            optionalText(message.inResponseTo().map(ToolCallId::value));
            presence(message.providerContinuation());
            message.providerContinuation().ifPresent(value -> {
                text(value.providerId());
                optionalText(value.modelId());
                text(value.protocol());
                text(value.payload());
                if (scoped) optionalText(value.routeFingerprint());
            });
            presence(message.toolResultPayload());
            message.toolResultPayload().ifPresent(payload -> {
                number(payload.parts().size());
                for (var part : payload.parts()) {
                    if (part instanceof ToolResultPayload.Text value) {
                        tag(0);
                        text(value.value());
                    } else {
                        tag(1);
                        resource(((ToolResultPayload.Resource) part).descriptor());
                    }
                }
                optionalText(payload.structuredJson());
            });
            presence(message.toolResult());
            message.toolResult().ifPresent(value -> {
                text(value.toolName());
                text(value.outcome().name());
                text(value.admission().name());
                text(value.disposition().name());
                text(value.errorCode());
                text(value.admissionCode());
            });
            metadata(message.metadata());
        }

        private void resource(ResourceDescriptor descriptor) {
            if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
                tag(0);
                bytes(embedded);
            } else if (descriptor instanceof ResourceDescriptor.Reference reference) {
                tag(1);
                text(reference.uri().toString());
                optionalText(reference.expiresAt().map(Object::toString));
            } else {
                tag(2);
                var provider = (ResourceDescriptor.ProviderOwned) descriptor;
                text(provider.providerId());
                text(provider.resourceId());
            }
            text(descriptor.mediaType());
            optionalText(descriptor.name());
        }

        private void metadata(Map<String, String> values) {
            number(values.size());
            new TreeMap<>(values).forEach((key, value) -> {
                text(key);
                text(value);
            });
        }

        private void option(Object value) {
            if (value instanceof String string) {
                tag(0);
                text(string);
            } else if (value instanceof Boolean bool) {
                tag(1);
                tag(bool ? 1 : 0);
            } else if (value instanceof Number numeric) {
                tag(2);
                // Exact decimal value, without binary conversion, exponent expansion or scale overflow.
                BigDecimal decimal = numeric instanceof BigDecimal exact ? exact : new BigDecimal(numeric.toString());
                String digits = decimal.unscaledValue().toString();
                int end = digits.length();
                if (decimal.signum() == 0) {
                    text("0");
                    text("0");
                } else {
                    while (digits.charAt(end - 1) == '0') {
                        end--;
                    }
                    text(digits.substring(0, end));
                    text(Long.toString((long) decimal.scale() - (digits.length() - end)));
                }
            } else if (value instanceof List<?> list) {
                tag(3);
                number(list.size());
                list.forEach(this::option);
            } else if (value instanceof Map<?, ?> map) {
                tag(4);
                number(map.size());
                var sorted = new TreeMap<String, Object>();
                map.forEach((key, item) -> sorted.put((String) key, item));
                sorted.forEach((key, item) -> {
                    text(key);
                    option(item);
                });
            } else {
                throw new IllegalArgumentException("Unsupported model option value");
            }
        }

        private void presence(Optional<?> value) {
            tag(value.isPresent() ? 1 : 0);
        }

        private void optionalText(Optional<String> value) {
            presence(value);
            value.ifPresent(this::text);
        }

        private void tag(int value) {
            size++;
            if (digest != null) {
                digest.update((byte) value);
            }
        }

        private void number(int value) {
            tag(value >>> 24);
            tag(value >>> 16);
            tag(value >>> 8);
            tag(value);
        }

        private void bytes(ResourceDescriptor.Embedded value) {
            number(value.byteLength());
            size += value.byteLength();
            if (digest != null) {
                digest.update(value.data());
            }
        }

        private void text(String value) {
            // Frame exact UTF-16 code units, including unpaired surrogates accepted by the API.
            // Charset replacement must not merge two distinct raw inputs into one identity.
            number(value.length());
            size += 2L * value.length();
            if (digest == null) {
                return;
            }
            int used = 0;
            for (int index = 0; index < value.length(); index++) {
                char unit = value.charAt(index);
                textBuffer[used++] = (byte) (unit >>> 8);
                textBuffer[used++] = (byte) unit;
                if (used == textBuffer.length) {
                    digest.update(textBuffer);
                    used = 0;
                }
            }
            digest.update(textBuffer, 0, used);
        }
    }
}
