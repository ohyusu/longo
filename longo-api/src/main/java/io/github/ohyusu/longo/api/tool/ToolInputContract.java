package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;
import java.util.Optional;

/**
 * Provider-visible validation contract owned by a frozen Tool declaration.
 */
public sealed interface ToolInputContract permits ToolInputContract.JsonSchema, ToolInputContract.FreeForm {
    /**
     * Creates a JSON-schema input contract.
     *
     * @param schema exact schema JSON
     * @param dialect schema dialect identity
     * @return JSON contract
     */
    static JsonSchema jsonSchema(String schema, JsonSchemaDialect dialect) {
        return new JsonSchema(schema, dialect);
    }

    /**
     * Creates unconstrained free-form text input.
     *
     * @return free-form contract without grammar
     */
    static FreeForm freeForm() {
        return new FreeForm(Optional.empty());
    }

    /**
     * Creates grammar-constrained free-form text input.
     *
     * @param syntax grammar syntax
     * @param definition exact grammar definition
     * @return grammar-bound contract
     */
    static FreeForm grammar(GrammarSyntax syntax, String definition) {
        return new FreeForm(Optional.of(new Grammar(syntax, definition)));
    }

    /**
     * JSON-schema function input.
     *
     * @param schema exact JSON schema
     * @param dialect schema dialect
     */
    record JsonSchema(String schema, JsonSchemaDialect dialect) implements ToolInputContract {
        /**
         * Validates bounded schema text and dialect identity.
         *
         * @param schema exact JSON schema
         * @param dialect schema dialect
         */
        public JsonSchema {
            schema = ApiValues.requireContent(schema, "schema", 1_048_576);
            Objects.requireNonNull(dialect, "dialect");
        }
    }

    /**
     * Non-JSON input contract with an optional Provider-supported grammar.
     *
     * @param grammar optional grammar definition
     */
    record FreeForm(Optional<Grammar> grammar) implements ToolInputContract {
        /**
         * Rejects a missing optional container.
         *
         * @param grammar optional grammar definition
         */
        public FreeForm {
            grammar = Objects.requireNonNull(grammar, "grammar");
        }
    }

    /**
     * Exact grammar contract.
     *
     * @param syntax declared grammar syntax
     * @param definition exact bounded definition
     */
    record Grammar(GrammarSyntax syntax, String definition) {
        /**
         * Validates grammar identity and content.
         *
         * @param syntax declared grammar syntax
         * @param definition exact bounded definition
         */
        public Grammar {
            Objects.requireNonNull(syntax, "syntax");
            definition = ApiValues.requireContent(definition, "definition", 1_048_576);
            if (definition.isEmpty()) {
                throw new IllegalArgumentException("definition must not be empty");
            }
        }
    }

    /**
     * Grammar syntaxes currently supported by the native OpenAI adapter.
     */
    enum GrammarSyntax {
        /**
         * Lark context-free grammar.
         */
        LARK,
        /**
         * Regular-expression grammar.
         */
        REGEX
    }
}
