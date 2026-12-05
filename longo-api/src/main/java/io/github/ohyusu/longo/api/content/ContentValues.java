package io.github.ohyusu.longo.api.content;

import java.util.Locale;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;
import java.util.Optional;

final class ContentValues {
    private ContentValues() {
    }

    static String mediaType(String value) {
        String normalized = ApiValues.requireText(value, "mediaType", 256).toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) {
            throw new IllegalArgumentException("mediaType is malformed");
        }
        return normalized;
    }

    static Optional<String> name(Optional<String> value) {
        return Objects.requireNonNull(value, "name").map(name -> {
            ApiValues.requireContent(name, "name", 1_024);
            if (name.trim().isEmpty()) {
                throw new IllegalArgumentException("name must not be blank");
            }
            return name;
        });
    }

    static String providerIdentity(String value, String name, int maxLength) {
        ApiValues.requireContent(value, name, maxLength);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return value;
    }
}
