package io.github.ohyusu.longo.appserver.protocol;

import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.UUID;
import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol.GitDeliveryFile;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol.TaskBriefItem;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol.ProductPricingMode;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol.ProductModelProfileOption;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits.MAX_GIT_DELIVERY_FILES;

/**
 * Shared value bounds and admission rules for the Product protocol and its receipts.
 */
public final class AppProtocolValues {
    private AppProtocolValues() {
    }

    /** A cursor must advance within the same bounded result or end exactly at its total. */
    static void validatePage(int cursor, int size, int nextCursor, int total, int maximum) {
        if (cursor < 0 || cursor > total || size < 0 || size > maximum || size > total - cursor) {
            throw new IllegalArgumentException("Invalid snapshot page bounds");
        }
        int end = cursor + size;
        if (end == total ? nextCursor != -1 : size == 0 || nextCursor != end) {
            throw new IllegalArgumentException("Snapshot cursor does not advance by the returned count");
        }
    }

    /**
     * Validates an already normalized, bounded human approval reason without changing it.
     * Newlines and tabs remain part of the audit text; other unsafe display characters
     * are rejected before a decision is admitted.
     *
     * @param value reason after the request boundary's existing text normalization
     * @return the original canonical reason
     * @throws IllegalArgumentException if the reason is unsafe, unbounded, or not canonical
     */
    public static String requireApprovalReason(String value) {
        String validated = taskBriefText(value, "reason", 1_024, false);
        if (!validated.equals(value)) {
            throw new IllegalArgumentException("reason must already be normalized");
        }
        return value;
    }

    static String text(String value, String name, int maximum) {
        String result = Objects.requireNonNull(value, name).trim();
        if (result.isEmpty() || result.length() > maximum) {
            throw new IllegalArgumentException(name + " must contain 1-" + maximum + " characters");
        }
        return result;
    }

    static String optionalText(String value, String name, int maximum) {
        String result = Objects.requireNonNull(value, name).trim();
        if (result.length() > maximum) {
            throw new IllegalArgumentException(name + " must contain at most " + maximum + " characters");
        }
        return result;
    }

    static String terminalOutput(String value, String name) {
        String output = Objects.requireNonNull(value, name);
        if (output.length() > MAX_TERMINAL_READ_CHARACTERS) {
            throw new IllegalArgumentException(name + " exceeds the terminal read budget");
        }
        return output;
    }

    static void terminalDimensions(int columns, int rows) {
        if (columns < 20 || columns > 1_000 || rows < 4 || rows > 500) {
            throw new IllegalArgumentException("terminal dimensions are outside supported bounds");
        }
    }

    static String optionalDecimal(String value, String name) {
        String result = optionalText(value, name, 64);
        if (!result.isEmpty() && !result.matches("(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?")) {
            throw new IllegalArgumentException(name + " must be a canonical non-negative decimal");
        }
        return result;
    }

    static String instant(String value, String name) {
        String result = text(value, name, 128);
        try {
            Instant.parse(result);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException(name + " must be an ISO-8601 instant", invalid);
        }
        return result;
    }

