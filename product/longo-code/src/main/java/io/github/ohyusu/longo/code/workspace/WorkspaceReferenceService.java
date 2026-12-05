package io.github.ohyusu.longo.code.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Java-authoritative, read-only workspace discovery for Product surfaces.
 *
 * <p>This capability shares canonical path, symbolic-link, generated-directory
 * and workspace {@code .gitignore} semantics with the model-facing Code tools,
 * while exposing no Tool occurrence and recording no workspace evidence. A
 * returned identity is a deterministic kind/path binding, not an authorization
 * token; every read and prompt admission revalidates the path in Java.</p>
 */
public final class WorkspaceReferenceService {
    /**
     * Maximum candidates returned by one Product search.
     */
    public static final int MAX_SEARCH_RESULTS = 100;
    /**
     * Maximum decoded bytes returned by one Product preview.
     */
    public static final int MAX_PREVIEW_BYTES = 256 * 1_024;
    /**
     * Maximum lines returned by one Product preview.
     */
    public static final int MAX_PREVIEW_LINES = 1_000;
    private static final int MAX_FILE_BYTES = 4 * 1_024 * 1_024;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_DIRECTORY_ENTRIES = 10_000;
    private static final int MAX_VISITED_ENTRIES = 200_000;
    private static final Duration DEFAULT_SEARCH_BUDGET = Duration.ofMillis(750);
    private static final Set<String> IGNORED_DIRECTORIES =
            Set.of(".git", ".hg", ".svn", ".gradle", ".idea", "target", "build", "out", "node_modules");
    private final WorkspacePaths paths;
    private final long searchBudgetNanos;

    private WorkspaceReferenceService(WorkspacePaths paths, Duration searchBudget) {
        this.paths = Objects.requireNonNull(paths, "paths");
        Duration exact = Objects.requireNonNull(searchBudget, "searchBudget");
        if (exact.isNegative() || exact.isZero() || exact.compareTo(Duration.ofSeconds(10)) > 0) {
            throw new IllegalArgumentException("searchBudget must be in (0, 10 seconds]");
        }
        searchBudgetNanos = exact.toNanos();
    }

    /**
     * Opens one service over an existing canonical workspace.
     *
     * @param root workspace root to canonicalize and constrain
     * @return read-only reference service bound to the canonical workspace
     * @throws IOException when the workspace root cannot be resolved or read
     */
    public static WorkspaceReferenceService open(Path root) throws IOException {
        return new WorkspaceReferenceService(WorkspacePaths.open(root), DEFAULT_SEARCH_BUDGET);
    }

    public static WorkspaceReferenceService open(Path root, Duration searchBudget) throws IOException {
        return new WorkspaceReferenceService(WorkspacePaths.open(root), searchBudget);
    }

    /**
     * Performs one bounded fuzzy search without creating an Agent Tool event.
     *
     * @param request validated query, reference-kind filter, and result limit
     * @return deterministic candidates with explicit search coverage
     * @throws IOException when workspace or ignore-policy facts cannot be read
     */
    public SearchResult search(SearchRequest request) throws IOException {
        try (SearchSession session = openSearchSession()) {
            return session.search(request);
        }
    }

    /**
     * Captures one bounded workspace catalog for a short-lived Product search
     * interaction. Query updates reuse the exact same observation; opening a
     * new session observes subsequent filesystem changes.
     *
     * @return immutable queryable workspace observation
     * @throws IOException when workspace or ignore-policy facts cannot be read
     */
    public SearchSession openSearchSession() throws IOException {
        WorkspaceIgnoreSnapshot ignore = WorkspaceIgnoreSnapshot.open(paths.root(), paths.root());
        IndexState state = new IndexState(deadlineAfter(searchBudgetNanos));
        collectIndex(paths.root(), 0, ignore, state);

        Map<String, Object> ignoreFacts = ignore.facts();
        if ("PARTIAL".equals(ignoreFacts.get("coverage"))) {
            state.coverageReasons.add("IGNORE_POLICY_PARTIAL");
            Object reasons = ignoreFacts.get("reasons");
            if (reasons instanceof List<?> values) {
                values.forEach(value -> state.coverageReasons.add("IGNORE_" + String.valueOf(value)));
            }
        }
        Coverage coverage = state.coverageReasons.isEmpty() ? Coverage.COMPLETE : Coverage.PARTIAL;
        return new SearchSession(
                new IndexSnapshot(List.copyOf(state.entries), coverage, List.copyOf(state.coverageReasons)));
    }

