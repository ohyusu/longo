package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * First-party scalar checks shared by management transport and storage. @hidden
 */
public final class ManagementValues {
    private ManagementValues() {
    }

    /**
     * Validates one original management key, including its safe use as an exact path segment.
     * @param value original 1..256-character opaque key
     * @return the unchanged key; complete URI dot segments are rejected
     */
    public static String commandKey(String value) {
        WireScalars.opaqueRef(value, "commandKey");
        if (value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException("Management command key cannot be a URI dot segment");
        }
        return value;
    }

    static String domain(String value) {
        WireScalars.opaqueRef(value, "domainRef");
        if (value.length() > 160) {
            throw new IllegalArgumentException("Management domain exceeds its bound");
        }
        return value;
    }

    static List<String> releases(List<String> input, String selected) {
        Objects.requireNonNull(input, "admittedReleaseRefs");
        if (input.isEmpty() || input.size() > 1024) {
            throw new IllegalArgumentException("Admitted Release set must contain 1..1024 entries");
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String value : input) {
            if (!sorted.add(WireScalars.digest(value, "admittedReleaseRef"))) {
                throw new IllegalArgumentException("Duplicate admitted Release");
            }
            if (sorted.size() > 1024) {
                throw new IllegalArgumentException("Admitted Release set must contain 1..1024 entries");
            }
        }
        if (!sorted.contains(WireScalars.digest(selected, "defaultReleaseRef"))) {
            throw new IllegalArgumentException("Default Release must be admitted");
        }
        return List.copyOf(sorted);
    }
}
