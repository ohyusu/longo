package io.github.ohyusu.longo.api.schema;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.net.URI;

/**
 * Identity of the JSON Schema dialect used by a public contract.
 *
 * <p>The value is deliberately open rather than an enum so persisted
 * contracts can retain dialects introduced by newer runtimes. A runner must
 * still fail closed when it cannot validate the declared dialect.</p>
 *
 * @param uri absolute JSON Schema meta-schema URI
 */
public record JsonSchemaDialect(String uri) {
    /**
     * JSON Schema Draft 2020-12 meta-schema URI.
     */
    public static final JsonSchemaDialect DRAFT_2020_12 =
            new JsonSchemaDialect("https://json-schema.org/draft/2020-12/schema");

    /**
     * Validates an absolute dialect URI while retaining unknown future dialects.
     *
     * @param uri absolute JSON Schema meta-schema URI
     */
    public JsonSchemaDialect {
        uri = ApiValues.requireText(uri, "uri", 512);
        URI parsed;
        try {
            parsed = URI.create(uri);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("JSON Schema dialect must be a valid absolute URI", invalid);
        }
        if (!parsed.isAbsolute()) {
            throw new IllegalArgumentException("JSON Schema dialect must be an absolute URI");
        }
    }

    /**
     * Returns a validated open dialect identity.
     *
     * @param uri absolute JSON Schema meta-schema URI
     * @return a validated open dialect identity
     */
    public static JsonSchemaDialect of(String uri) {
        return new JsonSchemaDialect(uri);
    }
}
