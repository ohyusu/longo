package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One invocation's bounded, reproducible view of workspace {@code .gitignore}
 * rules. User-global and Git metadata excludes are intentionally not read.
 */
public final class WorkspaceIgnoreSnapshot {
    static final int MAX_FILES = 128;
    static final int MAX_FILE_BYTES = 64 * 1_024;
    static final int MAX_TOTAL_BYTES = 256 * 1_024;
    static final int MAX_RULES = 4_096;
    static final int MAX_PATTERN_CHARACTERS = 4_096;
    static final int MAX_PATTERN_SEGMENTS = 64;
    private final Path workspaceRoot;
    private final Path directory;
    private final Shared shared;
    private final List<Rule> rules;
    private final boolean disabled;

    private WorkspaceIgnoreSnapshot(Path workspaceRoot, Path directory, Shared shared, List<Rule> rules,
            boolean disabled) {
        this.workspaceRoot = workspaceRoot;
        this.directory = directory;
        this.shared = shared;
        this.rules = rules;
        this.disabled = disabled;
    }

    public static WorkspaceIgnoreSnapshot open(Path workspaceRoot, Path explicitRoot) {
        Path canonicalWorkspace = Objects.requireNonNull(workspaceRoot, "workspaceRoot").toAbsolutePath().normalize();
        Path canonicalRoot = Objects.requireNonNull(explicitRoot, "explicitRoot").toAbsolutePath().normalize();
        if (!canonicalRoot.startsWith(canonicalWorkspace)) {
            throw new IllegalArgumentException("Ignore root is outside the workspace");
        }
        Shared shared = new Shared(canonicalWorkspace);
        WorkspaceIgnoreSnapshot view =
                new WorkspaceIgnoreSnapshot(canonicalWorkspace, canonicalWorkspace, shared, List.of(), false);
        view = view.loadCurrentDirectory();
        Path current = canonicalWorkspace;
        for (Path component : canonicalWorkspace.relativize(canonicalRoot)) {
            Path next = current.resolve(component);
            boolean explicitFile = next.equals(canonicalRoot)
                    && Files.isRegularFile(next, LinkOption.NOFOLLOW_LINKS);
            if (view.ignores(next, !explicitFile)) {
                shared.disabledForExplicitRoot = true;
                return new WorkspaceIgnoreSnapshot(canonicalWorkspace, canonicalRoot, shared, List.of(), true);
            }
            if (explicitFile) {
                return view;
            }
            current = next;
            view = new WorkspaceIgnoreSnapshot(canonicalWorkspace, current, shared, view.rules, false)
                .loadCurrentDirectory();
        }
        return view;
    }

    public WorkspaceIgnoreSnapshot descend(Path childDirectory) {
        Path normalized = Objects.requireNonNull(childDirectory, "childDirectory").toAbsolutePath().normalize();
        if (!normalized.startsWith(directory) || normalized.equals(directory)
                || !Objects.equals(normalized.getParent(), directory)) {
            throw new IllegalArgumentException("Ignore descent must enter a child directory");
        }
        if (disabled) {
            return new WorkspaceIgnoreSnapshot(workspaceRoot, normalized, shared, List.of(), true);
        }
        return new WorkspaceIgnoreSnapshot(workspaceRoot, normalized, shared, rules, false).loadCurrentDirectory();
    }

    public boolean ignores(Path candidate, boolean directoryCandidate) {
        if (disabled || rules.isEmpty()) {
            return false;
        }
        Boolean ignored = null;
        for (Rule rule : rules) {
            if (rule.matches(candidate, directoryCandidate)) {
                ignored = !rule.negated();
            }
        }
        return Boolean.TRUE.equals(ignored);
    }

    public Map<String, Object> facts() {
        shared.verifyLoadedFiles();
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("files", MAX_FILES);
        limits.put("fileBytes", MAX_FILE_BYTES);
        limits.put("totalBytes", MAX_TOTAL_BYTES);
        limits.put("rules", MAX_RULES);
        limits.put("patternCharacters", MAX_PATTERN_CHARACTERS);
        limits.put("patternSegments", MAX_PATTERN_SEGMENTS);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("policy", "WORKSPACE_GITIGNORE_ONLY");
        result.put("coverage", shared.reasons.isEmpty() ? "COMPLETE" : "PARTIAL");
        result.put("filesLoaded", shared.filesLoaded);
        result.put("rulesLoaded", shared.rulesLoaded);
        result.put("disabledForExplicitRoot", shared.disabledForExplicitRoot);
        result.put("reasons", List.copyOf(shared.reasons));
        result.put("limits", Collections.unmodifiableMap(limits));
        return Collections.unmodifiableMap(result);
    }