    /**
     * Revalidates an existing file or directory reference at admission time.
     *
     * @param kind expected kind of the referenced workspace entry
     * @param untrustedPath untrusted workspace-relative path to revalidate
     * @param untrustedIdentity identity previously returned for the exact kind
     *     and canonical relative path
     * @return integrity and coverage facts for the revalidated reference
     * @throws IOException when the path or its content cannot be read
     * @throws IllegalArgumentException when the path, kind, identity, or file
     *     content does not satisfy the reference contract
     */
    public ResolvedReference resolve(ReferenceKind kind, String untrustedPath, String untrustedIdentity)
            throws IOException {
        ReferenceKind exactKind = Objects.requireNonNull(kind, "kind");
        Path candidate = existingPath(untrustedPath, exactKind);
        String relative = paths.relative(candidate);
        String expected = identity(exactKind, relative);
        if (!expected.equals(untrustedIdentity)) {
            throw new IllegalArgumentException("Workspace reference identity does not match its canonical path");
        }
        if (exactKind == ReferenceKind.FILE) {
            TextFile file = readTextFile(candidate);
            return new ResolvedReference(expected, exactKind, relative, file.bytes(), file.sha256(), Coverage.COMPLETE,
                    List.of());
        }
        DirectoryDigest directory = digestDirectory(candidate);
        return new ResolvedReference(expected, exactKind, relative, -1, directory.sha256(), directory.coverage(),
                directory.reasons());
    }

    /**
     * Revalidates a path when a trusted Product fact has no prior candidate.
     *
     * @param kind expected kind of the referenced workspace entry
     * @param untrustedPath untrusted workspace-relative path to revalidate
     * @return integrity and coverage facts with a newly derived identity
     * @throws IOException when the path or its content cannot be read
     * @throws IllegalArgumentException when the path, kind, or file content
     *     does not satisfy the reference contract
     */
    public ResolvedReference resolvePath(ReferenceKind kind, String untrustedPath) throws IOException {
        Path candidate = existingPath(untrustedPath, kind);
        String relative = paths.relative(candidate);
        return resolve(kind, relative, identity(kind, relative));
    }

    /**
     * Reads one integrity-bound UTF-8 page for Product preview.
     *
     * @param untrustedPath untrusted workspace-relative file path
     * @param untrustedIdentity identity previously returned for the exact file
     *     and canonical relative path
     * @param startLine one-based first line requested
     * @param maxLines maximum lines to return, bounded by
     *     {@link #MAX_PREVIEW_LINES}
     * @param maxBytes maximum UTF-8 bytes to return, bounded by
     *     {@link #MAX_PREVIEW_BYTES}
     * @return immutable preview page and full-file integrity facts
     * @throws IOException when the file cannot be read
     * @throws IllegalArgumentException when bounds, identity, path, or UTF-8
     *     content does not satisfy the preview contract
     */
    public FilePreview previewFile(String untrustedPath, String untrustedIdentity, int startLine, int maxLines,
            int maxBytes) throws IOException {
        Objects.requireNonNull(untrustedIdentity, "referenceId");
        return preview(untrustedPath, untrustedIdentity, startLine, maxLines, maxBytes);
    }

    /**
     * Opens an explicit Product file link within this workspace, deriving its reference server-side.
     */
    public FilePreview openFile(String untrustedPath, int startLine, int maxLines, int maxBytes) throws IOException {
        if (untrustedPath == null || untrustedPath.isBlank() || untrustedPath.length() > 4096
                || untrustedPath.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException("Invalid workspace file path");
        }
        Path supplied = Path.of(untrustedPath);
        String relative = supplied.isAbsolute() ? paths.relative(supplied) : untrustedPath;
        return preview(relative, null, startLine, maxLines, maxBytes);
    }

    private FilePreview preview(String untrustedPath, String untrustedIdentity, int startLine, int maxLines,
            int maxBytes) throws IOException {
        if (startLine < 1) {
            throw new IllegalArgumentException("startLine must be positive");
        }
        if (maxLines < 1 || maxLines > MAX_PREVIEW_LINES) {
            throw new IllegalArgumentException("maxLines must be in [1, 1000]");
        }
        if (maxBytes < 1 || maxBytes > MAX_PREVIEW_BYTES) {
            throw new IllegalArgumentException("maxBytes must be in [1, 262144]");
        }
        Path candidate = existingPath(untrustedPath, ReferenceKind.FILE);
        String relative = paths.relative(candidate);
        String expected = identity(ReferenceKind.FILE, relative);
        if (untrustedIdentity != null && !expected.equals(untrustedIdentity)) {
            throw new IllegalArgumentException("Workspace reference identity does not match its canonical path");
        }
        TextFile file = readTextFile(candidate);
        TextWindow window = window(file.content(), startLine, maxLines, maxBytes);
        return new FilePreview(expected, relative, file.sha256(), file.bytes(), window.startLine(), window.endLine(),
                window.totalLines(), window.truncated(), window.content());
    }

