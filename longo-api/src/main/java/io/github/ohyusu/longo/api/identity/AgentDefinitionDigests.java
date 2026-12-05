package io.github.ohyusu.longo.api.identity;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Canonical identities for immutable Agent and Tool definitions.
 *
 * <p>These digest operations are shared by the executable definition and its
 * portable manifest. They are not an extension point: callers must not replace
 * the canonical encoding or use a digest as proof of current authorization.</p>
 */
public final class AgentDefinitionDigests {
    private static final String AGENT_DOMAIN = "compileflow-agent-definition/v1";
    private static final String TOOL_DOMAIN = "compileflow-tool-definition/v1";
    private static final String SCHEMA_DOMAIN = "compileflow-tool-schema/v2";
    private static final String EFFECT_DOMAIN = "compileflow-tool-effect/v1";
    private static final String VALUE_DOMAIN = "compileflow-canonical-value/v1";

    private AgentDefinitionDigests() {
    }

    /**
     * Returns the exact semantic identity of an immutable Agent definition.
     *
     * @param agent immutable Agent definition
     * @return the exact semantic identity of an immutable Agent definition
     */
    public static String agent(Agent agent) {
        Agent value = Objects.requireNonNull(agent, "agent");
        List<ToolIdentity> tools = value
            .tools()
            .stream()
            .map(tool -> new ToolIdentity(tool.spec().name(), tool(tool)))
            .sorted(Comparator.comparing(ToolIdentity::name))
            .toList();
        return agentIdentity(value.id())
                .version(value.version())
                .instructionsDigest(text(value.instructions()))
                .modelId(value.modelId())
                .modelCapabilitiesDigest(modelCapabilities(value.modelCapabilities()))
                .modelOptionsDigest(canonical(value.modelOptions()))
                .outputSchemaDigest(value.outputSchema().map(AgentDefinitionDigests::outputSchema))
                .tools(tools)
                .digest();
    }

    /**
     * Reconstructs the Agent identity from a portable manifest projection.
     * Component values are already SHA-256 identities of their exact content.
     * Prefer {@link #agentIdentity(AgentId)} when reconstructing a manifest
     * so that each digest is assigned to its named field.
     *
     * @param agentId Agent identifier
     * @param version Agent definition version
     * @param instructionsDigest identity of the exact instructions
     * @param modelId model identifier
     * @param modelCapabilitiesDigest identity of the model capabilities
     * @param modelOptionsDigest identity of the model options
     * @param outputSchemaDigest optional identity of the final-output schema
     * @param tools Tool identities carried by the manifest
     * @return the reconstructed Agent definition identity
     */
    public static String agent(String agentId, String version, String instructionsDigest, String modelId,
            String modelCapabilitiesDigest, String modelOptionsDigest, Optional<String> outputSchemaDigest,
            List<ToolIdentity> tools) {
        List<Map<String, Object>> sortedTools = Objects
            .requireNonNull(tools, "tools")
            .stream()
            .sorted(Comparator.comparing(ToolIdentity::name))
            .map(tool -> Map.<String, Object>of("name", tool.name(), "contractDigest", tool.contractDigest()))
            .toList();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("agentId", Objects.requireNonNull(agentId, "agentId"));
        fields.put("version", Objects.requireNonNull(version, "version"));
        fields.put("instructionsDigest", requireSha256(instructionsDigest, "instructionsDigest"));
        fields.put("modelId", Objects.requireNonNull(modelId, "modelId"));
        fields.put("modelCapabilitiesDigest", requireSha256(modelCapabilitiesDigest, "modelCapabilitiesDigest"));
        fields.put("modelOptionsDigest", requireSha256(modelOptionsDigest, "modelOptionsDigest"));
        fields.put("outputSchemaDigest", Objects.requireNonNull(outputSchemaDigest, "outputSchemaDigest").orElse(""));
        outputSchemaDigest.ifPresent(value -> requireSha256(value, "outputSchemaDigest"));
        fields.put("tools", sortedTools);
        return digest(AGENT_DOMAIN, fields);
    }