    private WorkspaceIgnoreSnapshot loadCurrentDirectory() {
        List<Rule> added = shared.load(directory);
        if (added.isEmpty()) {
            return this;
        }
        List<Rule> combined = new ArrayList<>(rules.size() + added.size());
        combined.addAll(rules);
        combined.addAll(added);
        return new WorkspaceIgnoreSnapshot(workspaceRoot, directory, shared, List.copyOf(combined), disabled);
    }

    private static final class Shared {
        private final Path workspaceRoot;
        private final Set<Path> attemptedDirectories = new LinkedHashSet<>();
        private final List<LoadedFile> loadedFiles = new ArrayList<>();
        private final Set<Path> absentFiles = new LinkedHashSet<>();
        private final Set<String> reasons = new LinkedHashSet<>();
        private int filesConsumed;
        private int filesLoaded;
        private int rulesLoaded;
        private int totalBytes;
        private boolean disabledForExplicitRoot;
        private boolean verified;

        private Shared(Path workspaceRoot) {
            this.workspaceRoot = workspaceRoot;
        }

        private List<Rule> load(Path directory) {
            Path normalized = directory.toAbsolutePath().normalize();
            if (!normalized.startsWith(workspaceRoot) || !attemptedDirectories.add(normalized)) {
                return List.of();
            }
            Path file = normalized.resolve(".gitignore");
            final BasicFileAttributes before;
            try {
                before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException absent) {
                absentFiles.add(file);
                return List.of();
            } catch (IOException unreadable) {
                reasons.add("IGNORE_FILE_UNREADABLE");
                return List.of();
            }
            if (filesConsumed >= MAX_FILES) {
                reasons.add("IGNORE_FILE_LIMIT");
                return List.of();
            }
            if (before.isSymbolicLink() || !before.isRegularFile()) {
                reasons.add("IGNORE_FILE_UNSAFE");
                return List.of();
            }
            if (before.size() > MAX_FILE_BYTES || totalBytes + before.size() > MAX_TOTAL_BYTES) {
                reasons.add(before.size() > MAX_FILE_BYTES ? "IGNORE_FILE_OVERSIZED" : "IGNORE_TOTAL_BYTES_LIMIT");
                return List.of();
            }
            final byte[] bytes;
            final BasicFileAttributes after;
            int remainingBytes = MAX_TOTAL_BYTES - totalBytes;
            int readLimit = Math.min(MAX_FILE_BYTES, remainingBytes);
            try {
                bytes = readBounded(file, readLimit);
                after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException unreadable) {
                reasons.add("IGNORE_FILE_UNREADABLE");
                return List.of();
            }
            filesConsumed++;
            totalBytes += Math.min(bytes.length, readLimit);
            if (bytes.length > readLimit) {
                reasons.add(readLimit == MAX_FILE_BYTES ? "IGNORE_FILE_OVERSIZED" : "IGNORE_TOTAL_BYTES_LIMIT");
                return List.of();
            }
            if (!sameIdentity(before, after) || after.isSymbolicLink()) {
                reasons.add("IGNORE_FILE_CHANGED");
                return List.of();
            }
            final String text;
            try {
                text = decodeUtf8(bytes);
            } catch (CharacterCodingException invalid) {
                reasons.add("IGNORE_FILE_INVALID_UTF8");
                return List.of();
            }
            if (text.indexOf('\0') >= 0) {
                reasons.add("IGNORE_FILE_NUL");
                return List.of();
            }
            List<Rule> parsed = parseRules(normalized, text, reasons, rulesLoaded);
            if (rulesLoaded + parsed.size() > MAX_RULES) {
                int remaining = Math.max(0, MAX_RULES - rulesLoaded);
                parsed = List.copyOf(parsed.subList(0, remaining));
                reasons.add("IGNORE_RULE_LIMIT");
            }
            filesLoaded++;
            rulesLoaded += parsed.size();
            loadedFiles.add(
                    new LoadedFile(file, after.size(), after.lastModifiedTime(), after.fileKey(),
                            CodeDigests.sha256(bytes)));
            return parsed;
        }

        private void verifyLoadedFiles() {
            if (verified) {
                return;
            }
            verified = true;
            for (Path absent : absentFiles) {
                try {
                    Files.readAttributes(absent, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    reasons.add("IGNORE_FILE_CHANGED");
                } catch (NoSuchFileException stillAbsent) {
                    // The observed absence remains stable for this invocation.
                } catch (IOException uncertain) {
                    reasons.add("IGNORE_FILE_CHANGED");
                }
            }
            for (LoadedFile loaded : loadedFiles) {
                try {
                    BasicFileAttributes attributes =
                            Files.readAttributes(loaded.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isSymbolicLink() || !attributes.isRegularFile() || attributes.size() != loaded.size()
                            || !attributes.lastModifiedTime().equals(loaded.modified())
                            || !Objects.equals(attributes.fileKey(), loaded.fileKey())) {
                        reasons.add("IGNORE_FILE_CHANGED");
                        continue;
                    }
                    byte[] current = readBounded(loaded.path(), MAX_FILE_BYTES);
                    if (current.length > MAX_FILE_BYTES || !CodeDigests.sha256(current).equals(loaded.sha256())) {
                        reasons.add("IGNORE_FILE_CHANGED");
                    }
                } catch (IOException unreadable) {
                    reasons.add("IGNORE_FILE_CHANGED");
                }
            }
        }
    }

