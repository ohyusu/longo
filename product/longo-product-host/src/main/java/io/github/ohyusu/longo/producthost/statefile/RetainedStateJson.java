package io.github.ohyusu.longo.producthost.statefile;

import java.nio.file.Path;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * Stable admission encoding, independent of directory existence and JVM map order.
 */
public final class RetainedStateJson {
    private RetainedStateJson() {
    }

    public static JsonMapper mapper() {
        SimpleModule paths = new SimpleModule("retained-state-paths");
        paths.addSerializer(Path.class, new ValueSerializer<Path>() {
            @Override
            public void serialize(Path path, JsonGenerator generator, SerializationContext context) {
                generator.writeString(path.toString());
            }
        });
        return JsonMapper
            .builder()
            .addModule(paths)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();
    }
}
