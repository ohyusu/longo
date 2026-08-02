package com.alibaba.compileflow.agent.api.schema;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.net.URI;

/**
 * Identity of the JSON Schema dialect used by a public contract.
 *
 * <p>The value is deliberately open rather than an enum so persisted
 * contracts can retain dialects introduced by newer runtimes. A runner must
 * still fail closed when it cannot validate the declared dialect.</p>
 */
public record JsonSchemaDialect(String uri) {

    /** JSON Schema Draft 2020-12 meta-schema URI. */
    public static final JsonSchemaDialect DRAFT_2020_12 =
            new JsonSchemaDialect(
                    "https://json-schema.org/draft/2020-12/schema");

    public JsonSchemaDialect {
        uri = AgentApiValues.requireText(uri, "uri", 512);
        URI parsed;
        try {
            parsed = URI.create(uri);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(
                    "JSON Schema dialect must be a valid absolute URI",
                    invalid);
        }
        if (!parsed.isAbsolute()) {
            throw new IllegalArgumentException(
                    "JSON Schema dialect must be an absolute URI");
        }
    }

    public static JsonSchemaDialect of(String uri) {
        return new JsonSchemaDialect(uri);
    }
}
