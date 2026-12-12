package io.github.ohyusu.longo.code.workspace;

import static io.github.ohyusu.longo.code.workspace.WorkspaceToolSchemas.*;

import java.util.Arrays;
import static io.github.ohyusu.longo.code.workspace.WorkspaceTextCodec.*;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/**
 * Implementations of the filesystem-oriented model tools.
 */
public final class WorkspaceTools {
    private static final int MAX_FILE_BYTES = 4 * 1_024 * 1_024;
    private static final int MAX_READ_BYTES = 256 * 1_024;
    private static final int MAX_BATCH_READ_FILES = 8;
    private static final int MAX_BATCH_READ_OUTPUT_BYTES = 1_048_576;
    private static final ThreadPoolExecutor BATCH_READ_EXECUTOR = new ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), new BatchReadThreadFactory(), new ThreadPoolExecutor.CallerRunsPolicy());
    private static final int MAX_SEARCH_MATCHES = 500;
    private static final int MAX_SEARCH_CANDIDATES = 10_000;
    private static final int MAX_SEARCH_DEPTH = 64;
    private static final int MAX_SEARCH_DIRECTORY_ENTRIES = 10_000;
    private static final int MAX_SEARCH_OUTPUT_BYTES = 1_048_576;
    private static final int MAX_LIST_RESULTS = 2_000;
    private static final int MAX_LIST_DEPTH = 64;
    private static final int MAX_LIST_DIRECTORY_ENTRIES = 10_000;
    private static final int MAX_LIST_OUTPUT_BYTES = 1_048_576;
    private static final int MAX_SNIPPET_CHARACTERS = 500;
    private static final int MAX_PATCH_FILES = 16;
    private static final int MAX_PATCH_DIRECTORIES = 128;
    private WorkspaceTools() {
    }

    /**
     * The existing filesystem READ contracts, without a filesystem handle or an executable local fallback.
     * Publication may call this without opening a workspace, recovering a journal or creating artifacts.
     * @return the exact read_file/read_files/list_files/search_files declarations
     */
    public static List<Tool> readOnlyDeclarations() {
        return readTools(new ReadWorkspace() {
            public void requireOpen() { throw new IllegalStateException("Registered Workspace READ executor required"); }
            public WorkspacePaths paths() { throw new IllegalStateException("No Workspace bound to this declaration"); }
            public boolean isArtifactPath(Path path) { throw new IllegalStateException("No Workspace bound to this declaration"); }
        });
    }

    /**
     * Binds the existing bounded READ algorithms to paths already resolved by a trusted Host.
     * This method and its tools never construct CodeWorkspace, recover journals, create directories,
     * run commands or persist evidence. The caller owns authorization, resource occupancy and retention
     * of the returned ToolResult. Filesystem path validation is not process isolation.
     * @param paths already resolved original workspace paths
     * @param excludedArtifacts original artifact tree, inaccessible to these tools
     * @return four synchronous tools with the same contracts and algorithms as the Local workspace
     */
    public static List<Tool> readOnlyTools(WorkspacePaths paths, Path excludedArtifacts) {
        java.util.Objects.requireNonNull(paths, "paths");
        java.util.Objects.requireNonNull(excludedArtifacts, "excludedArtifacts");
        if (!excludedArtifacts.isAbsolute() || !excludedArtifacts.equals(excludedArtifacts.normalize()))
            throw new IllegalArgumentException("Excluded artifacts must be absolute and normalized");
        return readTools(new ReadWorkspace() {
            public void requireOpen() {
                try {
                    if (!Files.isDirectory(paths.root(), LinkOption.NOFOLLOW_LINKS)
                            || !paths.root().equals(paths.root().toRealPath()))
                        throw new IllegalStateException("Original Workspace path is unavailable");
                } catch (IOException unavailable) {
                    throw new IllegalStateException("Original Workspace path is unavailable", unavailable);
                }
            }
            public WorkspacePaths paths() { return paths; }
            public boolean isArtifactPath(Path path) { return path.toAbsolutePath().normalize().startsWith(excludedArtifacts); }
        });
    }

    private static List<Tool> readTools(ReadWorkspace workspace) {
        return List.of(readFile(workspace), readFiles(workspace), listFiles(workspace), searchFiles(workspace));
    }

    /** Internal algorithm access; intentionally not an extensible public runtime SPI. */
    private interface ReadWorkspace {
        void requireOpen();
        WorkspacePaths paths();
        boolean isArtifactPath(Path path);
        default void observed(String path, String sha256) { }
        default void completed(ToolInvocation invocation, ToolResult result, List<Map<String, Object>> files) { }
    }

    private static ReadWorkspace localRead(CodeWorkspace workspace) {
        java.util.Objects.requireNonNull(workspace, "workspace");
        return new ReadWorkspace() {
            public void requireOpen() { workspace.requireOpen(); }
            public WorkspacePaths paths() { return workspace.paths(); }
            public boolean isArtifactPath(Path path) { return workspace.isArtifactPath(path); }
            public void observed(String path, String sha256) { workspace.evidence().observed(path, sha256); }
            public void completed(ToolInvocation invocation, ToolResult result, List<Map<String, Object>> files) {
                workspace.mutationEvidence().read(invocation, result, files);
            }
        };
    }

    public static Tool readFile(CodeWorkspace workspace) {
        return readFile(localRead(workspace));
    }

    private static Tool readFile(ReadWorkspace workspace) {
        return Tool
            .builder("read_file")
            .description(
                    "Read a bounded UTF-8 window from one workspace-relative regular file."
                    + " Returns the full-file SHA-256 precondition for apply_patch. partialEndLine=true means"
                    + " the byte limit cut the final returned line; do not treat that line as complete evidence.")
            .inputSchema(READ_INPUT)
            .outputSchema(READ_OUTPUT)
            .effect(EffectKind.READ_ONLY)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> read(workspace, invocation, context))
            .build();
    }

    /**
     * Reads a bounded set of known files in parallel while preserving request
     * order in the returned evidence. This is a Product Code optimization,
     * not a Runtime-wide permission to execute arbitrary tools concurrently.
     */
    public static Tool readFiles(CodeWorkspace workspace) {
        return readFiles(localRead(workspace));
    }

    private static Tool readFiles(ReadWorkspace workspace) {
        return Tool
            .builder("read_files")
            .description(
                    "Read up to eight independent workspace-relative UTF-8 files in one bounded call."
                    + " Results stay in request order; each file reports its own digest or error."
                    + " If the aggregate output limit is reached, omittedPaths names every result not shown."
                    + " partialEndLine marks a final line cut by its byte limit. Prefer this when several known"
                    + " files are needed before an edit.")
            .inputSchema(READ_FILES_INPUT)
            .outputSchema(READ_FILES_OUTPUT)
            .effect(EffectKind.READ_ONLY)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> readFiles(workspace, invocation, context))
            .build();
    }

    public static Tool searchFiles(CodeWorkspace workspace) {
        return searchFiles(localRead(workspace));
    }

    private static Tool searchFiles(ReadWorkspace workspace) {
        return Tool
            .builder("search_files")
            .description(
                    "Search bounded UTF-8 text in a workspace-relative file or below a directory."
                    + " Omit path or use an empty path for the workspace root. Literal"
                    + " search is deterministic; regular expressions use the linear-time"
                    + " RE2/J engine. A glob without a slash, such as *.java, matches file"
                    + " names at every depth. Coverage, filtered files and every active limit"
                    + " are reported explicitly.")
            .inputSchema(SEARCH_INPUT)
            .outputSchema(SEARCH_OUTPUT)
            .effect(EffectKind.READ_ONLY)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> search(workspace, invocation, context))
            .build();
    }

    public static Tool listFiles(CodeWorkspace workspace) {
        return listFiles(localRead(workspace));
    }

    private static Tool listFiles(ReadWorkspace workspace) {
        return Tool
            .builder("list_files")
            .description(
                    "List a deterministic, bounded workspace directory inventory without"
                    + " executing a command. By default lists one level; recursive mode"
                    + " supports glob and kind filters; a glob without a slash, such as"
                    + " *.java, matches names at every depth. Coverage, ignored paths and every"
                    + " active limit are reported explicitly. Omit path or use an empty path"
                    + " for the workspace root.")
            .inputSchema(LIST_INPUT)
            .outputSchema(LIST_OUTPUT)
            .effect(EffectKind.READ_ONLY)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> list(workspace, invocation, context))
            .build();
    }

    public static Tool applyPatch(CodeWorkspace workspace) {
        return Tool
            .builder("apply_patch")
            .description(
                    "Create, update, move, or rename workspace-relative UTF-8 files, or delete a"
                    + " bounded regular file. Targeted updates use exact unique oldText as their"
                    + " precondition; expectedSha256 is optional for full-file drift detection."
                    + " Targeted updates follow uniform file line endings. In mixed files or when oldText matches"
                    + " only part of a CRLF, newText is used literally."
                    + " Create, delete, and move retain mandatory absent/SHA-256 preconditions. Missing"
                    + " destination parent directories participate in the same crash-visible"
                    + " rollback-or-UNKNOWN protocol. Every update oldText must be copied exactly"
                    + " from the latest read and occur once in the whole file; include the smallest"
                    + " useful adjacent context, such as the enclosing method signature, when a" + " fragment repeats."
                    + " Prefer edit_file for ordinary single-file changes and do not batch independent edits.")
            .inputSchema(PATCH_INPUT)
            .outputSchema(PATCH_OUTPUT)
            .effect(EffectKind.WRITE)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> patch(workspace, invocation, context))
            .build();
    }

    /**
     * Exposes the canonical patch syntax as a grammar-constrained OpenAI
     * custom tool. The handler independently parses and validates the raw
     * text before reusing the same transaction journal as JSON mutations.
     */
    public static Tool canonicalApplyPatch(CodeWorkspace workspace) {
        return Tool
            .builder("apply_patch")
            .description(
                    "Apply a canonical freeform patch directly, without JSON. Use *** Begin Patch and "
                    + "*** End Patch with Add File, Update File, Delete File, and optional Move to headers. "
                    + "Update lines start with space, '-' or '+'. Keep each file in one action, include exact "
                    + "unchanged anchor lines for insertions or repeated text, and group files only when one "
                    + "atomic rollback-or-UNKNOWN transaction is semantically useful.")
            .inputContract(ToolInputContract.grammar(ToolInputContract.GrammarSyntax.LARK,
                    CanonicalPatchParser.LARK_GRAMMAR))
            .outputSchema(PATCH_OUTPUT)
            .effect(EffectKind.WRITE)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> canonicalPatch(workspace, invocation, context))
            .build();
    }

    /**
     * Exposes the common incremental-edit case without the nested multi-file
     * transaction schema used by {@code apply_patch}.
     */
    public static Tool editFile(CodeWorkspace workspace) {
        return Tool
            .builder("edit_file")
            .description(
                    "Make one exact replacement in one existing workspace-relative UTF-8 file. Prefer this for "
                    + "normal targeted edits and use multiple calls for multiple files. Copy oldText exactly from "
                    + "the latest read and include enough adjacent context to make it unique. expectedSha256 is "
                    + "optional; exact unique oldText remains the mutation precondition. New lines follow uniform "
                    + "file line endings. In mixed files or when oldText matches only part of a CRLF, newText is used literally.")
            .inputSchema(EDIT_FILE_INPUT)
            .outputSchema(PATCH_OUTPUT)
            .effect(EffectKind.WRITE)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> edit(workspace, invocation, context))
            .build();
    }

    public static Tool writeFile(CodeWorkspace workspace) {
        return Tool
            .builder("write_file")
            .description(
                    "Write one complete workspace-relative UTF-8 file. Use expectedSha256=absent to create a new "
                    + "file. Replacing an existing file requires its exact SHA-256 and complete content still present "
                    + "in the current model request from a full read or a successful complete write. Partial reads "
                    + "and search matches do not authorize replacement. Prefer edit_file for ordinary targeted "
                    + "edits and apply_patch for lifecycle or truly atomic multi-file changes. Missing parent "
                    + "directories are created transactionally.")
            .inputSchema(WRITE_FILE_INPUT)
            .outputSchema(PATCH_OUTPUT)
            .effect(EffectKind.WRITE)
            .timeout(Duration.ofSeconds(30))
            .synchronous((invocation, context) -> write(workspace, invocation, context))
            .build();
    }

    private static ToolResult read(ReadWorkspace workspace, ToolInvocation invocation, ToolExecutionContext context) {
        try {
            workspace.requireOpen();
            checkActive(context, "Read");
            JsonNode input = CodeJson.object(invocation.input().raw());
            Map<String, Object> result = readOne(workspace, input, context);
            if (!Boolean.TRUE.equals(result.get("ok"))) {
                return ToolResult.failure(String.valueOf(result.get("errorCode")), String.valueOf(result.get("error")));
            }
            result.remove("ok");
            ToolResult completed = ToolResult.successJson(CodeJson.write(result));
            workspace.completed(invocation, completed, List.of(result));
            return completed;
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.read-rejected", safeMessage(invalid));
        }
    }

    private static ToolResult readFiles(ReadWorkspace workspace, ToolInvocation invocation,
            ToolExecutionContext context) {
        List<CompletableFuture<Map<String, Object>>> pending = new ArrayList<>(MAX_BATCH_READ_FILES);
        try {
            workspace.requireOpen();
            checkActive(context, "Read");
            JsonNode input = CodeJson.object(invocation.input().raw());
            JsonNode files = input.get("files");
            if (files == null || !files.isArray() || files.isEmpty() || files.size() > MAX_BATCH_READ_FILES) {
                throw new IllegalArgumentException("files must contain between 1 and 8 entries");
            }
            for (JsonNode file : files) {
                if (file == null || !file.isObject()) {
                    throw new IllegalArgumentException("each files entry must be an object");
                }
            }
            for (JsonNode file : files) {
                pending.add(CompletableFuture.supplyAsync(() -> readOne(workspace, file, context), BATCH_READ_EXECUTOR));
            }
            List<Map<String, Object>> results = new ArrayList<>(files.size());
            List<String> omittedPaths = new ArrayList<>();
            boolean truncated = false;
            int bytes = 0;
            AgentCancellationException cancelled = null;
            for (CompletableFuture<Map<String, Object>> future : pending) {
                Map<String, Object> result;
                try {
                    result = awaitRead(future);
                    if (cancelled == null) {
                        checkActive(context, "Read");
                    }
                } catch (AgentCancellationException cancellation) {
                    // Drain every admitted read before settling the Tool. This
                    // preserves evidence visibility while retaining the
                    // cancellation outcome instead of misreporting failure.
                    cancelled = cancellation;
                    continue;
                }
                String encoded = CodeJson.write(result);
                if (truncated || bytes + encoded.getBytes(StandardCharsets.UTF_8).length > MAX_BATCH_READ_OUTPUT_BYTES) {
                    truncated = true;
                    omittedPaths.add(requestedPath(result));
                    // Still join every task: a Tool result is settled only
                    // after all admitted reads have finished and their
                    // evidence updates are visible.
                    continue;
                }
                bytes += encoded.getBytes(StandardCharsets.UTF_8).length;
                results.add(result);
            }
            if (cancelled != null) {
                throw cancelled;
            }
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("filesRequested", files.size());
            output.put("filesReturned", results.size());
            output.put("filesOmitted", omittedPaths.size());
            output.put("omittedPaths", omittedPaths);
            output.put("truncated", truncated);
            output.put("truncationReasons", truncated ? List.of("OUTPUT_LIMIT") : List.of());
            output.put("files", results);
            ToolResult completed = ToolResult.successJson(CodeJson.write(output));
            workspace.completed(invocation, completed, results);
            return completed;
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.read-files-rejected", safeMessage(invalid));
        } catch (RuntimeException failure) {
            return ToolResult.failure("code.read-files-failed", safeMessage(failure));
        } finally {
            // The caller owns the workspace until every admitted reader settles, including deadline/failure exits.
            for (CompletableFuture<Map<String, Object>> future : pending) {
                try {
                    future.join();
                } catch (CompletionException | java.util.concurrent.CancellationException ignored) {
                    // Preserve the original outcome; completion here proves only that this reader has settled.
                }
            }
        }
    }

    private static Map<String, Object> awaitRead(CompletableFuture<Map<String, Object>> future) {
        try {
            return future.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof AgentCancellationException cancelled) {
                throw cancelled;
            }
            throw failure;
        }
    }

    private static String requestedPath(Map<String, Object> result) {
        Object path = result.get("path");
        return path instanceof String text ? text : "";
    }

    private static Map<String, Object> readOne(ReadWorkspace workspace, JsonNode input, ToolExecutionContext context) {
        String requested = "";
        try {
            requested = CodeJson.requiredText(input, "path", 4_096);
            int startLine = CodeJson.optionalInt(input, "startLine", 1, 1, Integer.MAX_VALUE);
            int maxLines = CodeJson.optionalInt(input, "maxLines", 200, 1, 1_000);
            int maxBytes = CodeJson.optionalInt(input, "maxBytes", 64 * 1_024, 1, MAX_READ_BYTES);
            Path file = workspace.paths().existingFile(requested);
            rejectArtifact(workspace, file);
            TextFile text = readText(file);
            checkActive(context, "Read");
            String relative = workspace.paths().relative(file);
            Window window = window(text.content(), startLine, maxLines, maxBytes);
            LineEndingFacts lineEndings = lineEndingFacts(text.content());
            workspace.observed(relative, text.sha256());
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("path", relative);
            result.put("ok", true);
            result.put("sha256", text.sha256());
            result.put("encoding", "UTF-8");
            result.put("lineEnding", lineEndings.kind());
            result.put("mixedLineEndings", lineEndings.mixed());
            result.put("endsWithLineEnding", lineEndings.terminal());
            result.put("startLine", window.startLine());
            result.put("endLine", window.endLine());
            result.put("totalLines", window.totalLines());
            result.put("truncated", window.truncated());
            result.put("partialEndLine", window.partialEndLine());
            result.put("content", window.content());
            return result;
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (IllegalArgumentException | CharacterCodingException invalid) {
            return batchReadFailure(requested, "code.read-rejected", invalid);
        } catch (IOException failure) {
            return batchReadFailure(requested, "code.read-io-failed", failure);
        }
    }

    private static Map<String, Object> batchReadFailure(String path, String code, Exception cause) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", path);
        result.put("ok", false);
        result.put("errorCode", code);
        result.put("error", safeMessage(cause));
        return result;
    }

    private static final class BatchReadThreadFactory implements ThreadFactory {
        private int sequence;

        @Override
        public synchronized Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "longo-code-read-" + ++sequence);
            thread.setDaemon(true);
            return thread;
        }
    }

    private static ToolResult search(ReadWorkspace workspace, ToolInvocation invocation, ToolExecutionContext context) {
        try {
            workspace.requireOpen();
            context.cancellationToken().throwIfCancellationRequested();
            JsonNode input = CodeJson.object(invocation.input().raw());
            String query = CodeJson.requiredText(input, "query", 4_096);
            if (query.indexOf('\n') >= 0 || query.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("Search query must not contain a line break");
            }
            boolean regex = input.has("regex") && input.get("regex").booleanValue();
            String requestedPath = optionalRootPath(input);
            String glob = input.has("glob") ? CodeJson.requiredText(input, "glob", 1_024) : "**";
            int maximum = CodeJson.optionalInt(input, "maxResults", 100, 1, MAX_SEARCH_MATCHES);
            Path target = workspace.paths().existingFileOrDirectory(requestedPath);
            rejectArtifact(workspace, target);
            boolean singleFile = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS);
            Path directory = singleFile ? target.getParent() : target;
            Pattern pattern = regex ? compileRegex(query) : null;
            SearchReport report = new SearchReport();
            WorkspaceIgnoreSnapshot ignore = WorkspaceIgnoreSnapshot.open(workspace.paths().root(), target);
            List<Path> candidates;
            if (singleFile) {
                report.filesConsidered = 1;
                candidates = compileGlob(glob).matches(target.getFileName()) ? List.of(target) : List.of();
                if (candidates.isEmpty()) {
                    report.filteredFiles++;
                }
            } else {
                candidates = candidateFiles(workspace, directory, glob, ignore, context, report);
            }
            List<Map<String, Object>> matches = new ArrayList<>();
            int outputBytes = 0;
            for (Path candidate : candidates) {
                if (!searchActive(context, report)) {
                    break;
                }
                TextFile text;
                try {
                    text = readText(candidate);
                } catch (TextFileRejectedException rejected) {
                    report.skip(rejected.reason());
                    continue;
                } catch (CharacterCodingException invalidUtf8) {
                    report.skip(SearchSkip.INVALID_UTF8);
                    continue;
                } catch (IOException unreadable) {
                    report.skip(SearchSkip.UNREADABLE);
                    continue;
                }
                report.filesSearched++;
                String relative = workspace.paths().relative(candidate);
                int line = 1;
                int lineStart = 0;
                int index = 0;
                while (index < text.content().length()) {
                    int breakLength = lineBreakLength(text.content(), index);
                    if (breakLength == 0) {
                        index++;
                        continue;
                    }
                    outputBytes = collectMatch(query, pattern, relative, text, line,
                            text.content().substring(lineStart, index), maximum, outputBytes, matches, report, workspace);
                    if (!searchActive(context, report)) {
                        break;
                    }
                    index += breakLength;
                    lineStart = index;
                    line++;
                }
                if (!report.timeout) {
                    outputBytes = collectMatch(query, pattern, relative, text, line, text
                                .content()
                                .substring(lineStart), maximum, outputBytes, matches, report, workspace);
                }
                if (report.timeout) {
                    break;
                }
            }
            Map<String, Object> ignoreFacts = ignore.facts();
            if ("PARTIAL".equals(ignoreFacts.get("coverage"))) {
                report.partial("IGNORE_POLICY_PARTIAL");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("query", query);
            result.put("engine", regex ? "re2j" : "java");
            String root = workspace.paths().relative(target);
            result.put("roots", List.of(root.isEmpty() ? "." : root));
            result.put("coverage", report.coverage());
            result.put("ignore", ignoreFacts);
            result.put("filesConsidered", report.filesConsidered);
            result.put("filesSearched", report.filesSearched);
            result.put("filteredFiles", report.filteredFiles);
            result.put("ignoredPaths", report.ignoredPaths);
            result.put("skippedFiles", report.skippedFiles());
            result.put("binaryFiles", report.binaryFiles);
            result.put("oversizedFiles", report.oversizedFiles);
            result.put("invalidUtf8Files", report.invalidUtf8Files);
            result.put("unreadableFiles", report.unreadableFiles);
            result.put("matchesReturned", matches.size());
            result.put("matchesOmitted", report.matchesOmitted);
            Map<String, Integer> limits = new LinkedHashMap<>();
            limits.put("candidateFiles", MAX_SEARCH_CANDIDATES);
            limits.put("depth", MAX_SEARCH_DEPTH);
            limits.put("directoryEntries", MAX_SEARCH_DIRECTORY_ENTRIES);
            limits.put("fileBytes", MAX_FILE_BYTES);
            limits.put("matches", maximum);
            limits.put("outputBytes", MAX_SEARCH_OUTPUT_BYTES);
            result.put("limits", limits);
            result.put("timeout", report.timeout);
            result.put("truncated", report.truncated());
            result.put("truncationReasons", List.copyOf(report.reasons));
            result.put("matches", matches);
            return ToolResult.successJson(CodeJson.write(result));
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.search-rejected", safeMessage(invalid));
        } catch (IOException failure) {
            return ToolResult.failure("code.search-io-failed", safeMessage(failure));
        }
    }

    private static ToolResult list(ReadWorkspace workspace, ToolInvocation invocation, ToolExecutionContext context) {
        try {
            workspace.requireOpen();
            checkActive(context, "List");
            JsonNode input = CodeJson.object(invocation.input().raw());
            String requestedPath = optionalRootPath(input);
            boolean recursive = input.has("recursive") && input.get("recursive").booleanValue();
            String glob = input.has("glob") ? CodeJson.requiredText(input, "glob", 1_024) : recursive ? "**" : "*";
            String kind = input.has("kind") ? CodeJson.requiredText(input, "kind", 32) : "ALL";
            if (!Set.of("ALL", "FILES", "DIRECTORIES").contains(kind)) {
                throw new IllegalArgumentException("kind must be ALL, FILES or DIRECTORIES");
            }
            int maximumDepth = CodeJson.optionalInt(input, "maxDepth", recursive ? 32 : 1, 1, MAX_LIST_DEPTH);
            int maximumResults = CodeJson.optionalInt(input, "maxResults", 500, 1, MAX_LIST_RESULTS);
            Path directory = workspace.paths().existingDirectory(requestedPath);
            rejectArtifact(workspace, directory);
            GlobMatchers matchers = compileGlob(glob);
            ListReport report = new ListReport();
            WorkspaceIgnoreSnapshot ignore = WorkspaceIgnoreSnapshot.open(workspace.paths().root(), directory);
            List<Map<String, Object>> entries = new ArrayList<>();
            listDirectory(workspace, directory, directory, 0, recursive, maximumDepth, maximumResults, kind, matchers,
                    ignore, entries, report, context);
            Map<String, Object> ignoreFacts = ignore.facts();
            if ("PARTIAL".equals(ignoreFacts.get("coverage"))) {
                report.partial("IGNORE_POLICY_PARTIAL");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            String root = workspace.paths().relative(directory);
            result.put("root", root.isEmpty() ? "." : root);
            result.put("glob", glob);
            result.put("recursive", recursive);
            result.put("kind", kind);
            result.put("coverage", report.coverage());
            result.put("ignore", ignoreFacts);
            result.put("entriesVisited", report.entriesVisited);
            result.put("ignoredPaths", report.ignoredPaths);
            result.put("unreadablePaths", report.unreadablePaths);
            result.put("entriesReturned", entries.size());
            Map<String, Integer> limits = new LinkedHashMap<>();
            limits.put("depth", maximumDepth);
            limits.put("results", maximumResults);
            limits.put("directoryEntries", MAX_LIST_DIRECTORY_ENTRIES);
            limits.put("outputBytes", MAX_LIST_OUTPUT_BYTES);
            result.put("limits", limits);
            result.put("timeout", report.timeout);
            result.put("truncated", report.partial);
            result.put("truncationReasons", List.copyOf(report.reasons));
            result.put("entries", entries);
            return ToolResult.successJson(CodeJson.write(result));
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.list-rejected", safeMessage(invalid));
        } catch (IOException failure) {
            return ToolResult.failure("code.list-io-failed", safeMessage(failure));
        }
    }

    private static String optionalRootPath(JsonNode input) {
        if (!input.has("path")) {
            return ".";
        }
        JsonNode path = input.get("path");
        if (path.isString() && path.stringValue().isEmpty()) {
            return ".";
        }
        return CodeJson.requiredText(input, "path", 4_096);
    }

    private static ToolResult patch(CodeWorkspace workspace, ToolInvocation invocation, ToolExecutionContext context) {
        try {
            return applyPatches(workspace, invocation, context, parsePatch(CodeJson.object(invocation.input().raw())));
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.patch-rejected", safeMessage(invalid));
        }
    }

    private static ToolResult canonicalPatch(CodeWorkspace workspace, ToolInvocation invocation,
            ToolExecutionContext context) {
        try {
            workspace.requireOpen();
            checkActive(context, "Patch");
            return applyPatches(workspace, invocation, context,
                    canonicalRequests(workspace, CanonicalPatchParser.parse(invocation.input().raw())));
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.patch-rejected", safeMessage(invalid));
        } catch (IOException failure) {
            return ToolResult.failure("code.patch-preflight-failed", safeMessage(failure));
        }
    }

    private static List<PatchRequest> canonicalRequests(CodeWorkspace workspace,
            List<CanonicalPatchParser.Action> actions) throws IOException {
        List<PatchRequest> requests = new ArrayList<>(actions.size());
        for (CanonicalPatchParser.Action action : actions) {
            switch (action.type()) {
                case ADD -> requests.add(
                        new PatchRequest(PatchOperation.CREATE, action.path(), Optional.empty(), "absent",
                                action.content(), List.of(), true));
                case DELETE -> requests.add(
                        new PatchRequest(PatchOperation.DELETE, action.path(), Optional.empty(),
                                currentDigest(workspace, action.path()), Optional.empty(), List.of(), false));
                case UPDATE -> requests.add(canonicalUpdate(workspace, action));
            }
        }
        return List.copyOf(requests);
    }

    private static PatchRequest canonicalUpdate(CodeWorkspace workspace, CanonicalPatchParser.Action action)
            throws IOException {
        if (action.chunks().isEmpty()) {
            return new PatchRequest(PatchOperation.MOVE, action.path(), action.destination(),
                    currentDigest(workspace, action.path()), Optional.empty(), List.of(), false);
        }
        Path source = workspace.paths().existingFile(action.path());
        rejectArtifact(workspace, source);
        byte[] originalBytes = readFileBytes(source);
        String original = decodeUtf8(originalBytes);
        CanonicalPatchMaterializer.Document document = CanonicalPatchMaterializer.document(original);
        List<ExactTextReplacements.Edit> replacements = new ArrayList<>(action.chunks().size());
        int cursor = 0;
        for (CanonicalPatchParser.Chunk chunk : action.chunks()) {
            CanonicalPatchMaterializer.MaterializedChunk materialized =
                    CanonicalPatchMaterializer.materialize(action.path(), document, chunk, cursor);
            replacements.add(new ExactTextReplacements.Edit(materialized.oldText(), materialized.newText()));
            cursor = materialized.nextLine();
        }
        return new PatchRequest(PatchOperation.UPDATE, action.path(), action.destination(),
                CodeDigests.sha256(originalBytes),
                Optional.of(ExactTextReplacements.applyLiteral(action.path(), original, replacements)), List.of(), false);
    }

    private static String currentDigest(CodeWorkspace workspace, String path) throws IOException {
        Path source = workspace.paths().existingFile(path);
        rejectArtifact(workspace, source);
        return CodeDigests.sha256(readBoundedFileBytes(source));
    }

    private static ToolResult edit(CodeWorkspace workspace, ToolInvocation invocation, ToolExecutionContext context) {
        try {
            JsonNode input = CodeJson.object(invocation.input().raw());
            String path = CodeJson.requiredText(input, "path", 4_096);
            String oldText = CodeJson.requiredText(input, "oldText", 1_048_576);
            JsonNode newTextNode = input.get("newText");
            if (newTextNode == null || !newTextNode.isString() || newTextNode.stringValue().length() > 1_048_576) {
                throw new IllegalArgumentException("newText must be text up to 1048576 characters: " + path);
            }
            JsonNode expectedNode = input.get("expectedSha256");
            String expected =
                    expectedNode == null
                    ? ""
                    : CodeJson.requiredText(input, "expectedSha256", 64).toLowerCase(Locale.ROOT);
            if (!expected.isEmpty() && !expected.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid expectedSha256 for " + path);
            }
            PatchRequest request = new PatchRequest(PatchOperation.UPDATE, path, Optional.empty(), expected,
                    Optional.empty(), List.of(new ExactTextReplacements.Edit(oldText, newTextNode.stringValue())), false);
            return applyPatches(workspace, invocation, context, List.of(request));
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.edit-rejected", safeMessage(invalid));
        }
    }

    private static ToolResult write(CodeWorkspace workspace, ToolInvocation invocation, ToolExecutionContext context) {
        try {
            JsonNode input = CodeJson.object(invocation.input().raw());
            String path = CodeJson.requiredText(input, "path", 4_096);
            String expected = CodeJson.requiredText(input, "expectedSha256", 64).toLowerCase(Locale.ROOT);
            JsonNode contentNode = input.get("content");
            if (contentNode == null || !contentNode.isString() || contentNode.stringValue().length() > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("content must be text up to " + MAX_FILE_BYTES + " characters");
            }
            String content = contentNode.stringValue();
            PatchOperation operation;
            if (expected.equals("absent")) {
                operation = PatchOperation.CREATE;
            } else if (expected.matches("[a-f0-9]{64}")) {
                operation = PatchOperation.UPDATE;
            } else {
                throw new IllegalArgumentException("Invalid expectedSha256 for " + path);
            }
            PatchRequest request =
                    new PatchRequest(operation, path, Optional.empty(), expected, Optional.of(content), List.of(), true);
            return applyPatches(workspace, invocation, context, List.of(request));
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("code.write-rejected", safeMessage(invalid));
        }
    }

    /**
     * Restores digest-bound original images from an authoritative Host checkpoint in one
     * journaled transaction. This Java entry point is never registered as a model tool.
     */
    public static ToolResult restoreCheckpoint(CodeWorkspace workspace, ToolInvocation invocation,
            ToolExecutionContext context, CodeDeliveryRecoveryState checkpoint) {
        if (!checkpoint.hasRestorationProof()) {
            return ToolResult.failure("code.patch-rejected", "Task ownership or file metadata is unavailable");
        }
        if (checkpoint.originalFiles().size() > MAX_PATCH_FILES) {
            return ToolResult.failure("code.patch-rejected", "Too many paths in restoration checkpoint");
        }
        List<PatchRequest> requests = new ArrayList<>(checkpoint.originalFiles().size());
        for (String path : checkpoint.originalFiles().keySet().stream().sorted().toList()) {
            String original = checkpoint.originalFiles().get(path);
            String expected = checkpoint.expectedFiles().get(path);
            if (original.equals("absent")) {
                requests.add(new PatchRequest(PatchOperation.DELETE, path, Optional.empty(), expected,
                        Optional.empty(), List.of(), false));
                continue;
            }
            // CodeDeliveryRecoveryState binds each retained UTF-8 text to its original digest.
            // Files without that optional image cannot be restored from the checkpoint.
            String image = checkpoint.originalDisplayTexts().get(path);
            boolean create = expected.equals("absent");
            if (image == null || (!create && image.length() > 1_048_576)) {
                return ToolResult.failure("code.patch-rejected", "Bounded original text is unavailable: " + path);
            }
            requests.add(new PatchRequest(create ? PatchOperation.CREATE : PatchOperation.UPDATE, path,
                    Optional.empty(), expected, Optional.of(image), List.of(), false));
        }
        return applyPatches(workspace, invocation, context, requests, checkpoint);
    }

    private static ToolResult applyPatches(CodeWorkspace workspace, ToolInvocation invocation,
            ToolExecutionContext context, List<PatchRequest> requests) {
        return applyPatches(workspace, invocation, context, requests, null);
    }

    private static ToolResult applyPatches(CodeWorkspace workspace, ToolInvocation invocation,
            ToolExecutionContext context, List<PatchRequest> requests, CodeDeliveryRecoveryState restoration) {
        synchronized (workspace.mutationLock()) {
            try {
                workspace.requireMutationOpen();
                if (workspace.readOnly()) {
                    return ToolResult.failure("code.execution-profile-denied",
                            "The READ_ONLY execution profile does not allow file changes");
                }
                if (workspace.hasUnknownRecovery()) {
                    return ToolResult.unknown("code.patch-recovery-unresolved",
                            "An earlier patch has UNKNOWN recovery state; writes remain blocked");
                }
                checkActive(context, "Patch");
                PreparedTransaction prepared = preparePatches(workspace, invocation, requests, context, restoration);
                final PatchJournal.Operation operation;
                try {
                    operation = workspace
                        .patchJournal()
                        .begin(invocation, journalSeeds(prepared.states()),
                                prepared.directories().stream().map(workspace.paths()::relative).toList());
                } catch (IOException journalFailure) {
                    deleteTemps(prepared.states());
                    return ToolResult.failure("code.patch-journal-unavailable",
                            "Patch was not dispatched because its journal could not be created: " + safeMessage(
                                    journalFailure));
                }
                try {
                    verifyPreconditions(prepared);
                    commit(prepared, context, operation, workspace.faults());
                    checkActive(context, "Patch");
                    operation.verifying();
                    verifyCommitted(prepared);
                    operation.completed();
                } catch (AgentCancellationException cancelled) {
                    boolean rolledBack = rollbackWithJournal(prepared, operation);
                    deleteTemps(prepared.states());
                    if (!rolledBack) {
                        return ToolResult.unknown("code.patch-cancelled-outcome-unknown",
                                "Patch cancellation raced a write and rollback could not be" + " proven");
                    }
                    throw cancelled;
                } catch (Exception failure) {
                    boolean rolledBack = rollbackWithJournal(prepared, operation);
                    deleteTemps(prepared.states());
                    if (!rolledBack) {
                        return ToolResult.unknown("code.patch-outcome-unknown",
                                "Patch failed and rollback could not be proven: " + safeMessage(failure));
                    }
                    return ToolResult.failure("code.patch-not-applied", "Patch was not applied: " + safeMessage(failure));
                }
                deleteTemps(prepared.states());
                List<Map<String, Object>> changes = new ArrayList<>();
                List<String> changedPaths = new ArrayList<>();
                for (PreparedPatch patch : prepared.states()) {
                    workspace.evidence().committedPatch(patch.relativePath(), patch.oldSha256(), patch.newSha256());
                }
                for (PreparedChange file : prepared.changes()) {
                    Map<String, Object> change = new LinkedHashMap<>();
                    change.put("path", file.path());
                    if (file.destination().isPresent()) {
                        change.put("destination", file.destination().orElseThrow());
                    }
                    change.put("operation", file.operation().wireName());
                    change.put("oldSha256", file.oldSha256());
                    change.put("newSha256", file.newSha256());
                    change.put("bytes", file.bytes());
                    changes.add(change);
                    changedPaths.add(file.path());
                    workspace
                        .evidence()
                        .changed(file.path(),
                                file.operation() == PatchOperation.MOVE || file.operation() == PatchOperation.DELETE ? "a"
                                + "bsent" : file.newSha256());
                    if (file.destination().isPresent()) {
                        String destination = file.destination().orElseThrow();
                        changedPaths.add(destination);
                        workspace.evidence().changed(destination, file.newSha256());
                    }
                }
                try {
                    workspace.checkpointDeliveryRecovery();
                } catch (RuntimeException checkpointFailure) {
                    return ToolResult.unknown("code.delivery-checkpoint-failed",
                            "Patch effects were committed, but restart-safe delivery evidence could not be "
                            + "published: " + safeMessage(checkpointFailure));
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("changedPaths", changedPaths);
                result.put("changes", changes);
                result.put("failureModel", "rollback-or-unknown");
                result.put("crashAtomic", false);
                ToolResult completed = ToolResult.successJson(CodeJson.write(result));
                List<WorkspaceMutationEvidence.FileVersion> authored = new ArrayList<>();
                for (int index = 0; index < requests.size(); index++) {
                    if (requests.get(index).completeContentAuthored()) {
                        PreparedChange change = prepared.changes().get(index);
                        authored.add(new WorkspaceMutationEvidence.FileVersion(change.path(), change.newSha256()));
                    }
                }
                workspace.mutationEvidence().authored(invocation, completed, authored);
                return completed;
            } catch (AgentCancellationException cancelled) {
                throw cancelled;
            } catch (FullReplacementEvidenceRequired missing) {
                return ToolResult.failure("code.full-replacement-evidence-required", missing.getMessage());
            } catch (IllegalArgumentException | CharacterCodingException invalid) {
                return ToolResult.failure("code.patch-rejected", safeMessage(invalid));
            } catch (IOException failure) {
                return ToolResult.failure("code.patch-preflight-failed", safeMessage(failure));
            }
        }
    }

    private static List<PatchRequest> parsePatch(JsonNode input) {
        JsonNode files = input.get("files");
        if (files == null || !files.isArray() || files.isEmpty() || files.size() > MAX_PATCH_FILES) {
            throw new IllegalArgumentException("files must contain 1-" + MAX_PATCH_FILES + " entries");
        }
        List<PatchRequest> result = new ArrayList<>(files.size());
        for (JsonNode file : files) {
            String path = CodeJson.requiredText(file, "path", 4_096);
            JsonNode expectedNode = file.get("expectedSha256");
            String expected =
                    expectedNode == null
                    ? ""
                    : CodeJson.requiredText(file, "expectedSha256", 64).toLowerCase(Locale.ROOT);
            JsonNode operationNode = file.get("operation");
            PatchOperation operation;
            if (operationNode == null) {
                operation = expected.equals("absent") ? PatchOperation.CREATE : PatchOperation.UPDATE;
            } else if (operationNode.isString()) {
                operation = PatchOperation.parse(operationNode.stringValue());
            } else {
                throw new IllegalArgumentException("operation must be text: " + path);
            }
            if (operation == PatchOperation.CREATE) {
                if (!expected.equals("absent")) {
                    throw new IllegalArgumentException("Create requires expectedSha256=absent: " + path);
                }
                JsonNode content = file.get("content");
                if (content == null || !content.isString() || content.stringValue().length() > MAX_FILE_BYTES
                        || file.has("replacements") || file.has("destination")) {
                    throw new IllegalArgumentException("New files require bounded content and no replacements: " + path);
                }
                result.add(
                        new PatchRequest(operation, path, Optional.empty(), expected, Optional.of(content.stringValue()),
                                List.of(), true));
                continue;
            }
            if (operation != PatchOperation.UPDATE && !expected.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid expectedSha256 for " + path);
            }
            if (operation == PatchOperation.DELETE) {
                if (file.has("content") || file.has("replacements") || file.has("destination")) {
                    throw new IllegalArgumentException("Delete requires only path and expectedSha256: " + path);
                }
                result.add(new PatchRequest(operation, path, Optional.empty(), expected, Optional.empty(), List.of(), false));
                continue;
            }
            if (operation == PatchOperation.MOVE) {
                if (file.has("content") || file.has("replacements")) {
                    throw new IllegalArgumentException("Move does not accept content or replacements: " + path);
                }
                String destination = CodeJson.requiredText(file, "destination", 4_096);
                result.add(
                        new PatchRequest(operation, path, Optional.of(destination), expected, Optional.empty(),
                                List.of(), false));
                continue;
            }
            JsonNode replacements = file.get("replacements");
            if (replacements == null || !replacements.isArray() || replacements.isEmpty() || replacements.size() > 128
                    || file.has("content") || file.has("destination")) {
                throw new IllegalArgumentException("Existing files require replacements and no content: " + path);
            }
            List<ExactTextReplacements.Edit> edits = new ArrayList<>(replacements.size());
            for (JsonNode replacement : replacements) {
                JsonNode newText = replacement.get("newText");
                edits.add(
                        new ExactTextReplacements.Edit(CodeJson.requiredText(replacement, "oldText", 1_048_576),
                                newText != null && newText.isString() && newText.stringValue().length() <= 1_048_576
                                ? newText.stringValue()
                                : throwInvalidNewText(path)));
            }
            result.add(
                    new PatchRequest(operation, path, Optional.empty(), expected, Optional.empty(), List.copyOf(edits), false));
        }
        return List.copyOf(result);
    }

    private static String throwInvalidNewText(String path) {
        throw new IllegalArgumentException("Replacement newText must be text: " + path);
    }

    private static PreparedTransaction preparePatches(CodeWorkspace workspace, ToolInvocation invocation,
            List<PatchRequest> requests, ToolExecutionContext context, CodeDeliveryRecoveryState restoration)
            throws IOException, CharacterCodingException {
        List<PreparedPatch> states = new ArrayList<>(requests.size() * 2);
        List<PreparedChange> changes = new ArrayList<>(requests.size());
        Set<Path> missingDirectories = new LinkedHashSet<>();
        Set<Path> targets = new HashSet<>();
        try {
            for (PatchRequest request : requests) {
                checkActive(context, "Patch");
                if (request.operation() == PatchOperation.CREATE) {
                    Path target = workspace.paths().newFileWithParents(request.path());
                    addTarget(workspace, targets, target, false, request.path());
                    collectMissingDirectories(target, missingDirectories);
                    byte[] replacement = encodeUtf8(request.content().orElseThrow());
                    requireTextBytes(replacement);
                    String newSha = CodeDigests.sha256(replacement);
                    String mode = restoration == null ? "UNSUPPORTED" : restoration.originalModes().get(request.path());
                    Path temp = stage(target, replacement, mode.equals("UNSUPPORTED")
                            ? Set.of() : PosixFilePermissions.fromString(mode));
                    states.add(PreparedPatch.create(target, workspace.paths().relative(target), replacement, newSha,
                            temp, permissions(temp)));
                    changes.add(
                            new PreparedChange(request.operation(), workspace.paths().relative(target), Optional.empty(),
                                    "absent", newSha, replacement.length));
                    continue;
                }

                Path source = workspace.paths().existingFile(request.path());
                addTarget(workspace, targets, source, true, request.path());
                byte[] original =
                        request.operation() == PatchOperation.DELETE
                        ? readBoundedFileBytes(source)
                        : readFileBytes(source);
                String oldSha = CodeDigests.sha256(original);
                if (!request.expectedSha256().isEmpty() && !oldSha.equals(request.expectedSha256())) {
                    throw new IllegalArgumentException(
                            "SHA-256 precondition failed for " + request.path() + ": expected "
                            + request.expectedSha256() + " but found " + oldSha);
                }
                Set<PosixFilePermission> sourcePermissions = permissions(source);
                if (restoration != null) {
                    String mode = restoration.expectedModes().get(request.path());
                    if ((!mode.equals("UNSUPPORTED") && !PosixFilePermissions.toString(sourcePermissions).equals(mode))
                            || (request.operation() == PatchOperation.UPDATE
                                && !mode.equals(restoration.originalModes().get(request.path())))) {
                        throw new IllegalArgumentException("Restoration mode changed for " + request.path());
                    }
                }
                String sourceRelative = workspace.paths().relative(source);
                if (request.operation() == PatchOperation.DELETE) {
                    states.add(PreparedPatch.delete(source, sourceRelative, original, oldSha, sourcePermissions));
                    changes.add(
                            new PreparedChange(request.operation(), sourceRelative, Optional.empty(), oldSha, "absent",
                                    0));
                    continue;
                }
                if (request.operation() == PatchOperation.MOVE) {
                    Path destination = workspace.paths().newFileWithParents(request.destination().orElseThrow());
                    addTarget(workspace, targets, destination, false, request.destination().orElseThrow());
                    collectMissingDirectories(destination, missingDirectories);
                    String destinationRelative = workspace.paths().relative(destination);
                    Path temp = stage(destination, original, sourcePermissions);
                    // Destination first means a crash never leaves the only verified copy deleted.
                    states.add(PreparedPatch.create(destination, destinationRelative, original, oldSha, temp,
                            sourcePermissions));
                    states.add(PreparedPatch.delete(source, sourceRelative, original, oldSha, sourcePermissions));
                    changes.add(
                            new PreparedChange(request.operation(), sourceRelative, Optional.of(destinationRelative),
                                    oldSha, oldSha, original.length));
                    continue;
                }

                if (request.completeContentAuthored()
                        && !workspace.mutationEvidence().permits(invocation, sourceRelative, oldSha)) {
                    throw new FullReplacementEvidenceRequired(sourceRelative);
                }
                byte[] replacement = encodeUtf8(request.content().isPresent()
                        ? request.content().orElseThrow()
                        : ExactTextReplacements.apply(request.path(), decodeUtf8(original), request.replacements()));
                requireTextBytes(replacement);
                if (Arrays.equals(original, replacement)) {
                    throw new IllegalArgumentException("Patch makes no change: " + request.path());
                }
                String newSha = CodeDigests.sha256(replacement);
                if (request.destination().isPresent()) {
                    Path destination = workspace.paths().newFileWithParents(request.destination().orElseThrow());
                    addTarget(workspace, targets, destination, false, request.destination().orElseThrow());
                    collectMissingDirectories(destination, missingDirectories);
                    String destinationRelative = workspace.paths().relative(destination);
                    Path temp = stage(destination, replacement, sourcePermissions);
                    states.add(PreparedPatch.create(destination, destinationRelative, replacement, newSha, temp,
                            sourcePermissions));
                    states.add(PreparedPatch.delete(source, sourceRelative, original, oldSha, sourcePermissions));
                    changes.add(
                            new PreparedChange(PatchOperation.MOVE, sourceRelative, Optional.of(destinationRelative),
                                    oldSha, newSha, replacement.length));
                    continue;
                }
                Path temp = stage(source, replacement, sourcePermissions);
                states.add(PreparedPatch.update(source, sourceRelative, original, replacement, oldSha, newSha, temp,
                        sourcePermissions));
                changes.add(
                        new PreparedChange(request.operation(), sourceRelative, Optional.empty(), oldSha, newSha,
                                replacement.length));
            }
            for (Path directory : missingDirectories) {
                if (targets.contains(directory.toAbsolutePath().normalize())) {
                    throw new IllegalArgumentException(
                            "A patch file is also required as a parent directory: " + workspace
                                .paths()
                                .relative(directory));
                }
            }
            if (missingDirectories.size() > MAX_PATCH_DIRECTORIES) {
                throw new IllegalArgumentException(
                        "Patch requires more than " + MAX_PATCH_DIRECTORIES + " new parent directories");
            }
            List<Path> directories = new ArrayList<>(missingDirectories);
            directories.sort(Comparator
                .comparingInt(Path::getNameCount)
                .thenComparing(path -> workspace.paths().relative(path)));
            return new PreparedTransaction(states, List.copyOf(changes), List.copyOf(directories), new ArrayList<>());
        } catch (RuntimeException | IOException failure) {
            deleteTemps(states);
            throw failure;
        }
    }

    private static void addTarget(CodeWorkspace workspace, Set<Path> targets, Path target, boolean existing,
            String supplied) throws IOException {
        rejectArtifact(workspace, target);
        if (!WorkspacePaths.canPublishChangePath(workspace.paths().relative(target))) {
            throw new IllegalArgumentException("Mutation path must be a portable workspace-relative path");
        }
        Path identity = existing ? target.toRealPath() : target.toAbsolutePath().normalize();
        if (!targets.add(identity)) {
            throw new IllegalArgumentException("Patch paths resolve to the same file: " + supplied);
        }
    }

    private static void collectMissingDirectories(Path target, Set<Path> result) {
        Path current = target.getParent();
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            result.add(current);
            current = current.getParent();
        }
    }

    private static Set<PosixFilePermission> permissions(Path target) throws IOException {
        try {
            return Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException ignored) {
            return Set.of();
        }
    }

    private static Path stage(Path target, byte[] content, Set<PosixFilePermission> permissions) throws IOException {
        Path stagingDirectory = target.getParent();
        while (!Files.exists(stagingDirectory, LinkOption.NOFOLLOW_LINKS)) {
            stagingDirectory = stagingDirectory.getParent();
        }
        if (!Files.isDirectory(stagingDirectory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(stagingDirectory)) {
            throw new IOException("Patch staging parent is not a real directory: " + target);
        }
        Path temp = Files.createTempFile(stagingDirectory, ".longo-patch-", ".tmp");
        boolean complete = false;
        try {
            Files.write(temp, content);
            if (!permissions.isEmpty()) {
                try {
                    Files.setPosixFilePermissions(temp, permissions);
                } catch (UnsupportedOperationException ignored) {
                    // Preserve permissions where the filesystem supports them.
                }
            }
            complete = true;
            return temp;
        } finally {
            if (!complete) {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static void verifyPreconditions(PreparedTransaction prepared) throws IOException {
        for (PreparedPatch file : prepared.states()) {
            verifyPrecondition(file);
        }
        for (Path directory : prepared.directories()) {
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("New parent directory appeared before patch write: " + directory);
            }
        }
    }

    private static void verifyPrecondition(PreparedPatch file) throws IOException {
        if (!matches(file.target(), file.oldSha256(), file.oldPermissions())) {
            throw new IOException("File image changed before patch write: " + file.relativePath());
        }
    }

    private static void commit(PreparedTransaction prepared, ToolExecutionContext context,
            PatchJournal.Operation operation, FaultInjector faults) throws IOException {
        for (int index = 0; index < prepared.directories().size(); index++) {
            checkActive(context, "Patch");
            Path directory = prepared.directories().get(index);
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("New parent directory appeared: " + directory);
            }
            Files.createDirectory(directory);
            CreatedDirectory created = new CreatedDirectory(directory, index);
            prepared.createdDirectories().add(created);
            operation.claimDirectory(index);
            faults.hit(FaultPoint.PATCH_AFTER_DIRECTORY, index);
            operation.directoryCommitted(index);
        }
        for (int index = 0; index < prepared.states().size(); index++) {
            checkActive(context, "Patch");
            PreparedPatch file = prepared.states().get(index);
            verifyPrecondition(file);
            if (file.newSha256().equals("absent")) {
                Files.delete(file.target());
            } else if (file.oldSha256().equals("absent")) {
                moveNew(file.temp().orElseThrow(), file.target());
            } else {
                move(file.temp().orElseThrow(), file.target());
            }
            prepared.states().set(index, file.committedCopy());
            faults.hit(FaultPoint.PATCH_AFTER_MOVE, index);
            operation.fileCommitted(index);
        }
    }

    private static List<PatchJournal.FileSeed> journalSeeds(List<PreparedPatch> prepared) {
        List<PatchJournal.FileSeed> result = new ArrayList<>(prepared.size());
        for (PreparedPatch file : prepared) {
            result.add(
                    new PatchJournal.FileSeed(file.relativePath(), file.originalBytes(), file.oldSha256(),
                            file.newSha256(), file.temp(), file.oldPermissions(), file.newPermissions()));
        }
        return List.copyOf(result);
    }

    private static boolean rollbackWithJournal(PreparedTransaction prepared, PatchJournal.Operation operation) {
        try {
            operation.rollbackStarted();
        } catch (IOException ignored) {
            // Complete workspace images, not a successful journal write, decide proof.
        }
        boolean proven = rollback(prepared, operation);
        if (proven) {
            try {
                operation.rolledBack();
            } catch (IOException ignored) {
                // Reopen recovery will observe every original image and close the journal.
            }
        } else {
            operation.unknown("in-process rollback could not be proven");
        }
        return proven;
    }

    private static void verifyCommitted(PreparedTransaction prepared) throws IOException {
        for (PreparedPatch file : prepared.states()) {
            if (!file.committed() || !matches(file.target(), file.newSha256(), file.newPermissions())) {
                throw new IOException("Committed patch could not be verified: " + file.relativePath());
            }
        }
        for (Path directory : prepared.directories()) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
                throw new IOException("Committed parent directory could not be verified: " + directory);
            }
        }
    }

    private static boolean rollback(PreparedTransaction prepared, PatchJournal.Operation operation) {
        // Any foreign file image prevents further rollback writes across the whole operation.
        if (!matchesPreparedImages(prepared)) return false;
        boolean proven = true;
        for (int index = prepared.states().size() - 1; index >= 0; index--) {
            PreparedPatch file = prepared.states().get(index);
            if (!file.committed()) {
                continue;
            }
            try {
                if (!matches(file.target(), file.newSha256(), file.newPermissions())) {
                    proven = false;
                    continue;
                }
                if (!file.oldSha256().equals("absent")) {
                    Path rollback = stage(file.target(), file.originalBytes(), file.oldPermissions());
                    try {
                        if (file.newSha256().equals("absent")) {
                            moveNew(rollback, file.target());
                        } else {
                            move(rollback, file.target());
                        }
                    } finally {
                        Files.deleteIfExists(rollback);
                    }
                } else {
                    Files.delete(file.target());
                }
                prepared.states().set(index, file.uncommittedCopy());
            } catch (IOException failure) {
                proven = false;
            }
        }
        for (int index = prepared.createdDirectories().size() - 1; index >= 0; index--) {
            CreatedDirectory created = prepared.createdDirectories().get(index);
            Path directory = created.path();
            try {
                if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
                    proven = false;
                    continue;
                }
                operation.releaseDirectory(created.index());
                Files.delete(directory);
            } catch (IOException failure) {
                proven = false;
            }
        }
        return proven && matchesPreparedImages(prepared);
    }

    private static boolean matchesPreparedImages(PreparedTransaction prepared) {
        try {
            for (PreparedPatch file : prepared.states()) {
                if (!matches(file.target(), file.committed() ? file.newSha256() : file.oldSha256(),
                        file.committed() ? file.newPermissions() : file.oldPermissions())) return false;
            }
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    private static boolean matches(Path target, String sha256, Set<PosixFilePermission> expectedPermissions) throws IOException {
        if (sha256.equals("absent")) {
            return !Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        }
        return Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(target)
                && CodeDigests.sha256(readBoundedFileBytes(target)).equals(sha256)
                && permissions(target).equals(expectedPermissions);
    }

    private static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void moveNew(Path source, Path target) throws IOException {
        Files.move(source, target);
    }

    private static void deleteTemps(List<PreparedPatch> prepared) {
        for (PreparedPatch file : prepared) {
            try {
                if (file.temp().isPresent()) {
                    Files.deleteIfExists(file.temp().orElseThrow());
                }
            } catch (IOException ignored) {
                // A retained private temp file is safer than masking the outcome.
            }
        }
    }

    private static List<Path> candidateFiles(ReadWorkspace workspace, Path directory, String glob,
            WorkspaceIgnoreSnapshot ignore, ToolExecutionContext context, SearchReport report) throws IOException {
        GlobMatchers matchers = compileGlob(glob);
        Comparator<Path> globalOrder = Comparator.comparing(candidate -> workspace.paths().relative(candidate));
        PriorityQueue<Path> smallestFiles = new PriorityQueue<>(MAX_SEARCH_CANDIDATES, globalOrder.reversed());
        collectSearchCandidates(workspace, directory, directory, 0, matchers, globalOrder, smallestFiles, ignore,
                context, report);
        List<Path> files = new ArrayList<>(smallestFiles);
        files.sort(globalOrder);
        return List.copyOf(files);
    }

    private static boolean collectSearchCandidates(ReadWorkspace workspace, Path root, Path directory, int depth,
            GlobMatchers matchers, Comparator<Path> globalOrder, PriorityQueue<Path> smallestFiles,
            WorkspaceIgnoreSnapshot ignore, ToolExecutionContext context, SearchReport report) throws IOException {
        if (!searchActive(context, report)) {
            return true;
        }
        Comparator<Path> childOrder = Comparator.comparing(child -> child.getFileName().toString());
        PriorityQueue<Path> smallestChildren = new PriorityQueue<>(MAX_SEARCH_DIRECTORY_ENTRIES, childOrder.reversed());
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path child : stream) {
                if (!searchActive(context, report)) {
                    break;
                }
                if (smallestChildren.size() < MAX_SEARCH_DIRECTORY_ENTRIES) {
                    smallestChildren.add(child);
                } else {
                    report.partial("DIRECTORY_ENTRY_LIMIT");
                    if (childOrder.compare(child, smallestChildren.peek()) < 0) {
                        smallestChildren.poll();
                        smallestChildren.add(child);
                    }
                }
            }
        } catch (IOException unreadable) {
            if (depth == 0) {
                throw unreadable;
            }
            report.skip(SearchSkip.UNREADABLE);
            return false;
        }
        List<Path> children = new ArrayList<>(smallestChildren);
        children.sort(childOrder);
        for (Path child : children) {
            if (!searchActive(context, report)) {
                return true;
            }
            final BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException unreadable) {
                report.skip(SearchSkip.UNREADABLE);
                continue;
            }
            if (attributes.isSymbolicLink() || workspace.isArtifactPath(child)
                    || (!attributes.isDirectory() && !attributes.isRegularFile())) {
                report.ignoredPaths++;
                continue;
            }
            if (ignore.ignores(child, attributes.isDirectory())) {
                report.ignoredPaths++;
                continue;
            }
            if (attributes.isDirectory()) {
                if (ignoredSearchDirectory(child)) {
                    report.ignoredPaths++;
                    continue;
                }
                if (depth + 1 >= MAX_SEARCH_DEPTH) {
                    report.partial("DEPTH_LIMIT");
                    continue;
                }
                if (collectSearchCandidates(workspace, root, child, depth + 1, matchers, globalOrder, smallestFiles,
                        ignore.descend(child), context, report)) {
                    return true;
                }
                continue;
            }
            if (!matchers.matches(root.relativize(child))) {
                report.filteredFiles++;
                continue;
            }
            report.filesConsidered++;
            if (attributes.size() > MAX_FILE_BYTES) {
                report.skip(SearchSkip.OVERSIZED);
                continue;
            }
            if (smallestFiles.size() < MAX_SEARCH_CANDIDATES) {
                smallestFiles.add(child);
                continue;
            }
            report.partial("CANDIDATE_LIMIT");
            if (globalOrder.compare(child, smallestFiles.peek()) < 0) {
                smallestFiles.poll();
                smallestFiles.add(child);
            }
        }
        return false;
    }

    private static GlobMatchers compileGlob(String glob) {
        try {
            Pattern primary = WorkspaceGlob.compile(glob);
            Pattern rootFallback = glob.startsWith("**/") ? WorkspaceGlob.compile(glob.substring(3)) : null;
            boolean basenameFallback = glob.indexOf('/') < 0;
            return new GlobMatchers(primary, rootFallback, basenameFallback);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid glob: " + glob, invalid);
        }
    }

    private static boolean listDirectory(ReadWorkspace workspace, Path root, Path directory, int depth,
            boolean recursive, int maximumDepth, int maximumResults, String kind, GlobMatchers matchers,
            WorkspaceIgnoreSnapshot ignore, List<Map<String, Object>> entries, ListReport report,
            ToolExecutionContext context) throws IOException {
        if (!listActive(context, report)) {
            return true;
        }
        Comparator<Path> lexicalOrder = Comparator.comparing(child -> child.getFileName().toString());
        PriorityQueue<Path> smallestChildren = new PriorityQueue<>(MAX_LIST_DIRECTORY_ENTRIES, lexicalOrder.reversed());
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path child : stream) {
                if (!listActive(context, report)) {
                    break;
                }
                if (smallestChildren.size() < MAX_LIST_DIRECTORY_ENTRIES) {
                    smallestChildren.add(child);
                } else {
                    report.partial("DIRECTORY_ENTRY_LIMIT");
                    if (lexicalOrder.compare(child, smallestChildren.peek()) < 0) {
                        smallestChildren.poll();
                        smallestChildren.add(child);
                    }
                }
            }
        } catch (IOException unreadable) {
            if (depth == 0) {
                throw unreadable;
            }
            report.unreadable();
            return false;
        }
        List<Path> children = new ArrayList<>(smallestChildren);
        children.sort(lexicalOrder);
        for (Path child : children) {
            if (!listActive(context, report)) {
                return true;
            }
            final BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException unreadable) {
                report.unreadable();
                continue;
            }
            if (attributes.isSymbolicLink() || workspace.isArtifactPath(child)
                    || (!attributes.isDirectory() && !attributes.isRegularFile())) {
                report.ignoredPaths++;
                continue;
            }
            if (ignore.ignores(child, attributes.isDirectory())) {
                report.ignoredPaths++;
                continue;
            }
            if (attributes.isDirectory() && ignoredSearchDirectory(child)) {
                report.ignoredPaths++;
                continue;
            }
            report.entriesVisited++;
            Path relative = root.relativize(child);
            String type = attributes.isDirectory() ? "DIRECTORY" : "FILE";
            if (matchers.matches(relative) && matchesKind(kind, type)) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", workspace.paths().relative(child));
                entry.put("type", type);
                entry.put("sizeBytes", attributes.isRegularFile() ? attributes.size() : 0L);
                int encodedBytes = CodeJson.write(entry).getBytes(StandardCharsets.UTF_8).length;
                if (entries.size() >= maximumResults) {
                    report.partial("RESULT_LIMIT");
                    return true;
                }
                if (report.outputBytes + encodedBytes > MAX_LIST_OUTPUT_BYTES - 16_384) {
                    report.partial("OUTPUT_LIMIT");
                    return true;
                }
                entries.add(entry);
                report.outputBytes += encodedBytes;
            }
            if (attributes.isDirectory() && recursive) {
                int childDepth = depth + 1;
                if (childDepth >= maximumDepth) {
                    report.partial("DEPTH_LIMIT");
                    continue;
                }
                if (listDirectory(workspace, root, child, childDepth, true, maximumDepth, maximumResults, kind, matchers,
                        ignore.descend(child), entries, report, context)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesKind(String requested, String actual) {
        return requested.equals("ALL") || (requested.equals("FILES") && actual.equals("FILE"))
                || (requested.equals("DIRECTORIES") && actual.equals("DIRECTORY"));
    }

    private static boolean listActive(ToolExecutionContext context, ListReport report) {
        context.cancellationToken().throwIfCancellationRequested();
        if (Instant.now().isBefore(context.deadline())) {
            return true;
        }
        report.timeout = true;
        report.partial("TIMEOUT");
        return false;
    }

    private static boolean ignoredSearchDirectory(Path directory) {
        return WorkspaceReferenceService.ignoredDirectory(directory);
    }

    private static boolean searchActive(ToolExecutionContext context, SearchReport report) {
        context.cancellationToken().throwIfCancellationRequested();
        if (Instant.now().isBefore(context.deadline())) {
            return true;
        }
        report.timeout = true;
        report.partial("TIMEOUT");
        return false;
    }

    private static int collectMatch(String query, Pattern pattern, String relative, TextFile text, int lineNumber,
            String line, int maximum, int outputBytes, List<Map<String, Object>> matches, SearchReport report,
            ReadWorkspace workspace) {
        int start;
        int end;
        if (pattern != null) {
            Matcher matcher = pattern.matcher(line);
            if (!matcher.find()) {
                return outputBytes;
            }
            start = matcher.start();
            end = matcher.end();
        } else {
            start = line.indexOf(query);
            if (start < 0) {
                return outputBytes;
            }
            end = start + query.length();
        }
        if (matches.size() >= maximum) {
            report.matchesOmitted++;
            report.reasons.add("MATCH_LIMIT");
            return outputBytes;
        }
        Map<String, Object> match = new LinkedHashMap<>();
        match.put("path", relative);
        match.put("line", lineNumber);
        match.put("column", start + 1);
        match.put("snippet", matchSnippet(line, start, end, MAX_SNIPPET_CHARACTERS));
        match.put("sha256", text.sha256());
        int encodedBytes = CodeJson.write(match).getBytes(StandardCharsets.UTF_8).length;
        if (outputBytes + encodedBytes > MAX_SEARCH_OUTPUT_BYTES - 16_384) {
            report.matchesOmitted++;
            report.reasons.add("OUTPUT_LIMIT");
            return outputBytes;
        }
        matches.add(match);
        workspace.observed(relative, text.sha256());
        return outputBytes + encodedBytes;
    }

    private static Pattern compileRegex(String query) {
        try {
            return Pattern.compile(query);
        } catch (PatternSyntaxException invalid) {
            throw new IllegalArgumentException("Invalid or unsupported RE2 regular expression: " + invalid.getMessage(),
                    invalid);
        }
    }

    private static void rejectArtifact(CodeWorkspace workspace, Path path) {
        rejectArtifact(localRead(workspace), path);
    }

    private static void rejectArtifact(ReadWorkspace workspace, Path path) {
        if (workspace.isArtifactPath(path)) {
            throw new IllegalArgumentException("Code evidence artifacts are not model-accessible workspace files");
        }
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private static void checkActive(ToolExecutionContext context, String operation) {
        context.cancellationToken().throwIfCancellationRequested();
        if (!Instant.now().isBefore(context.deadline())) {
            throw new IllegalArgumentException(operation + " exceeded its deadline");
        }
    }

    private static final class SearchReport {
        private final Set<String> reasons = new LinkedHashSet<>();
        private int filesConsidered;
        private int filesSearched;
        private int filteredFiles;
        private int ignoredPaths;
        private int binaryFiles;
        private int oversizedFiles;
        private int invalidUtf8Files;
        private int unreadableFiles;
        private int matchesOmitted;
        private boolean partial;
        private boolean timeout;

        private void skip(SearchSkip reason) {
            switch (reason) {
                case BINARY -> binaryFiles++;
                case OVERSIZED -> oversizedFiles++;
                case INVALID_UTF8 -> invalidUtf8Files++;
                case UNREADABLE -> unreadableFiles++;
            }
            partial(reason.name() + "_FILE");
        }

        private void partial(String reason) {
            partial = true;
            reasons.add(reason);
        }

        private int skippedFiles() {
            return binaryFiles + oversizedFiles + invalidUtf8Files + unreadableFiles;
        }

        private String coverage() {
            return partial ? "PARTIAL" : "COMPLETE";
        }

        private boolean truncated() {
            return partial || matchesOmitted > 0;
        }
    }

    private record GlobMatchers(Pattern primary, Pattern rootFallback, boolean basenameFallback) {
        private boolean matches(Path relative) {
            String path = relative.toString().replace(relative.getFileSystem().getSeparator(), "/");
            return primary.matcher(path).matches()
                    || (rootFallback != null && rootFallback.matcher(path).matches())
                    || (basenameFallback && primary.matcher(relative.getFileName().toString()).matches());
        }
    }

    private static final class ListReport {
        private final Set<String> reasons = new LinkedHashSet<>();
        private int entriesVisited;
        private int ignoredPaths;
        private int unreadablePaths;
        private int outputBytes;
        private boolean partial;
        private boolean timeout;

        private void unreadable() {
            unreadablePaths++;
            partial("UNREADABLE_PATH");
        }

        private void partial(String reason) {
            partial = true;
            reasons.add(reason);
        }

        private String coverage() {
            return partial ? "PARTIAL" : "COMPLETE";
        }
    }

    private enum PatchOperation {
        CREATE,
        UPDATE,
        DELETE,
        MOVE;
        private static PatchOperation parse(String value) {
            try {
                return valueOf(value.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Unknown patch operation: " + value, invalid);
            }
        }

        private String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    // This origin bit is set only by our parsers; it is never a model-supplied permission.
    // Canonical exact patches materialize content on the host and must not be treated as full rewrites.
    private record PatchRequest(PatchOperation operation, String path, Optional<String> destination,
            String expectedSha256, Optional<String> content, List<ExactTextReplacements.Edit> replacements,
            boolean completeContentAuthored) {}

    private static final class FullReplacementEvidenceRequired extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private FullReplacementEvidenceRequired(String path) {
            super("Complete current content is required before replacing " + path
                    + ". Use a complete read_file/read_files result that remains in this model turn, "
                    + "or use edit_file for an exact targeted change.");
        }
    }

    private record PreparedPatch(Path target, String relativePath, byte[] originalBytes, byte[] newBytes,
            String oldSha256, String newSha256, Optional<Path> temp, Set<PosixFilePermission> oldPermissions,
            Set<PosixFilePermission> newPermissions, boolean committed) {
        private PreparedPatch {
            originalBytes = originalBytes.clone();
            newBytes = newBytes.clone();
            oldPermissions = Set.copyOf(oldPermissions);
            newPermissions = Set.copyOf(newPermissions);
        }

        @Override
        public byte[] originalBytes() {
            return originalBytes.clone();
        }

        @Override
        public byte[] newBytes() {
            return newBytes.clone();
        }

        private static PreparedPatch create(Path target, String relativePath, byte[] newBytes, String newSha256,
                Path temp, Set<PosixFilePermission> permissions) {
            return new PreparedPatch(target, relativePath, new byte[0], newBytes, "absent", newSha256, Optional.of(temp),
                    Set.of(), permissions, false);
        }

        private static PreparedPatch update(Path target, String relativePath, byte[] originalBytes, byte[] newBytes,
                String oldSha256, String newSha256, Path temp, Set<PosixFilePermission> permissions) {
            return new PreparedPatch(target, relativePath, originalBytes, newBytes, oldSha256, newSha256,
                    Optional.of(temp), permissions, permissions, false);
        }

        private static PreparedPatch delete(Path target, String relativePath, byte[] originalBytes, String oldSha256,
                Set<PosixFilePermission> permissions) {
            return new PreparedPatch(target, relativePath, originalBytes, new byte[0], oldSha256, "absent",
                    Optional.empty(), permissions, Set.of(), false);
        }

        private PreparedPatch committedCopy() {
            return new PreparedPatch(target, relativePath, originalBytes, newBytes, oldSha256, newSha256, temp,
                    oldPermissions, newPermissions, true);
        }

        private PreparedPatch uncommittedCopy() {
            return new PreparedPatch(target, relativePath, originalBytes, newBytes, oldSha256, newSha256, temp,
                    oldPermissions, newPermissions, false);
        }
    }

    private record PreparedChange(PatchOperation operation, String path, Optional<String> destination, String oldSha256,
            String newSha256, int bytes) {}

    private record PreparedTransaction(List<PreparedPatch> states, List<PreparedChange> changes, List<Path> directories,
            List<CreatedDirectory> createdDirectories) {}

    private record CreatedDirectory(Path path, int index) {}
}