    private record LoadedFile(Path path, long size, FileTime modified, Object fileKey, String sha256) {}

    private record Rule(Path base, boolean negated, boolean directoryOnly, boolean basenameOnly, List<Segment> segments) {
        private boolean matches(Path candidate, boolean directoryCandidate) {
            if (directoryOnly && !directoryCandidate) {
                return false;
            }
            Path normalized = candidate.toAbsolutePath().normalize();
            if (!normalized.startsWith(base) || normalized.equals(base)) {
                return false;
            }
            String relative =
                    base.relativize(normalized).toString().replace(normalized.getFileSystem().getSeparator(), "/");
            String[] pathSegments = relative.split("/", -1);
            if (basenameOnly) {
                Segment segment = segments.get(0);
                return segment.pattern().matches(pathSegments[pathSegments.length - 1]);
            }
            byte[][] memo = new byte[segments.size() + 1][pathSegments.length + 1];
            return matches(0, 0, pathSegments, memo);
        }

        private boolean matches(int patternIndex, int pathIndex, String[] pathSegments, byte[][] memo) {
            byte cached = memo[patternIndex][pathIndex];
            if (cached != 0) {
                return cached == 2;
            }
            final boolean result;
            if (patternIndex == segments.size()) {
                result = pathIndex == pathSegments.length;
            } else {
                Segment segment = segments.get(patternIndex);
                if (segment.doubleStar()) {
                    if (patternIndex == segments.size() - 1) {
                        result = pathIndex < pathSegments.length;
                    } else {
                        boolean matched = matches(patternIndex + 1, pathIndex, pathSegments, memo);
                        for (int index = pathIndex; !matched && index < pathSegments.length; index++) {
                            matched = matches(patternIndex + 1, index + 1, pathSegments, memo);
                        }
                        result = matched;
                    }
                } else {
                    result = pathIndex < pathSegments.length && segment.pattern().matches(pathSegments[pathIndex])
                            && matches(patternIndex + 1, pathIndex + 1, pathSegments, memo);
                }
            }
            memo[patternIndex][pathIndex] = (byte) (result ? 2 : 1);
            return result;
        }
    }

    private record Segment(boolean doubleStar, Pattern pattern) {
        private static Segment doubleStarSegment() {
            return new Segment(true, null);
        }

        private static Segment patternSegment(String glob) {
            return new Segment(false, compileSegment(glob));
        }
    }

    private static List<Rule> parseRules(Path base, String text, Set<String> reasons, int existingRules) {
        List<Rule> rules = new ArrayList<>();
        // Git separates patterns at LF; other line separators are literal path characters.
        String[] lines = text.split("\n", -1);
        for (int lineIndex = 0; lineIndex < lines.length; lineIndex++) {
            String raw = lines[lineIndex];
            if (raw.endsWith("\r")) {
                raw = raw.substring(0, raw.length() - 1);
            }
            if (lineIndex == 0 && raw.startsWith("\ufeff")) {
                raw = raw.substring(1);
            }
            if (existingRules + rules.size() >= MAX_RULES) {
                reasons.add("IGNORE_RULE_LIMIT");
                break;
            }
            String line = stripUnescapedTrailingSpaces(raw);
            if (line.isEmpty() || line.charAt(0) == '#') {
                continue;
            }
            boolean negated = line.charAt(0) == '!';
            if (negated) {
                line = line.substring(1);
            }
            if (line.isEmpty()) {
                continue;
            }
            if (line.length() > MAX_PATTERN_CHARACTERS) {
                reasons.add("IGNORE_PATTERN_TOO_LONG");
                continue;
            }
            boolean directoryOnly = endsWithUnescapedSlash(line);
            if (directoryOnly) {
                line = line.substring(0, line.length() - 1);
            }
            boolean anchored = line.startsWith("/");
            if (anchored) {
                line = line.substring(1);
            }
            if (line.isEmpty()) {
                continue;
            }
            boolean basenameOnly = !anchored && !containsUnescapedSlash(line);
            List<String> rawSegments = splitPattern(line);
            if (rawSegments.size() > MAX_PATTERN_SEGMENTS) {
                reasons.add("IGNORE_PATTERN_TOO_DEEP");
                continue;
            }
            try {
                List<Segment> segments = rawSegments
                    .stream()
                    .map(segment -> !basenameOnly && segment.equals("**")
                            ? Segment.doubleStarSegment()
                            : Segment.patternSegment(segment))
                    .toList();
                rules.add(new Rule(base, negated, directoryOnly, basenameOnly, segments));
            } catch (IllegalArgumentException invalid) {
                reasons.add("IGNORE_PATTERN_INVALID");
            }
        }
        return List.copyOf(rules);
    }