    /**
     * Returns the exact model-visible and causal Tool definition identity.
     *
     * @param tool immutable Tool definition
     * @return the exact model-visible and causal Tool definition identity
     */
    public static String tool(Tool tool) {
        Tool value = Objects.requireNonNull(tool, "tool");
        return tool(value.spec(), value.effectKind(), value.timeout(), value.completesRun());
    }

    /**
     * Returns the exact model-visible and causal Tool definition identity.
     *
     * @param spec model-visible Tool specification
     * @param effectKind Tool effect classification
     * @param timeout Tool execution timeout
     * @return the exact model-visible and causal Tool definition identity
     */
    public static String tool(ToolSpec spec, EffectKind effectKind, Duration timeout) {
        return tool(spec, effectKind, timeout, false);
    }

    /**
     * @param spec model-visible Tool specification
     * @param effectKind Tool effect classification
     * @param timeout Tool execution timeout
     * @param completesRun whether a successful result completes the run
     * @return the exact model-visible and causal Tool definition identity
     */
    private static String tool(ToolSpec spec, EffectKind effectKind, Duration timeout, boolean completesRun) {
        ToolSpec value = Objects.requireNonNull(spec, "spec");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", value.name());
        fields.put("description", value.description());
        fields.put("schemaDigest", toolSchema(value));
        fields.put("effectDigest", toolEffect(effectKind, timeout, completesRun));
        return digest(TOOL_DOMAIN, fields);
    }

    /**
     * Returns identity of the exact Tool schema texts and dialect.
     *
     * @param spec model-visible Tool specification
     * @return identity of the exact Tool schema texts and dialect
     */
    public static String toolSchema(ToolSpec spec) {
        ToolSpec value = Objects.requireNonNull(spec, "spec");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("input", inputContract(value.inputContract()));
        fields.put("outputDialect", value.outputSchemaDialect().uri());
        fields.put("output", value.outputJsonSchema().orElse(""));
        return digest(SCHEMA_DOMAIN, fields);
    }

    private static Map<String, Object> inputContract(ToolInputContract contract) {
        if (contract instanceof ToolInputContract.JsonSchema json) {
            return Map.of("kind", "json-schema", "dialect", json.dialect().uri(), "schema", json.schema());
        }
        ToolInputContract.FreeForm free = (ToolInputContract.FreeForm) contract;
        return free
            .grammar()
            .<Map<String, Object>>map(grammar -> Map.of("kind", "free-form", "grammarSyntax", grammar.syntax().name(),
                    "grammar", grammar.definition()))
            .orElseGet(() -> Map.of("kind", "free-form", "grammarSyntax", "", "grammar", ""));
    }

    /**
     * Returns identity of the exact Tool effect and timeout facts.
     *
     * @param tool immutable Tool definition
     * @return identity of the exact Tool effect and timeout facts
     */
    public static String toolEffect(Tool tool) {
        Tool value = Objects.requireNonNull(tool, "tool");
        return toolEffect(value.effectKind(), value.timeout(), value.completesRun());
    }

    /**
     * Returns identity of the exact Tool effect and timeout facts.
     *
     * @param effectKind Tool effect classification
     * @param timeout Tool execution timeout
     * @return identity of the exact Tool effect and timeout facts
     */
    public static String toolEffect(EffectKind effectKind, Duration timeout) {
        return toolEffect(effectKind, timeout, false);
    }