    public static boolean ignoredDirectory(Path directory) {
        String name = directory.getFileName().toString();
        return WorkspacePaths.isPrivateComponent(name) || IGNORED_DIRECTORIES.contains(name.toLowerCase(Locale.ROOT));
    }

    private boolean collectIndex(Path directory, int depth, WorkspaceIgnoreSnapshot ignore, IndexState state)
            throws IOException {
        if (!state.active()) {
            return true;
        }
        List<Path> children = boundedChildren(directory, state.coverageReasons, state::active);
        for (Path child : children) {
            if (!state.active()) {
                return true;
            }
            final BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException unreadable) {
                state.coverageReasons.add("UNREADABLE_PATH");
                continue;
            }
            if (attributes.isSymbolicLink() || (!attributes.isDirectory() && !attributes.isRegularFile())) {
                continue;
            }
            if (ignore.ignores(child, attributes.isDirectory())) {
                continue;
            }
            if (attributes.isDirectory() && ignoredDirectory(child)) {
                continue;
            }
            state.visited++;
            if (state.visited > MAX_VISITED_ENTRIES) {
                state.coverageReasons.add("ENTRY_LIMIT");
                return true;
            }
            ReferenceKind kind = attributes.isDirectory() ? ReferenceKind.DIRECTORY : ReferenceKind.FILE;
            String relative = paths.relative(child);
            state.entries.add(
                    new IndexEntry(kind, relative, child.getFileName().toString(),
                            kind == ReferenceKind.FILE ? attributes.size() : -1));
            if (!attributes.isDirectory()) {
                continue;
            }
            if (depth + 1 >= MAX_DEPTH) {
                state.coverageReasons.add("DEPTH_LIMIT");
                continue;
            }
            if (collectIndex(child, depth + 1, ignore.descend(child), state)) {
                return true;
            }
        }
        return false;
    }

    static List<Path> boundedChildren(Path directory, Set<String> coverageReasons, BooleanSupplier active)
            throws IOException {
        Comparator<Path> order = Comparator.comparing(child -> child.getFileName().toString());
        PriorityQueue<Path> smallest = new PriorityQueue<>(MAX_DIRECTORY_ENTRIES, order.reversed());
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path child : stream) {
                if (!active.getAsBoolean()) {
                    break;
                }
                if (smallest.size() < MAX_DIRECTORY_ENTRIES) {
                    smallest.add(child);
                } else {
                    coverageReasons.add("DIRECTORY_ENTRY_LIMIT");
                    if (order.compare(child, smallest.peek()) < 0) {
                        smallest.poll();
                        smallest.add(child);
                    }
                }
            }
        } catch (IOException unreadable) {
            coverageReasons.add("UNREADABLE_DIRECTORY");
            return List.of();
        }
        List<Path> children = new ArrayList<>(smallest);
        children.sort(order);
        return children;
    }

    private Path existingPath(String untrustedPath, ReferenceKind kind) throws IOException {
        Path candidate =
                kind == ReferenceKind.FILE ? paths.existingFile(untrustedPath) : paths.existingDirectory(untrustedPath);
        return candidate;
    }

    private DirectoryDigest digestDirectory(Path directory) throws IOException {
        MessageDigest digest = sha256Digest();
        WorkspaceIgnoreSnapshot ignore = WorkspaceIgnoreSnapshot.open(paths.root(), directory);
        DirectoryDigestState state = new DirectoryDigestState(directory, digest, deadlineAfter(searchBudgetNanos));
        digestDirectory(directory, 0, ignore, state);
        Map<String, Object> ignoreFacts = ignore.facts();
        if ("PARTIAL".equals(ignoreFacts.get("coverage"))) {
            state.reasons.add("IGNORE_POLICY_PARTIAL");
        }
        state.reasons.forEach(reason -> digest.update(("R\0" + reason + '\n').getBytes(StandardCharsets.UTF_8)));
        Coverage coverage = state.reasons.isEmpty() ? Coverage.COMPLETE : Coverage.PARTIAL;
        digest.update(("C\0" + coverage.name()).getBytes(StandardCharsets.UTF_8));
        return new DirectoryDigest(HexFormat.of().formatHex(digest.digest()), coverage, List.copyOf(state.reasons));
    }

    private boolean digestDirectory(Path directory, int depth, WorkspaceIgnoreSnapshot ignore,
            DirectoryDigestState state) throws IOException {
        if (!state.active()) {
            return true;
        }
        List<Path> children = boundedChildren(directory, state.reasons, state::active);
        for (Path child : children) {
            if (!state.active()) {
                return true;
            }
            final BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException unreadable) {
                state.reasons.add("UNREADABLE_PATH");
                continue;
            }
            if (attributes.isSymbolicLink() || (!attributes.isDirectory() && !attributes.isRegularFile())
                    || ignore.ignores(child, attributes.isDirectory())
                    || (attributes.isDirectory() && ignoredDirectory(child))) {
                continue;
            }
            state.visited++;
            if (state.visited > MAX_VISITED_ENTRIES) {
                state.reasons.add("ENTRY_LIMIT");
                return true;
            }
            String relative = state.root
                .relativize(child)
                .toString()
                .replace(child.getFileSystem().getSeparator(), "/");
            String kind = attributes.isDirectory() ? "D" : "F";
            state.digest.update((kind + '\0' + relative + '\0' + attributes.size() + '\0'
                    + attributes.lastModifiedTime().toMillis() + '\n')
                .getBytes(StandardCharsets.UTF_8));
            if (!attributes.isDirectory()) {
                continue;
            }
            if (depth + 1 >= MAX_DEPTH) {
                state.reasons.add("DEPTH_LIMIT");
                continue;
            }
            if (digestDirectory(child, depth + 1, ignore.descend(child), state)) {
                return true;
            }
        }
        return false;
    }

    private static TextFile readTextFile(Path file) throws IOException {
        BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (before.isSymbolicLink() || !before.isRegularFile() || before.size() > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("Workspace preview requires a regular text file no larger than 4 MiB");
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        }
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sameIdentity(before, after) || bytes.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("Workspace file changed while its preview was read");
        }
        for (byte value : bytes) {
            if (value == 0) {
                throw new IllegalArgumentException("Binary workspace files cannot be previewed");
            }
        }
        final String content;
        try {
            content = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("Workspace preview requires valid UTF-8", invalid);
        }
        return new TextFile(WorkspaceTextCodec.stripLeadingUtf8Bom(content),
                HexFormat.of().formatHex(sha256Digest().digest(bytes)), bytes.length);
    }

    private static boolean sameIdentity(BasicFileAttributes before, BasicFileAttributes after) {
        Object beforeKey = before.fileKey();
        Object afterKey = after.fileKey();
        return !after.isSymbolicLink() && after.isRegularFile() && before.size() == after.size()
                && before.lastModifiedTime().equals(after.lastModifiedTime())
                && (beforeKey == null || afterKey == null || beforeKey.equals(afterKey));
    }

    private static TextWindow window(String content, int requestedStart, int maximumLines, int maximumBytes) {
        WorkspaceTextCodec.Window window =
                WorkspaceTextCodec.window(content, requestedStart, maximumLines, maximumBytes);
        return new TextWindow(window.startLine(), window.endLine(), window.totalLines(), window.truncated(),
                window.content());
    }

    private static int score(String path, String query) {
        String normalized = path.toLowerCase(Locale.ROOT);
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        if (name.equals(query)) {
            return 0;
        }
        if (name.startsWith(query)) {
            return 1;
        }
        if (name.contains(query)) {
            return 2;
        }
        if (normalized.startsWith(query)) {
            return 3;
        }
        if (normalized.contains(query)) {
            return 4;
        }
        int offset = 0;
        for (int index = 0; index < normalized.length() && offset < query.length(); index++) {
            if (normalized.charAt(index) == query.charAt(offset)) {
                offset++;
            }
        }
        return offset == query.length() ? 5 : -1;
    }

    private static String identity(ReferenceKind kind, String path) {
        MessageDigest digest = sha256Digest();
        digest.update(kind.name().getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(path.getBytes(StandardCharsets.UTF_8));
        return "workspace-ref:" + HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static long deadlineAfter(long durationNanos) {
        long now = System.nanoTime();
        try {
            return Math.addExact(now, durationNanos);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Closed reference kinds available to Product surfaces.
     */
    public enum ReferenceKind {
        /**
         * Existing regular file.
         */
        FILE,
        /**
         * Existing directory.
         */
        DIRECTORY
    }

    /**
     * Whether the complete bounded workspace view was observed.
     */
    public enum Coverage {
        /**
         * The complete configured view was searched or digested.
         */
        COMPLETE,
        /**
         * A hard bound or unreadable path limited the view.
         */
        PARTIAL
    }

    /**
     * One bounded search intent.
     */
    public record SearchRequest(String query, Set<ReferenceKind> kinds, int limit) {
        /**
         * Validates query, kind filter and result budget.
         *
         * @param query bounded non-empty fuzzy-search query
         * @param kinds non-empty set of reference kinds to include
         * @param limit maximum candidates to retain
         */
        public SearchRequest {
            query = Objects.requireNonNull(query, "query").trim();
            if (query.isEmpty() || query.length() > 256 || query.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("query must contain 1-256 safe characters");
            }
            kinds = Set.copyOf(Objects.requireNonNull(kinds, "kinds"));
            if (kinds.isEmpty() || kinds.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("kinds must not be empty");
            }
            if (limit < 1 || limit > MAX_SEARCH_RESULTS) {
                throw new IllegalArgumentException("limit must be in [1, 100]");
            }
        }
    }

    /**
     * One Java-derived candidate binding.
     */
    public record Candidate(String id, ReferenceKind kind, String path, String label, long bytes) {
        /**
         * Validates candidate facts.
         *
         * @param id deterministic kind/path identity
         * @param kind file or directory kind
         * @param path canonical workspace-relative path
         * @param label display label derived from the path
         * @param bytes file byte length, or {@code -1} for a directory
         */
        public Candidate {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(label, "label");
            if ((kind == ReferenceKind.FILE && bytes < 0) || (kind == ReferenceKind.DIRECTORY && bytes != -1)) {
                throw new IllegalArgumentException("candidate bytes do not match its kind");
            }
        }
    }

    /**
     * One bounded search result and its explicit coverage.
     */
    public record SearchResult(String query, Coverage coverage, int knownMatches, boolean truncated,
            List<String> truncationReasons, List<Candidate> candidates) {
        /**
         * Copies result collections and validates coverage consistency.
         *
         * @param query normalized query that produced the result
         * @param coverage whether the configured workspace view was complete
         * @param knownMatches matches observed before result truncation
         * @param truncated whether a hard bound or coverage issue applied
         * @param truncationReasons stable reasons for partial/truncated output
         * @param candidates bounded candidates in deterministic score order
         */
        public SearchResult {
            query = Objects.requireNonNull(query, "query");
            coverage = Objects.requireNonNull(coverage, "coverage");
            truncationReasons = List.copyOf(Objects.requireNonNull(truncationReasons, "truncationReasons"));
            candidates = List.copyOf(Objects.requireNonNull(candidates, "candidates"));
            if (knownMatches < candidates.size() || (!truncated && knownMatches != candidates.size())
                    || (!truncated && !truncationReasons.isEmpty())
                    || (coverage == Coverage.PARTIAL && (!truncated || truncationReasons.isEmpty()))) {
                throw new IllegalArgumentException("workspace search result has inconsistent coverage");
            }
        }
    }

    /**
     * One frozen, bounded workspace observation shared by consecutive fuzzy
     * queries from the same Product interaction.
     */
    public static final class SearchSession implements AutoCloseable {
        private final IndexSnapshot snapshot;
        private boolean closed;

        private SearchSession(IndexSnapshot snapshot) {
            this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        }

        /**
         * Matches a query against this session's immutable Java observation.
         *
         * @param request validated query and result bounds
         * @return deterministic candidates from this exact observation
         */
        public synchronized SearchResult search(SearchRequest request) {
            if (closed) {
                throw new IllegalStateException("Workspace reference search session is closed");
            }
            SearchRequest exact = Objects.requireNonNull(request, "request");
            String normalizedQuery = exact.query().toLowerCase(Locale.ROOT);
            PriorityQueue<ScoredCandidate> best = new PriorityQueue<>(exact.limit(), CANDIDATE_ORDER.reversed());
            int knownMatches = 0;
            for (IndexEntry entry : snapshot.entries()) {
                if (!exact.kinds().contains(entry.kind())) {
                    continue;
                }
                int candidateScore = score(entry.path(), normalizedQuery);
                if (candidateScore < 0) {
                    continue;
                }
                knownMatches++;
                Candidate candidate = new Candidate(identity(entry.kind(), entry.path()), entry.kind(), entry.path(),
                        entry.label(), entry.bytes());
                ScoredCandidate scored = new ScoredCandidate(candidateScore, candidate);
                if (best.size() < exact.limit()) {
                    best.add(scored);
                } else if (CANDIDATE_ORDER.compare(scored, best.peek()) < 0) {
                    best.poll();
                    best.add(scored);
                }
            }
            ArrayList<ScoredCandidate> ordered = new ArrayList<>(best);
            ordered.sort(CANDIDATE_ORDER);
            List<Candidate> candidates = ordered.stream().map(ScoredCandidate::candidate).toList();
            LinkedHashSet<String> reasons = new LinkedHashSet<>(snapshot.coverageReasons());
            if (knownMatches > candidates.size()) {
                reasons.add("RESULT_LIMIT");
            }
            return new SearchResult(exact.query(), snapshot.coverage(), knownMatches, !reasons.isEmpty(),
                    List.copyOf(reasons), candidates);
        }

        @Override
        public synchronized void close() {
            closed = true;
        }
    }

    /**
     * Submit-time integrity and coverage facts.
     */
    public record ResolvedReference(String id, ReferenceKind kind, String path, long bytes, String sha256,
            Coverage coverage, List<String> reasons) {
        /**
         * Copies immutable coverage reasons.
         *
         * @param id deterministic kind/path identity
         * @param kind file or directory kind
         * @param path canonical workspace-relative path
         * @param bytes file byte length, or {@code -1} for a directory
         * @param sha256 content or bounded-directory digest
         * @param coverage whether the complete configured view was digested
         * @param reasons stable reasons for partial directory coverage
         */
        public ResolvedReference {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(sha256, "sha256");
            coverage = Objects.requireNonNull(coverage, "coverage");
            reasons = List.copyOf(Objects.requireNonNull(reasons, "reasons"));
        }
    }

    /**
     * One bounded integrity-bound UTF-8 preview page.
     */
    public record FilePreview(String id, String path, String sha256, long totalBytes, int startLine, int endLine,
            int totalLines, boolean truncated, String content) {
        /**
         * Validates immutable preview facts.
         *
         * @param id deterministic file/path identity
         * @param path canonical workspace-relative file path
         * @param sha256 digest of the complete file bytes
         * @param totalBytes complete file byte length
         * @param startLine one-based first line represented by this page
         * @param endLine inclusive last line represented by this page
         * @param totalLines total lines observed in the complete file
         * @param truncated whether content exists outside this page
         * @param content bounded UTF-8 preview content
         */
        public FilePreview {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(sha256, "sha256");
            Objects.requireNonNull(content, "content");
        }
    }

    private static final Comparator<ScoredCandidate> CANDIDATE_ORDER = Comparator
        .comparingInt(ScoredCandidate::score)
        .thenComparingInt(value -> value.candidate().path().length())
        .thenComparing(value -> value.candidate().path());

    private static final class IndexState {
        private final long deadlineNanos;
        private final ArrayList<IndexEntry> entries = new ArrayList<>();
        private final LinkedHashSet<String> coverageReasons = new LinkedHashSet<>();
        private int visited;

        private IndexState(long deadlineNanos) {
            this.deadlineNanos = deadlineNanos;
        }

        private boolean active() {
            if (System.nanoTime() - deadlineNanos < 0) {
                return true;
            }
            coverageReasons.add("TIME_LIMIT");
            return false;
        }
    }

    private static final class DirectoryDigestState {
        private final Path root;
        private final MessageDigest digest;
        private final long deadlineNanos;
        private final LinkedHashSet<String> reasons = new LinkedHashSet<>();
        private int visited;

        private DirectoryDigestState(Path root, MessageDigest digest, long deadlineNanos) {
            this.root = root;
            this.digest = digest;
            this.deadlineNanos = deadlineNanos;
        }

        private boolean active() {
            if (System.nanoTime() - deadlineNanos < 0) {
                return true;
            }
            reasons.add("TIME_LIMIT");
            return false;
        }
    }

    private record ScoredCandidate(int score, Candidate candidate) {}

    private record IndexEntry(ReferenceKind kind, String path, String label, long bytes) {}

    private record IndexSnapshot(List<IndexEntry> entries, Coverage coverage, List<String> coverageReasons) {}

    private record TextFile(String content, String sha256, long bytes) {}

    private record TextWindow(int startLine, int endLine, int totalLines, boolean truncated, String content) {}

    private record DirectoryDigest(String sha256, Coverage coverage, List<String> reasons) {}
}
