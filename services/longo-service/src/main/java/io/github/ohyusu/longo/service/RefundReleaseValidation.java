package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.business.PostgresRefundToolContract;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRefundRuntime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import tools.jackson.databind.JsonNode;

import static io.github.ohyusu.longo.service.PublishedRelease.invalid;

/**
 * Exact validation of the built-in PostgreSQL refund release binding.
 * This is not a user-supplied validator or a new authority.
 */
final class RefundReleaseValidation {
    private RefundReleaseValidation() {
    }

    static boolean requiresRegistration(DurableAgentDeployment deployment) {
        return deployment.tools().stream()
                .anyMatch(tool -> tool.executor() instanceof PostgresManagedRefundRuntime);
    }

    static void validate(JsonNode root, JsonNode declared, DurableToolBinding actual,
            BiConsumer<JsonNode, byte[]> verifySchema, BiConsumer<JsonNode, Class<?>> verifyImplementation) {
        if (!(actual.executor() instanceof PostgresManagedRefundRuntime runtime)) {
            throw invalid();
        }
        runtime.validateBinding(actual);
        PostgresRefundToolContract.requireDeclaration(actual.tool().tool().spec());
        verifySchema.accept(declared.get("inputSchema"), PostgresRefundToolContract.inputSchemaBytes());
        verifySchema.accept(declared.get("outputSchema"), PostgresRefundToolContract.outputSchemaBytes());
        verifyImplementation.accept(declared.get("implementation"), PostgresRefundAuthority.class);
        verifyImplementation.accept(declared.get("queryImplementation"), PostgresRefundAuthority.class);
        verifyImplementation.accept(declared.get("prepareImplementation"),
                PostgresManagedRefundRuntime.class);
        if (!PostgresRefundAuthority
            .sqlTemplateRef()
            .equals(declared.get("sqlTemplate").get("digest").asString())) {
            throw invalid();
        }
        JsonNode resource = root.get("resourceContracts").get(declared.get("resourceSlot").asString());
        String credentialSlot = declared.get("credentialSlot").asString();
        if (!"PG_REFUND_TARGET_V1".equals(resource.get("kind").asString())
                || !credentialSlot.equals(resource.get("credentialSlot").asString())) {
            throw invalid();
        }
        Set<String> actions = new HashSet<>();
        root
            .get("credentialSlots")
            .get(credentialSlot)
            .get("requiredActions")
            .forEach(value -> actions.add(value.asString()));
        if (!actions.equals(Set.of("TARGET_EXECUTE", "TARGET_RECONCILE", "TARGET_REGISTER_APPROVAL"))) {
            throw invalid();
        }
        for (String schema :
                List.of("cfa.submit-request/1", "cfa.respond-request/1",
                        "cfa.durable-materialization-observation/1", "cfa.durable-effective-conversation/1",
                        "cfa.durable-provider-options/1", "cfa.refund-parameters/1")) {
            List<JsonNode> matches = new ArrayList<>();
            root.get("codecs").properties().forEach(entry -> {
                if (schema.equals(entry.getValue().get("schemaId").asString())) {
                    matches.add(entry.getValue());
                }
            });
            if (matches.size() != 1 || !"1".equals(matches.get(0).get("schemaRevision").asString())
                    || !"EXACT_BYTES".equals(matches.get(0).get("encoding").asString())) {
                throw invalid();
            }
        }
    }
}