    /**
     * @param effectKind Tool effect classification
     * @param timeout Tool execution timeout
     * @param completesRun whether a successful result completes the run
     * @return identity of exact Tool effect, timeout and lifecycle facts
     */
    private static String toolEffect(EffectKind effectKind, Duration timeout, boolean completesRun) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("kind", Objects.requireNonNull(effectKind, "effectKind").name());
        fields.put("timeout", Objects.requireNonNull(timeout, "timeout").toString());
        if (completesRun) {
            fields.put("completesRun", true);
        }
        return digest(EFFECT_DOMAIN, fields);
    }

    /**
     * Returns identity of exact instruction text without whitespace rewriting.
     *
     * @param value instruction text
     * @return identity of exact instruction text without whitespace rewriting
     */
    public static String text(String value) {
        return digest(VALUE_DOMAIN, Map.of("type", "text", "value", Objects.requireNonNull(value, "value")));
    }

    /**
     * Returns identity of exact Harness-neutral model capabilities.
     *
     * @param capabilities Harness-neutral model capabilities
     * @return identity of exact Harness-neutral model capabilities
     */
    public static String modelCapabilities(ModelCapabilities capabilities) {
        ModelCapabilities value = Objects.requireNonNull(capabilities, "capabilities");
        return digest(VALUE_DOMAIN,
                Map.of("type", "model-capabilities", "structuredOutput", value.structuredOutput(), "toolCalling",
                        value.toolCalling()));
    }

    /**
     * Returns identity of an exact final-output schema.
     *
     * @param schema final-output schema
     * @return identity of an exact final-output schema
     */
    public static String outputSchema(JsonOutputSchema schema) {
        JsonOutputSchema value = Objects.requireNonNull(schema, "schema");
        return digest(VALUE_DOMAIN,
                Map.of("type", "output-schema", "name", value.name(), "description", value.description(), "schema",
                        value.schema(), "dialect", value.dialect().uri()));
    }

    /**
     * Returns identity of a supported immutable canonical value.
     *
     * @param value supported immutable canonical value
     * @return identity of a supported immutable canonical value
     */
    public static String canonical(Object value) {
        return digest(VALUE_DOMAIN, Map.of("value", value));
    }

    /**
     * Validates and returns one lowercase SHA-256 identity.
     *
     * @param value candidate identity
     * @param name field name used in validation failures
     * @return the validated identity
     */
    public static String requireSha256(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be lowercase SHA-256");
        }
        return value;
    }

    private static String digest(String domain, Map<String, ?> fields) {
        StringBuilder canonical = new StringBuilder();
        append(canonical, "domain", domain);
        fields
            .entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> append(canonical, entry.getKey(), encode(entry.getValue())));
        return ExactTextDigests.sha256(canonical.toString());
    }

    private static String encode(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String text) {
            return "string:" + text.length() + ":" + text;
        }
        if (value instanceof Boolean bool) {
            return "boolean:" + bool;
        }
        if (value instanceof Number number) {
            return "number:" + canonicalNumber(number);
        }
        if (value instanceof Enum<?> enumeration) {
            return "enum:" + enumeration.getDeclaringClass().getName() + ":" + enumeration.name();
        }
        if (value instanceof Map<?, ?> map) {
            List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
            entries.sort(Comparator.comparing(entry -> Objects.toString(entry.getKey())));
            StringBuilder result = new StringBuilder("map\n");
            for (Map.Entry<?, ?> entry : entries) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("Canonical map keys must be strings");
                }
                append(result, key, encode(entry.getValue()));
            }
            return result.toString();
        }
        if (value instanceof Iterable<?> iterable) {
            StringBuilder result = new StringBuilder("list\n");
            int index = 0;
            for (Object element : iterable) {
                append(result, Integer.toString(index++), encode(element));
            }
            return result.toString();
        }
        if (value.getClass().isArray()) {
            StringBuilder result = new StringBuilder("array\n");
            for (int index = 0; index < Array.getLength(value); index++) {
                append(result, Integer.toString(index), encode(Array.get(value, index)));
            }
            return result.toString();
        }
        throw new IllegalArgumentException("Unsupported canonical value: " + value.getClass().getName());
    }

    private static String canonicalNumber(Number number) {
        BigDecimal decimal;
        if (number instanceof BigDecimal exact) {
            decimal = exact;
        } else if (number instanceof Byte || number instanceof Short || number instanceof Integer
                || number instanceof Long || number instanceof BigInteger) {
            decimal = new BigDecimal(number.toString());
        } else if (number instanceof Float floating) {
            if (!Float.isFinite(floating)) {
                throw new IllegalArgumentException("Canonical numbers must be finite");
            }
            decimal = new BigDecimal(Float.toString(floating));
        } else if (number instanceof Double floating) {
            if (!Double.isFinite(floating)) {
                throw new IllegalArgumentException("Canonical numbers must be finite");
            }
            decimal = BigDecimal.valueOf(floating);
        } else {
            throw new IllegalArgumentException("Unsupported canonical number: " + number.getClass().getName());
        }
        if (decimal.signum() == 0) {
            return "decimal-v2:0:0";
        }
        String digits = decimal.unscaledValue().toString();
        int end = digits.length();
        while (digits.charAt(end - 1) == '0') {
            end--;
        }
        long scale = (long) decimal.scale() - (digits.length() - end);
        return "decimal-v2:" + digits.substring(0, end) + ":" + scale;
    }

    private static void append(StringBuilder target, String name, String value) {
        target
            .append(name.length())
            .append(':')
            .append(name)
            .append('=')
            .append(value.length())
            .append(':')
            .append(value)
            .append('\n');
    }

    /**
     * Starts named assembly of a portable Agent definition identity.
     *
     * @param agentId logical Agent identity
     * @return builder for the exact manifest fields
     */
    public static AgentIdentityBuilder agentIdentity(AgentId agentId) {
        return new AgentIdentityBuilder(agentId);
    }

    /**
     * Names each component of the portable Agent definition identity.
     * All components, including explicit absence of an output schema and an
     * empty Tool list, must be supplied before computing the digest.
     */
    public static final class AgentIdentityBuilder {
        private final AgentId agentId;
        private String version;
        private String instructionsDigest;
        private String modelId;
        private String modelCapabilitiesDigest;
        private String modelOptionsDigest;
        private Optional<String> outputSchemaDigest;
        private List<ToolIdentity> tools;

        private AgentIdentityBuilder(AgentId agentId) {
            this.agentId = Objects.requireNonNull(agentId, "agentId");
        }

        /** @param value exact Agent definition version
         * @return this builder */
        public AgentIdentityBuilder version(String value) {
            version = Objects.requireNonNull(value, "version");
            return this;
        }

        /** @param value SHA-256 identity of the exact instructions
         * @return this builder */
        public AgentIdentityBuilder instructionsDigest(String value) {
            instructionsDigest = requireSha256(value, "instructionsDigest");
            return this;
        }

        /** @param value exact model identifier
         * @return this builder */
        public AgentIdentityBuilder modelId(String value) {
            modelId = Objects.requireNonNull(value, "modelId");
            return this;
        }

        /** @param value SHA-256 identity of the model capabilities
         * @return this builder */
        public AgentIdentityBuilder modelCapabilitiesDigest(String value) {
            modelCapabilitiesDigest = requireSha256(value, "modelCapabilitiesDigest");
            return this;
        }

        /** @param value SHA-256 identity of the model options
         * @return this builder */
        public AgentIdentityBuilder modelOptionsDigest(String value) {
            modelOptionsDigest = requireSha256(value, "modelOptionsDigest");
            return this;
        }

        /** @param value optional SHA-256 identity of the output schema
         * @return this builder */
        public AgentIdentityBuilder outputSchemaDigest(Optional<String> value) {
            outputSchemaDigest = Objects.requireNonNull(value, "outputSchemaDigest");
            outputSchemaDigest.ifPresent(digest -> requireSha256(digest, "outputSchemaDigest"));
            return this;
        }

        /** @param value exact Tool identities
         * @return this builder */
        public AgentIdentityBuilder tools(List<ToolIdentity> value) {
            tools = List.copyOf(value);
            return this;
        }

        /**
         * Computes the canonical digest through the same encoder as executable definitions.
         *
         * @return exact Agent definition identity
         * @throws IllegalStateException if any component has not been supplied
         */
        public String digest() {
            if (version == null || instructionsDigest == null || modelId == null
                    || modelCapabilitiesDigest == null || modelOptionsDigest == null
                    || outputSchemaDigest == null || tools == null) {
                throw new IllegalStateException("Every Agent identity component must be supplied");
            }
            return agent(agentId.value(), version, instructionsDigest, modelId, modelCapabilitiesDigest,
                    modelOptionsDigest, outputSchemaDigest, tools);
        }
    }

    /**
     * Exact Tool identity carried by portable Agent manifests.
     *
     * @param name Tool name
     * @param contractDigest identity of the complete Tool contract
     */
    public record ToolIdentity(String name, String contractDigest) {
        /**
         * Validates a portable Tool identity.
         *
         * @param name Tool name
         * @param contractDigest identity of the complete Tool contract
         */
        public ToolIdentity {
            name = ApiValues.requireText(name, "name", 128);
            contractDigest = requireSha256(contractDigest, "contractDigest");
        }
    }
}