    private static List<String> splitPattern(String pattern) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean escaped = false;
        for (int index = 0; index < pattern.length(); index++) {
            char character = pattern.charAt(index);
            if (escaped) {
                current.append('\\').append(character);
                escaped = false;
            } else if (character == '\\') {
                escaped = true;
            } else if (character == '/') {
                segments.add(current.toString());
                current.setLength(0);
            } else {
                current.append(character);
            }
        }
        if (escaped) {
            current.append("\\\\");
        }
        segments.add(current.toString());
        return List.copyOf(segments);
    }

    private static Pattern compileSegment(String glob) {
        StringBuilder regex = new StringBuilder("^");
        for (int index = 0; index < glob.length(); index++) {
            char character = glob.charAt(index);
            if (character == '\\') {
                if (index + 1 < glob.length()) {
                    regex.append(Pattern.quote(String.valueOf(glob.charAt(++index))));
                } else {
                    regex.append(Pattern.quote("\\"));
                }
                continue;
            }
            if (character == '*') {
                regex.append(".*");
                continue;
            }
            if (character == '?') {
                regex.append('.');
                continue;
            }
            if (character == '[') {
                int closing = closingBracket(glob, index + 1);
                if (closing > index + 1) {
                    regex.append(characterClass(glob.substring(index + 1, closing)));
                    index = closing;
                    continue;
                }
            }
            regex.append(Pattern.quote(String.valueOf(character)));
        }
        regex.append('$');
        try {
            // A glob wildcard can match LF inside a filename; path segments already exclude '/'.
            return Pattern.compile(regex.toString(), Pattern.DOTALL);
        } catch (PatternSyntaxException invalid) {
            throw new IllegalArgumentException("Invalid ignore pattern", invalid);
        }
    }

    private static int closingBracket(String glob, int start) {
        boolean escaped = false;
        int firstMember = start;
        if (firstMember < glob.length() && (glob.charAt(firstMember) == '!' || glob.charAt(firstMember) == '^')) {
            firstMember++;
        }
        for (int index = start; index < glob.length(); index++) {
            char character = glob.charAt(index);
            if (escaped) {
                escaped = false;
            } else if (character == '\\') {
                escaped = true;
            } else if (character == ']' && index > firstMember) {
                return index;
            }
        }
        return -1;
    }

    private static String characterClass(String content) {
        StringBuilder result = new StringBuilder("[");
        int index = 0;
        if (!content.isEmpty() && (content.charAt(0) == '!' || content.charAt(0) == '^')) {
            result.append('^');
            index++;
        }
        for (; index < content.length(); index++) {
            char character = content.charAt(index);
            if (character == '\\' || character == ']' || character == '^') {
                result.append('\\');
            }
            result.append(character);
        }
        return result.append(']').toString();
    }

    private static String stripUnescapedTrailingSpaces(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == ' ') {
            int slashes = 0;
            for (int index = end - 2; index >= 0 && value.charAt(index) == '\\'; index--) {
                slashes++;
            }
            if ((slashes & 1) == 1) {
                break;
            }
            end--;
        }
        return value.substring(0, end);
    }

    private static boolean endsWithUnescapedSlash(String value) {
        if (!value.endsWith("/")) {
            return false;
        }
        int slashes = 0;
        for (int index = value.length() - 2; index >= 0 && value.charAt(index) == '\\'; index--) {
            slashes++;
        }
        return (slashes & 1) == 0;
    }

    private static boolean containsUnescapedSlash(String value) {
        boolean escaped = false;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (escaped) {
                escaped = false;
            } else if (character == '\\') {
                escaped = true;
            } else if (character == '/') {
                return true;
            }
        }
        return false;
    }

    private static String decodeUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString();
    }

    private static byte[] readBounded(Path file, int maximumBytes) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return input.readNBytes(maximumBytes + 1);
        }
    }

    private static boolean sameIdentity(BasicFileAttributes first, BasicFileAttributes second) {
        return first.isRegularFile() == second.isRegularFile() && first.isSymbolicLink() == second.isSymbolicLink()
                && first.size() == second.size() && first.lastModifiedTime().equals(second.lastModifiedTime())
                && Objects.equals(first.fileKey(), second.fileKey());
    }
}
