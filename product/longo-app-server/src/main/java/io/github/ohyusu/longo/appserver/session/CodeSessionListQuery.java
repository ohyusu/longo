package io.github.ohyusu.longo.appserver.session;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One bounded request into the Java-authoritative task directory.
 *
 * <p>The cursor is deliberately opaque to clients. Product hosts issue and
 * validate it against their own stable newest-first ordering.</p>
 */
public record CodeSessionListQuery(int limit, boolean archived, String cursor) {
    private static final Pattern OPAQUE_CURSOR = Pattern.compile("[A-Za-z0-9_-]{1,512}");

    public CodeSessionListQuery {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be in [1, 100]");
        }
        cursor = Objects.requireNonNull(cursor, "cursor");
        if (!cursor.isEmpty() && !OPAQUE_CURSOR.matcher(cursor).matches()) {
            throw new IllegalArgumentException("cursor must be an empty or bounded opaque token");
        }
    }
}