    static String displayText(String value, String name, int maximum, boolean optional) {
        String result = Objects.requireNonNull(value, name).trim();
        if ((!optional && result.isEmpty()) || result.length() > maximum
                || result
                    .codePoints()
                    .anyMatch(codePoint -> (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                            || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                            || Character.getType(codePoint) == Character.LINE_SEPARATOR
                            || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException(name + " must be bounded and display-safe");
        }
        return result;
    }

    static String content(String value, String name, int maximum) {
        String result = Objects.requireNonNull(value, name);
        if (result.length() > maximum) {
            throw new IllegalArgumentException(name + " must contain at most " + maximum + " characters");
        }
        return result;
    }

    static String taskBriefText(String value, String name, int maximum, boolean optional) {
        String result = Objects.requireNonNull(value, name).trim();
        if ((!optional && result.isEmpty()) || result.length() > maximum
                || result
                    .codePoints()
                    .anyMatch(codePoint -> codePoint != '\n' && codePoint != '\t'
                            && (Character.isISOControl(codePoint)
                            || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                            || Character.getType(codePoint) == Character.FORMAT
                            || Character.getType(codePoint) == Character.LINE_SEPARATOR
                            || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR))) {
            throw new IllegalArgumentException(name + " must be bounded and display-safe");
        }
        return result;
    }

    static List<TaskBriefItem> taskBriefItems(List<TaskBriefItem> values, String name) {
        List<TaskBriefItem> result = List.copyOf(Objects.requireNonNull(values, name));
        if (result.size() > 32 || result.stream().anyMatch(Objects::isNull)
                || result.stream().map(TaskBriefItem::id).distinct().count() != result.size()) {
            throw new IllegalArgumentException(name + " must contain at most 32 unique bounded items");
        }
        return result;
    }

    static List<GitDeliveryFile> gitDeliveryFiles(List<GitDeliveryFile> values) {
        List<GitDeliveryFile> result = List.copyOf(Objects.requireNonNull(values, "files"));
        if (result.size() > MAX_GIT_DELIVERY_FILES || result.stream().anyMatch(Objects::isNull)
                || result.stream().map(GitDeliveryFile::path).distinct().count() != result.size()) {
            throw new IllegalArgumentException("Git delivery files exceed the unique bounded path limit");
        }
        return result;
    }

    static String gitOperationId(String value) {
        String result = text(value, "operationId", 36).toLowerCase(Locale.ROOT);
        try {
            if (!UUID.fromString(result).toString().equals(result)) {
                throw new IllegalArgumentException("operationId must be one canonical UUID");
            }
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("operationId must be one canonical UUID", invalid);
        }
        return result;
    }

    static String gitOid(String value, String name) {
        String result = text(value, name, 64);
        if (!result.matches("(?:[a-f0-9]{40}|[a-f0-9]{64})")) {
            throw new IllegalArgumentException(name + " must be a lowercase Git object id");
        }
        return result;
    }

    static String optionalGitOid(String value, String name) {
        String result = optionalText(value, name, 64);
        return result.isEmpty() ? result : gitOid(result, name);
    }

    static String gitBranchRef(String value) {
        String result = displayText(value, "remoteRef", 1_024, false);
        if (!result.startsWith("refs/heads/") || result.endsWith("/") || result.contains("..") || result.contains("@{")
                || result.endsWith(".") || result.endsWith(".lock")
                || result
                    .codePoints()
                    .anyMatch(codePoint -> Character.isWhitespace(codePoint) || codePoint == '~' || codePoint == '^'
                            || codePoint == ':' || codePoint == '?' || codePoint == '*' || codePoint == '['
                            || codePoint == '\\')) {
            throw new IllegalArgumentException("remoteRef must be one canonical branch ref");
        }
        return result;
    }

    static String sha256(String value, String name) {
        String result = text(value, name, 64);
        if (!result.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException(name + " must be lowercase SHA-256");
        }
        return result;
    }

    static String optionalSha256(String value, String name) {
        String result = optionalText(value, name, 64);
        return result.isEmpty() ? result : sha256(result, name);
    }

    static String secureExternalUrl(String value, String name) {
        String result = displayText(value, name, 2_048, false);
        try {
            URI parsed = URI.create(result);
            if (!"https".equalsIgnoreCase(parsed.getScheme()) || parsed.getHost() == null
                    || parsed.getUserInfo() != null || parsed.getFragment() != null) {
                throw new IllegalArgumentException(name + " must be one absolute credential-free HTTPS URL");
            }
            return result;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(name + " must be one absolute credential-free HTTPS URL", invalid);
        }
    }

    static long positiveSafeInteger(long value, String name) {
        if (value < 1 || value > 9_007_199_254_740_991L) {
            throw new IllegalArgumentException(name + " must be a positive safe integer");
        }
        return value;
    }

    static String productArtifactKind(String value) {
        String result = text(value, "kind", 64);
        if (!result.equals("pasted-text") && !result.equals("image") && !result.equals("binary")
                && !result.equals("report")) {
            throw new IllegalArgumentException("Product artifact kind is not supported");
        }
        return result;
    }

    static String mediaType(String value) {
        String result = text(value, "mediaType", 256);
        if (!result.matches("[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}")) {
            throw new IllegalArgumentException(
                    "mediaType must be one lowercase bounded type/subtype without parameters");
        }
        return result;
    }

    static Map<String, String> stringMap(Map<String, String> values, String name, int maximumEntries, int maximumKey,
            int maximumValue, int maximumCharacters) {
        Objects.requireNonNull(values, name);
        if (values.size() > maximumEntries) {
            throw new IllegalArgumentException(name + " contains too many entries");
        }
        Map<String, String> result = new LinkedHashMap<>();
        int characters = 0;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = text(entry.getKey(), name + " key", maximumKey);
            String value = content(entry.getValue(), name + " value", maximumValue);
            characters = Math.addExact(characters, key.length() + value.length());
            if (characters > maximumCharacters) {
                throw new IllegalArgumentException(name + " contains too many characters");
            }
            if (result.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException(name + " contains a duplicate normalized key");
            }
            if (result.size() > maximumEntries) {
                throw new IllegalArgumentException(name + " contains too many entries");
            }
        }
        return Collections.unmodifiableMap(result);
    }

    static String relativePath(String value) {
        String path = text(value, "path", 4_096);
        try {
            Path parsed = Path.of(path);
            Path normalized = parsed.normalize();
            if (parsed.isAbsolute() || normalized.getNameCount() == 0 || normalized.startsWith("..")) {
                throw new IllegalArgumentException("path must be workspace-relative");
            }
        } catch (InvalidPathException invalid) {
            throw new IllegalArgumentException("path is invalid", invalid);
        }
        return path;
    }

    static boolean hasUnsafeDisplayCharacters(String value) {
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || (codePoint != '\n' && codePoint != '\t'
                    && (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR))) {
                return true;
            }
        }
        return false;
    }

    static Map<String, Object> jsonObject(Map<String, Object> values, String name) {
        AppProtocolJsonBudget budget = new AppProtocolJsonBudget();
        return copyObject(values, name, 0, budget);
    }

    static Map<String, Object> copyObject(Map<?, ?> values, String name, int depth, AppProtocolJsonBudget budget) {
        Objects.requireNonNull(values, name);
        if (depth > 8 || values.size() > 128) {
            throw new IllegalArgumentException(name + " exceeds the JSON object bound");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String rawKey)) {
                throw new IllegalArgumentException(name + " keys must be strings");
            }
            String key = text(rawKey, name + " key", 256);
            budget.add(key.length());
            Object value = copyJson(entry.getValue(), name + "." + key, depth + 1, budget);
            if (result.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException(name + " contains a duplicate normalized key");
            }
            if (result.size() > 128) {
                throw new IllegalArgumentException(name + " exceeds the JSON object bound");
            }
        }
        return Collections.unmodifiableMap(result);
    }

    static Object copyJson(Object value, String name, int depth, AppProtocolJsonBudget budget) {
        Objects.requireNonNull(value, name);
        budget.node();
        if (value instanceof String text) {
            String result = content(text, name, 262_144);
            budget.add(result.length());
            return result;
        }
        if (value instanceof Boolean || value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            return copyObject(map, name, depth, budget);
        }
        if (value instanceof List<?> list) {
            if (depth > 8 || list.size() > 4_096) {
                throw new IllegalArgumentException(name + " exceeds the JSON list bound");
            }
            List<Object> result = new ArrayList<>(list.size());
            for (int index = 0; index < list.size(); index++) {
                result.add(copyJson(list.get(index), name + "[" + index + "]", depth + 1, budget));
                if (result.size() > 4_096) {
                    throw new IllegalArgumentException(name + " exceeds the JSON list bound");
                }
            }
            return List.copyOf(result);
        }
        throw new IllegalArgumentException(name + " contains an unsupported JSON value");
    }

    static void modelPricing(boolean available, String currency, String inputPerMillion, String cacheReadPerMillion,
            String cacheWritePerMillion, String outputPerMillion, String catalogRevision, String source,
            AppProtocol.ProductPricingMode rateMode) {
        if (available) {
            if (currency.isEmpty() || inputPerMillion.isEmpty() || cacheReadPerMillion.isEmpty()
                    || cacheWritePerMillion.isEmpty() || outputPerMillion.isEmpty() || catalogRevision.isEmpty()
                    || source.isEmpty() || rateMode == ProductPricingMode.UNKNOWN) {
                throw new IllegalArgumentException("available model pricing must be complete with a known rate mode");
            }
            URI parsed = URI.create(source);
            if (!"https".equalsIgnoreCase(parsed.getScheme()) || parsed.getHost() == null) {
                throw new IllegalArgumentException("model pricing source must be an absolute HTTPS URI");
            }
        } else if (!currency.isEmpty() || !inputPerMillion.isEmpty() || !cacheReadPerMillion.isEmpty()
                || !cacheWritePerMillion.isEmpty() || !outputPerMillion.isEmpty() || !catalogRevision.isEmpty()
                || !source.isEmpty() || rateMode != ProductPricingMode.UNKNOWN) {
            throw new IllegalArgumentException("unavailable model pricing must be empty");
        }
    }

    static void hostInfo(boolean available, String workspaceName, String workspacePath, boolean repository,
            String repositoryRoot, String branch, boolean dirtyKnown, boolean dirty, String provider, String model,
            String reasoningEffort, String defaultModelProfileId,
            List<AppProtocol.ProductModelProfileOption> modelProfiles) {
        if (modelProfiles.size() > 96) {
            throw new IllegalArgumentException("modelProfiles exceeds maximum size 96");
        }
        if (modelProfiles.stream().map(ProductModelProfileOption::profileId).distinct().count() != modelProfiles.size()) {
            throw new IllegalArgumentException("modelProfiles contains duplicate identities");
        }
        boolean defaultPublished = false;
        for (ProductModelProfileOption option : modelProfiles) {
            defaultPublished |= option.profileId().equals(defaultModelProfileId);
        }
        if (available && (modelProfiles.isEmpty() || !defaultPublished)) {
            throw new IllegalArgumentException("defaultModelProfileId must identify a published model profile");
        }
        if (!available
                && (!workspaceName.isEmpty() || !workspacePath.isEmpty() || repository || !repositoryRoot.isEmpty()
                || !branch.isEmpty() || dirtyKnown || dirty || !provider.isEmpty() || !model.isEmpty()
                || !reasoningEffort.isEmpty() || !defaultModelProfileId.isEmpty() || !modelProfiles.isEmpty())) {
            throw new IllegalArgumentException("unavailable Product Host information must be empty");
        }
        if (!repository && !repositoryRoot.isEmpty()) {
            throw new IllegalArgumentException("repositoryRoot requires a repository");
        }
        if (!dirtyKnown && dirty) {
            throw new IllegalArgumentException("dirty requires known Git status");
        }
    }
}
