package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;

import java.util.Objects;

/**
 * Provider-neutral contract for a final JSON response. The kernel validates the
 * schema and the committed response locally; Java object mapping belongs to an
 * adapter or the host application.
 */
public record JsonOutputSchema(
        String name,
        String description,
        String schema,
        JsonSchemaDialect dialect) {

    public JsonOutputSchema {
        name = AgentApiValues.requireText(name, "name", 128);
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]{0,127}")) {
            throw new IllegalArgumentException(
                    "name must start with a letter and contain only letters, "
                            + "digits, '_' or '-'");
        }
        description = AgentApiValues.requireContent(
                description, "description", 4_096);
        schema = AgentApiValues.requireText(schema, "schema", 1_048_576);
        dialect = Objects.requireNonNull(dialect, "dialect");
    }

    /** Creates a Draft 2020-12 output contract. */
    public JsonOutputSchema(
            String name, String description, String schema) {
        this(
                name,
                description,
                schema,
                JsonSchemaDialect.DRAFT_2020_12);
    }

    public static JsonOutputSchema of(String name, String schema) {
        return new JsonOutputSchema(name, "", schema);
    }
}
