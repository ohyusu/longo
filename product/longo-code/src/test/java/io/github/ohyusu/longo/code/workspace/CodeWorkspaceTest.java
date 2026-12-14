package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolProgress;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

public class CodeWorkspaceTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    @TempDir
    Path root;

    @Test
    void exposesTheBoundedToolsWithExplicitEffects() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            assertThat(workspace
                .tools()
                .stream()
                .map(tool -> tool.spec().name()))
                .containsExactly("read_file", "read_files", "list_files", "search_files", "edit_file", "write_file",
                        "apply_patch", "run_command");
            assertThat(tool(workspace, "read_file").effectKind()).isEqualTo(EffectKind.READ_ONLY);
            assertThat(tool(workspace, "read_files").effectKind()).isEqualTo(EffectKind.READ_ONLY);
            assertThat(tool(workspace, "list_files").effectKind()).isEqualTo(EffectKind.READ_ONLY);
            assertThat(tool(workspace, "search_files").effectKind()).isEqualTo(EffectKind.READ_ONLY);
            assertThat(tool(workspace, "edit_file").effectKind()).isEqualTo(EffectKind.WRITE);
            assertThat(tool(workspace, "write_file").effectKind()).isEqualTo(EffectKind.WRITE);
            assertThat(tool(workspace, "apply_patch").effectKind()).isEqualTo(EffectKind.WRITE);
            assertThat(tool(workspace, "run_command").effectKind()).isEqualTo(EffectKind.WRITE);
            assertThat(workspace.baselineJson()).contains("\"root\"");
        }
    }

    @Test
    void malformedUnicodeCannotSilentlyChangeTheRequestedFileContent() throws Exception {
        Files.writeString(root.resolve("existing.txt"), "before");
        var validator = new io.github.ohyusu.longo.core.OfflineJsonSchemaValidator();
        try (CodeWorkspace workspace = workspace()) {
            for (String escaped : List.of("\\uD800", "\\uDFFF", "\\uD800x")) {
                Map<String, String> inputs = Map.of(
                        "write_file", "{\"path\":\"new.txt\",\"expectedSha256\":\"absent\",\"content\":\"" + escaped + "\"}",
                        "edit_file", "{\"path\":\"existing.txt\",\"oldText\":\"before\",\"newText\":\"" + escaped + "\"}",
                        "apply_patch", "{\"files\":[{\"path\":\"first.txt\",\"expectedSha256\":\"absent\",\"content\":\"valid\"},"
                                + "{\"path\":\"nested/new.txt\",\"expectedSha256\":\"absent\",\"content\":\"" + escaped + "\"}]}");
                for (var entry : inputs.entrySet()) {
                    Tool tool = tool(workspace, entry.getKey());
                    ToolInput input = ToolInput.json(entry.getValue());
                    assertThat(validator.validateToolArguments(tool.spec(), input).valid()).isTrue();
                    var invocation = new ToolInvocation(RunId.of("unicode-run"), TurnId.of("unicode-turn"),
                            ToolCallId.of("unicode-call"), tool.spec().name(), input, Map.of());
                    ToolResult result = tool.handler().execute(invocation,
                            new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false)).toCompletableFuture().join();
                    assertThat(result.outcome()).as(entry.getKey() + " " + escaped).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
                    assertThat(Files.readString(root.resolve("existing.txt"))).isEqualTo("before");
                    assertThat(root.resolve("new.txt")).doesNotExist();
                    assertThat(root.resolve("first.txt")).doesNotExist();
                    assertThat(root.resolve("nested")).doesNotExist();
                }
            }
            String valid = "\uFEFF中文😀\r\n";
            assertThat(invoke(tool(workspace, "write_file"),
                    Map.of("path", "valid.txt", "expectedSha256", "absent", "content", valid)).outcome())
                    .isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readAllBytes(root.resolve("valid.txt"))).containsExactly(valid.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void larkProtocolExposesOneCanonicalEditorAndReusesTheSharedTransactionEngine() throws Exception {
        Files.writeString(root.resolve("update.txt"), "one\r\ntwo\r\n");
        Files.writeString(root.resolve("delete.txt"), "remove\n");
        Files.writeString(root.resolve("move.txt"), "before\n");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            assertThat(workspace.editingProtocol()).isEqualTo(CodeEditingProtocol.LARK_APPLY_PATCH);
            assertThat(workspace.tools())
                .extracting(candidate -> candidate.spec().name())
                .containsExactly("read_file", "read_files", "list_files", "search_files", "apply_patch", "run_command");
            Tool patch = tool(workspace, "apply_patch");
            assertThat(patch.spec().inputContract())
                .isInstanceOf(ToolInputContract.FreeForm.class)
                .satisfies(contract -> assertThat(((ToolInputContract.FreeForm) contract).grammar())
                    .isPresent()
                    .get()
                    .satisfies(grammar -> {
                        assertThat(grammar.syntax()).isEqualTo(ToolInputContract.GrammarSyntax.LARK);
                        assertThat(grammar.definition()).contains("start: begin_patch hunk+ end_patch");
                    }));

            ToolResult result = invokeFreeForm(patch,
                    """
                    *** Begin Patch
                    *** Update File: update.txt
                    @@
                     one
                    -two
                    +changed
                    *** Add File: added.txt
                    +created
                    *** Delete File: delete.txt
                    *** Update File: move.txt
                    *** Move to: moved.txt
                    @@
                    -before
                    +after
                    *** End Patch
                    """);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(root.resolve("update.txt"))).isEqualTo("one\r\nchanged\r\n");
            assertThat(Files.readString(root.resolve("added.txt"))).isEqualTo("created\n");
            assertThat(root.resolve("delete.txt")).doesNotExist();
            assertThat(root.resolve("move.txt")).doesNotExist();
            assertThat(Files.readString(root.resolve("moved.txt"))).isEqualTo("after\n");
            assertThat(workspace.evidenceJson()).contains("update.txt", "added.txt", "delete.txt", "moved.txt");
        }
    }

    @Test
    void canonicalPatchRejectsAnUnanchoredInsertionBeforeOpeningTheJournal() throws Exception {
        Files.writeString(root.resolve("existing.txt"), "before\n");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            ToolResult result = invokeFreeForm(tool(workspace, "apply_patch"),
                    """
                    *** Begin Patch
                    *** Update File: existing.txt
                    @@
                    +unsafe insertion
                    *** End Patch
                    """);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(Files.readString(root.resolve("existing.txt"))).isEqualTo("before\n");
            assertThat(workspace.evidenceJson()).doesNotContain("unsafe insertion");
        }
    }

    @Test
    void canonicalPatchPopulatesAnExistingEmptyFileAtItsOnlyInsertionPoint() throws Exception {
        Files.writeString(root.resolve("empty.txt"), "");
        Files.writeString(root.resolve("empty-eof.txt"), "");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            ToolResult result = invokeFreeForm(tool(workspace, "apply_patch"),
                    """
                    *** Begin Patch
                    *** Update File: empty.txt
                    @@
                    +first
                    +second
                    *** Update File: empty-eof.txt
                    @@
                    +only
                    *** End of File
                    *** End Patch
                    """);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(root.resolve("empty.txt"))).isEqualTo("first\nsecond\n");
            assertThat(Files.readString(root.resolve("empty-eof.txt"))).isEqualTo("only");
        }
    }

    @Test
    void canonicalPatchTreatsUtf8BomAsEncodingMetadataOnTheFirstLine() throws Exception {
        Path file = root.resolve("bom.txt");
        Files.write(file, "\uFEFFfirst\nsecond\n".getBytes(StandardCharsets.UTF_8));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            ToolResult result = invokeFreeForm(tool(workspace, "apply_patch"),
                    """
                    *** Begin Patch
                    *** Update File: bom.txt
                    @@
                    -first
                    +changed
                    *** End Patch
                    """);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readAllBytes(file)).containsExactly("\uFEFFchanged\nsecond\n"
                .getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void canonicalPatchCanPopulateABomOnlyFileWithoutDroppingItsBom() throws Exception {
        Path file = root.resolve("bom-only.txt");
        Files.write(file, "\uFEFF".getBytes(StandardCharsets.UTF_8));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            ToolResult result = invokeFreeForm(tool(workspace, "apply_patch"),
                    """
                    *** Begin Patch
                    *** Update File: bom-only.txt
                    @@
                    +created
                    *** End Patch
                    """);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readAllBytes(file)).containsExactly("\uFEFFcreated\n".getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void canonicalContextMarkersAnchorLaterLinesAndEndOfFilePreservesMissingTerminator() throws Exception {
        Files.writeString(root.resolve("context.txt"), "class A {\n  ignored();\n  target();\n}\n");
        Files.writeString(root.resolve("eof.txt"), "one\ntwo");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            ToolResult result = invokeFreeForm(tool(workspace, "apply_patch"),
                    """
                    *** Begin Patch
                    *** Update File: context.txt
                    @@ class A {
                    -  target();
                    +  changed();
                    *** Update File: eof.txt
                    @@
                    -two
                    +changed
                    *** End of File
                    *** End Patch
                    """);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(root.resolve("context.txt"))).isEqualTo(
                    "class A {\n  ignored();\n  changed();\n}\n");
            assertThat(Files.readString(root.resolve("eof.txt"))).isEqualTo("one\nchanged");
        }
    }

    @Test
    void canonicalPatchBoundsRepetitiveContextBeforeJournalOrMutation() throws Exception {
        String original = "repeat\n".repeat(4_097);
        Files.writeString(root.resolve("repetitive.txt"), original);
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            ToolResult result = invokeFreeForm(tool(workspace, "apply_patch"),
                    """
                    *** Begin Patch
                    *** Update File: repetitive.txt
                    @@ repeat
                    -repeat
                    +changed
                    *** End Patch
                    """);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.requireTextOnly()).contains("too repetitive");
            assertThat(Files.readString(root.resolve("repetitive.txt"))).isEqualTo(original);
            assertThat(workspace.evidenceJson()).doesNotContain("repetitive.txt");
        }
    }

    @Test
    void canonicalPatchCannotPreflightHostOwnedArtifacts() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            String artifact = workspace.paths().relative(workspace.artifactDirectory().resolve("hidden.log"));
            Files.writeString(workspace.artifactDirectory().resolve("hidden.log"), "secret\n");

            ToolResult result = invokeFreeForm(tool(workspace, "apply_patch"),
                    "*** Begin Patch\n*** Delete File: " + artifact + "\n*** End Patch\n");

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.requireTextOnly()).contains("not model-accessible").doesNotContain("secret");
            assertThat(Files.readString(workspace.artifactDirectory().resolve("hidden.log"))).isEqualTo("secret\n");
        }
    }

    @Test
    void configuredArtifactDirectoryKeepsHostOwnedPermissions() throws Exception {
        Assumptions.assumeTrue(Files.getFileAttributeView(root, PosixFileAttributeView.class) != null);
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Set<PosixFilePermission> permissions = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE);
        Files.setPosixFilePermissions(artifacts, permissions);

        try (CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(workspace.artifactDirectory()).isEqualTo(artifacts.toRealPath());
            assertThat(Files.getPosixFilePermissions(artifacts)).isEqualTo(permissions);
        }
    }

    @Test
    void baselineDetectsAWrapperAndMultiModuleBuildWithoutRunningIt() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project><modules><module>child</module></modules></project>");
        Files.writeString(root.resolve("mvnw"), "#!/bin/sh\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode project = JSON.readTree(workspace.baselineJson()).get("project");

            assertThat(project.get("buildSystem").stringValue()).isEqualTo("maven");
            assertThat(project.get("multiModuleHint").booleanValue()).isTrue();
            assertThat(project.get("suggestedValidationArgv"))
                .extracting(JsonNode::stringValue)
                .containsExactly("./mvnw", "-q", "test");
        }
    }

    @Test
    void baselineSuggestsAWorkspaceRootVerifyScriptForAnUnknownBuild() throws Exception {
        Files.writeString(root.resolve("verify.sh"), "#!/bin/sh\nexit 0\n");

        try (CodeWorkspace workspace = workspace()) {
            JsonNode project = JSON.readTree(workspace.baselineJson()).get("project");

            assertThat(project.get("buildSystem").stringValue()).isEqualTo("unknown");
            assertThat(project.get("markers")).extracting(JsonNode::stringValue).containsExactly("verify.sh");
            assertThat(project.get("suggestedValidationArgv")).extracting(JsonNode::stringValue).containsExactly(
                    "./verify.sh");
        }
    }

    @Test
    void baselineSuggestsAConventionalWorkspaceRootNodeTest() throws Exception {
        Files.writeString(root.resolve("test.js"), "process.exit(0);\n");

        try (CodeWorkspace workspace = workspace()) {
            JsonNode project = JSON.readTree(workspace.baselineJson()).get("project");

            assertThat(project.get("buildSystem").stringValue()).isEqualTo("unknown");
            assertThat(project.get("markers")).extracting(JsonNode::stringValue).containsExactly("test.js");
            assertThat(project.get("suggestedValidationArgv"))
                .extracting(JsonNode::stringValue)
                .containsExactly("node", "test.js");
        }
    }

    @Test
    void readReturnsAHashAndABoundedLineWindow() throws Exception {
        Files.writeString(root.resolve("sample.txt"), "alpha\nbeta\ngamma\ndelta\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result =
                    invoke(tool(workspace, "read_file"), Map.of("path", "sample.txt", "startLine", 2, "maxLines", 2));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode output = output(result);
            assertThat(output.get("content").stringValue()).isEqualTo("beta\ngamma");
            assertThat(output.get("startLine").intValue()).isEqualTo(2);
            assertThat(output.get("endLine").intValue()).isEqualTo(3);
            assertThat(output.get("truncated").booleanValue()).isTrue();
            assertThat(output.get("sha256").stringValue())
                .isEqualTo(CodeDigests.sha256(Files.readAllBytes(root.resolve("sample.txt"))));
        }
    }

    @Test
    void readFilesRunsIndependentReadsTogetherAndReturnsStableRequestOrder() throws Exception {
        Files.writeString(root.resolve("first.txt"), "first\nline\n");
        Files.writeString(root.resolve("second.txt"), "second\nline\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode output = output(
                    invoke(tool(workspace, "read_files"),
                            Map.of("files",
                                    List.of(Map.of("path", "second.txt"), Map.of("path", "first.txt", "maxLines", 1)))));

            assertThat(output.get("truncated").booleanValue()).isFalse();
            assertThat(output.get("filesRequested").intValue()).isEqualTo(2);
            assertThat(output.get("filesReturned").intValue()).isEqualTo(2);
            assertThat(output.get("filesOmitted").intValue()).isZero();
            assertThat(output.get("omittedPaths")).isEmpty();
            assertThat(output.get("truncationReasons")).isEmpty();
            assertThat(output.get("files"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly("second.txt", "first.txt");
            assertThat(output.get("files").get(0).get("ok").booleanValue()).isTrue();
            assertThat(output.get("files").get(1).get("content").stringValue()).isEqualTo("first");
            assertThat(output.get("files").get(1).get("partialEndLine").booleanValue()).isFalse();
            JsonNode observed = JSON
                .readTree(workspace.evidence().snapshotJson(workspace.paths()))
                .get("observedFiles");
            assertThat(observed.has("first.txt")).isTrue();
            assertThat(observed.has("second.txt")).isTrue();
        }
    }

    @Test
    void readFilesReportsBlankPathPerItemAndSettlesTheFollowingRead() throws Exception {
        assertRejectedReadPreservesFollowingResult(Map.of("path", " "));
    }

    @Test
    void readFilesReportsOverflowingStartLinePerItemAndSettlesTheFollowingRead() throws Exception {
        assertRejectedReadPreservesFollowingResult(Map.of("path", "valid.txt", "startLine",
                (long) Integer.MAX_VALUE + 1));
    }

    private void assertRejectedReadPreservesFollowingResult(Map<String, ?> invalid) throws Exception {
        Files.writeString(root.resolve("valid.txt"), "visible before settlement\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "read_files"),
                    Map.of("files", List.of(invalid, Map.of("path", "valid.txt"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode output = output(result);
            assertThat(output.get("filesRequested").intValue()).isEqualTo(2);
            assertThat(output.get("filesReturned").intValue()).isEqualTo(2);
            assertThat(output.get("filesOmitted").intValue()).isZero();
            assertThat(output.get("files")).hasSize(2);
            JsonNode rejected = output.get("files").get(0);
            assertThat(rejected.get("ok").booleanValue()).isFalse();
            assertThat(rejected.get("errorCode").stringValue()).isEqualTo("code.read-rejected");
            JsonNode read = output.get("files").get(1);
            assertThat(read.get("ok").booleanValue()).isTrue();
            assertThat(read.get("path").stringValue()).isEqualTo("valid.txt");
            assertThat(read.get("content").stringValue()).isEqualTo("visible before settlement\n");
            JsonNode observed = JSON.readTree(workspace.evidenceJson()).get("observedFiles");
            assertThat(observed.get("valid.txt").stringValue()).isEqualTo(read.get("sha256").stringValue());
        }
    }

    @Test
    void readFilesNamesEveryResultOmittedByTheAggregateOutputLimit() throws Exception {
        List<Map<String, Object>> files = new ArrayList<>();
        for (int index = 1; index <= 6; index++) {
            String path = "large-" + index + ".txt";
            Files.writeString(root.resolve(path), "x".repeat(240 * 1_024));
            files.add(Map.of("path", path, "maxBytes", 240 * 1_024));
        }
        try (CodeWorkspace workspace = workspace()) {
            JsonNode output = output(invoke(tool(workspace, "read_files"), Map.of("files", files)));

            int returned = output.get("filesReturned").intValue();
            int omitted = output.get("filesOmitted").intValue();
            assertThat(output.get("filesRequested").intValue()).isEqualTo(6);
            assertThat(returned + omitted).isEqualTo(6);
            assertThat(returned).isGreaterThan(0).isLessThan(6);
            assertThat(output.get("files")).hasSize(returned);
            assertThat(output.get("omittedPaths")).hasSize(omitted);
            assertThat(output.get("omittedPaths"))
                .extracting(JsonNode::stringValue)
                .containsExactlyElementsOf(files
                    .subList(returned, files.size())
                    .stream()
                    .map(file -> String.valueOf(file.get("path")))
                    .toList());
            assertThat(output.get("truncated").booleanValue()).isTrue();
            assertThat(output.get("truncationReasons")).extracting(JsonNode::stringValue).containsExactly(
                    "OUTPUT_LIMIT");
        }
    }

    @Test
    void listDiscoversWorkspaceStructureDeterministicallyWithoutACommand() throws Exception {
        Files.writeString(root.resolve("z.txt"), "z");
        Files.writeString(root.resolve("a.txt"), "alpha");
        Files.createDirectories(root.resolve("src/nested"));
        Files.createDirectories(root.resolve("target/generated"));
        Files.writeString(root.resolve("target/generated/noise.txt"), "ignored");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode output = output(invoke(tool(workspace, "list_files"), Map.of()));

            assertThat(output.get("root").stringValue()).isEqualTo(".");
            assertThat(output.get("recursive").booleanValue()).isFalse();
            assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
            assertThat(output.get("ignoredPaths").intValue()).isGreaterThanOrEqualTo(2);
            assertThat(output.get("entries"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly("a.txt", "src", "z.txt");
            assertThat(output.get("entries").get(0).get("sizeBytes").longValue()).isEqualTo(5L);
            assertThat(output.get("entries").get(1).get("type").stringValue()).isEqualTo("DIRECTORY");

            JsonNode emptyRoot = output(invoke(tool(workspace, "list_files"), Map.of("path", "")));
            assertThat(emptyRoot.get("root").stringValue()).isEqualTo(".");
        }
    }

    @Test
    void recursiveListFindsRootAndNestedFilesByGlobWithExplicitLimits() throws Exception {
        Files.writeString(root.resolve("Root.java"), "");
        Files.createDirectories(root.resolve("src/nested"));
        Files.writeString(root.resolve("src/App.java"), "class App {}");
        Files.writeString(root.resolve("src/nested/Deep.java"), "class Deep {}");
        Files.writeString(root.resolve("src/nested/notes.txt"), "notes");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode complete = output(
                    invoke(tool(workspace, "list_files"),
                            Map.of("recursive", true, "glob", "**/*.java", "kind", "FILES")));
            JsonNode limited = output(
                    invoke(tool(workspace, "list_files"),
                            Map.of("recursive", true, "glob", "**/*.java", "kind", "FILES", "maxResults", 2)));

            assertThat(complete.get("coverage").stringValue()).isEqualTo("COMPLETE");
            assertThat(complete.get("entries"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly("Root.java", "src/App.java", "src/nested/Deep.java");
            assertThat(limited.get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(limited.get("entriesReturned").intValue()).isEqualTo(2);
            assertThat(limited.get("truncated").booleanValue()).isTrue();
            assertThat(limited.get("truncationReasons")).extracting(JsonNode::stringValue).containsExactly(
                    "RESULT_LIMIT");
        }
    }

    @Test
    void recursiveListReportsWhenDepthLimitCanHideDescendants() throws Exception {
        Files.createDirectories(root.resolve("src/nested"));
        Files.writeString(root.resolve("src/nested/Deep.java"), "class Deep {}");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode output = output(invoke(tool(workspace, "list_files"), Map.of("recursive", true, "maxDepth", 1)));

            assertThat(output.get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(output.get("entries"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly("src");
            assertThat(output.get("truncationReasons")).extracting(JsonNode::stringValue).containsExactly("DEPTH_LIMIT");
            assertThat(output.get("limits").get("directoryEntries").intValue()).isEqualTo(10_000);
        }
    }

    @Test
    void listAndSearchApplyAReproducibleNestedGitignoreSnapshot() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "*.log\nignored/\n");
        Files.createDirectories(root.resolve("ignored"));
        Files.writeString(root.resolve("ignored/secret.txt"), "needle\n");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/.gitignore"), "generated.java\n!keep.log\n");
        Files.writeString(root.resolve("src/App.java"), "class App {}\n");
        Files.writeString(root.resolve("src/drop.log"), "needle\n");
        Files.writeString(root.resolve("src/generated.java"), "needle\n");
        Files.writeString(root.resolve("src/keep.log"), "needle\n");
        Files.writeString(root.resolve("root.log"), "needle\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode listed = output(invoke(tool(workspace, "list_files"), Map.of("recursive", true, "kind", "FILES")));
            JsonNode searched = output(invoke(tool(workspace, "search_files"), Map.of("query", "needle")));

            assertThat(listed.get("coverage").stringValue()).isEqualTo("COMPLETE");
            assertThat(listed.get("entries"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly(".gitignore", "src/.gitignore", "src/App.java", "src/keep.log");
            assertThat(listed.get("ignore").get("policy").stringValue()).isEqualTo("WORKSPACE_GITIGNORE_ONLY");
            assertThat(listed.get("ignore").get("filesLoaded").intValue()).isEqualTo(2);
            assertThat(listed.get("ignore").get("rulesLoaded").intValue()).isEqualTo(4);
            assertThat(searched.get("coverage").stringValue()).isEqualTo("COMPLETE");
            assertThat(searched.get("matches"))
                .extracting(match -> match.get("path").stringValue())
                .containsExactly("src/keep.log");
            assertThat(searched.get("ignore").get("coverage").stringValue()).isEqualTo("COMPLETE");
        }
    }

    @Test
    void explicitIgnoredRootRemainsInspectableForListAndSearch() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "generated-cache/\n");
        Files.createDirectories(root.resolve("generated-cache"));
        Files.writeString(root.resolve("generated-cache/.gitignore"), "*.txt\n");
        Files.writeString(root.resolve("generated-cache/secret.txt"), "needle\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode listed = output(
                    invoke(tool(workspace, "list_files"),
                            Map.of("path", "generated-cache", "recursive", true, "kind", "FILES")));
            JsonNode searched =
                    output(
                            invoke(tool(workspace, "search_files"), Map.of("path", "generated-cache", "query", "needle")));

            assertThat(listed.get("entries"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly("generated-cache/.gitignore", "generated-cache/secret.txt");
            assertThat(listed.get("ignore").get("disabledForExplicitRoot").booleanValue()).isTrue();
            assertThat(listed.get("ignore").get("filesLoaded").intValue()).isEqualTo(1);
            assertThat(searched.get("matches"))
                .extracting(match -> match.get("path").stringValue())
                .containsExactly("generated-cache/secret.txt");
            assertThat(searched.get("ignore").get("disabledForExplicitRoot").booleanValue()).isTrue();
        }
    }

    @Test
    void invalidGitignoreFailsOpenAndMakesCorpusCoverageExplicitlyPartial() throws Exception {
        Files.write(root.resolve(".gitignore"), new byte[] {(byte) 0xc3, 0x28});
        Files.writeString(root.resolve("visible.txt"), "needle\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode listed = output(invoke(tool(workspace, "list_files"), Map.of("kind", "FILES")));
            JsonNode searched = output(invoke(tool(workspace, "search_files"), Map.of("query", "needle")));

            assertThat(listed.get("entries"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly(".gitignore", "visible.txt");
            assertThat(listed.get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(listed.get("ignore").get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(listed.get("ignore").get("reasons"))
                .extracting(JsonNode::stringValue)
                .containsExactly("IGNORE_FILE_INVALID_UTF8");
            assertThat(listed.get("truncationReasons")).extracting(JsonNode::stringValue).containsExactly(
                    "IGNORE_POLICY_PARTIAL");
            assertThat(searched.get("matches"))
                .extracting(match -> match.get("path").stringValue())
                .containsExactly("visible.txt");
            assertThat(searched.get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(searched.get("truncationReasons"))
                .extracting(JsonNode::stringValue)
                .contains("IGNORE_POLICY_PARTIAL", "INVALID_UTF8_FILE");
        }
    }

    @Test
    void readWindowCanBeUsedAsExactPatchContextForCrLfFiles() throws Exception {
        Path file = root.resolve("windows.txt");
        Files.writeString(file, "one\r\ntwo\r\nthree\r\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode read = output(invoke(tool(workspace, "read_file"), Map.of("path", "windows.txt", "maxLines", 2)));
            String exactWindow = read.get("content").stringValue();

            assertThat(exactWindow).isEqualTo("one\r\ntwo");
            ToolResult patched = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(update("windows.txt", read.get("sha256").stringValue(), exactWindow, "ONE\r\nTWO"))));

            assertThat(patched.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(file)).isEqualTo("ONE\r\nTWO\r\nthree\r\n");
        }
    }

    @Test
    void readAndTargetedEditTreatUtf8BomAsEncodingMetadataAndPreserveIt() throws Exception {
        Path file = root.resolve("bom-edit.txt");
        Files.write(file, "\uFEFFfirst\nsecond\n".getBytes(StandardCharsets.UTF_8));
        try (CodeWorkspace workspace = workspace()) {
            JsonNode read = output(invoke(tool(workspace, "read_file"), Map.of("path", "bom-edit.txt")));
            ToolResult edited = invoke(tool(workspace, "edit_file"),
                    Map.of("path", "bom-edit.txt", "oldText", "first\n", "newText", "changed\n"));

            assertThat(read.get("content").stringValue()).isEqualTo("first\nsecond\n");
            assertThat(edited.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readAllBytes(file)).containsExactly("\uFEFFchanged\nsecond\n"
                .getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void readWindowPreservesMixedLineSeparators() throws Exception {
        String content = "a\r\nb\rc\nd\u0085e\u2028f\u2029g";
        Files.writeString(root.resolve("mixed.txt"), content);
        try (CodeWorkspace workspace = workspace()) {
            JsonNode output = output(invoke(tool(workspace, "read_file"), Map.of("path", "mixed.txt", "maxLines", 7)));

            assertThat(output.get("content").stringValue()).isEqualTo(content);
            assertThat(output.get("endLine").intValue()).isEqualTo(7);
            assertThat(output.get("totalLines").intValue()).isEqualTo(7);
            assertThat(output.get("lineEnding").stringValue()).isEqualTo("MIXED");
            assertThat(output.get("mixedLineEndings").booleanValue()).isTrue();
            assertThat(output.get("endsWithLineEnding").booleanValue()).isFalse();
        }
    }

    @Test
    void readReportsExactLineEndingAndTerminalDelimiterFacts() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            assertLineEnding(workspace, "empty.txt", "", "NONE", false, false, 0);
            assertLineEnding(workspace, "single.txt", "你好", "NONE", false, false, 1);
            assertLineEnding(workspace, "lf.txt", "a\nb\n", "LF", false, true, 3);
            assertLineEnding(workspace, "crlf.txt", "a\r\nb\r\n", "CRLF", false, true, 3);
            assertLineEnding(workspace, "cr.txt", "a\rb\r", "CR", false, true, 3);
            assertLineEnding(workspace, "no-terminal.txt", "a\nb", "LF", false, false, 2);
            assertLineEnding(workspace, "mixed-eol.txt", "a\r\nb\rc\n", "MIXED", true, true, 4);
        }
    }

    @Test
    void readNeverCutsInsideAUtf8CodePoint() throws Exception {
        Files.writeString(root.resolve("utf8.txt"), "a€b\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode beforeEuro =
                    output(invoke(tool(workspace, "read_file"), Map.of("path", "utf8.txt", "maxBytes", 3)));
            JsonNode throughEuro =
                    output(invoke(tool(workspace, "read_file"), Map.of("path", "utf8.txt", "maxBytes", 4)));

            assertThat(beforeEuro.get("content").stringValue()).isEqualTo("a");
            assertThat(throughEuro.get("content").stringValue()).isEqualTo("a€");
            assertThat(beforeEuro.get("truncated").booleanValue()).isTrue();
            assertThat(beforeEuro.get("partialEndLine").booleanValue()).isTrue();
        }
    }

    @Test
    void readWindowsRemainExactPatchContextsAcrossLineEndings() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            assertExactWindowPatch(workspace, "lf-patch.txt", "one\ntwo\nthree", "ONE\nTWO");
            assertExactWindowPatch(workspace, "crlf-patch.txt", "one\r\ntwo\r\nthree", "ONE\r\nTWO");
            assertExactWindowPatch(workspace, "cr-patch.txt", "one\rtwo\rthree", "ONE\rTWO");
            assertExactWindowPatch(workspace, "mixed-patch.txt", "one\r\ntwo\rthree\nfour", "ONE\r\nTWO");
        }
    }

    @Test
    void byteTruncatedReadStillReportsThePartialLine() throws Exception {
        Files.writeString(root.resolve("wide.txt"), "abcdef\nsecond\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "read_file"), Map.of("path", "wide.txt", "maxBytes", 3));

            JsonNode output = output(result);
            assertThat(output.get("content").stringValue()).isEqualTo("abc");
            assertThat(output.get("startLine").intValue()).isEqualTo(1);
            assertThat(output.get("endLine").intValue()).isEqualTo(1);
            assertThat(output.get("truncated").booleanValue()).isTrue();
            assertThat(output.get("partialEndLine").booleanValue()).isTrue();
        }
    }

    @Test
    void byteLimitAtALineBoundaryDoesNotClaimTheNextLineWasRead() throws Exception {
        Files.writeString(root.resolve("boundary.txt"), "first\nsecond\n");
        Files.writeString(root.resolve("crlf-boundary.txt"), "first\r\nsecond\r\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode output =
                    output(invoke(tool(workspace, "read_file"), Map.of("path", "boundary.txt", "maxBytes", 6)));
            JsonNode splitCrLf =
                    output(invoke(tool(workspace, "read_file"), Map.of("path", "crlf-boundary.txt", "maxBytes", 6)));

            assertThat(output.get("content").stringValue()).isEqualTo("first\n");
            assertThat(output.get("endLine").intValue()).isEqualTo(1);
            assertThat(output.get("partialEndLine").booleanValue()).isFalse();
            assertThat(output.get("truncated").booleanValue()).isTrue();
            assertThat(splitCrLf.get("content").stringValue()).isEqualTo("first\r");
            assertThat(splitCrLf.get("endLine").intValue()).isEqualTo(1);
            assertThat(splitCrLf.get("partialEndLine").booleanValue()).isTrue();
        }
    }

    @Test
    void filesystemToolsRejectEscapeSymlinkBinaryAndArtifacts() throws Exception {
        Files.write(root.resolve("binary.dat"), new byte[] {1, 0, 2});
        Path outside = Files.createTempFile("longo-code-outside-", ".txt");
        try {
            Path link = root.resolve("link.txt");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | IOException denied) {
                Assumptions.abort("Symbolic links are unavailable");
            }
            try (CodeWorkspace workspace = workspace()) {
                assertThat(invoke(tool(workspace, "read_file"), Map.of("path", "../outside.txt")).outcome())
                    .isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
                assertThat(invoke(tool(workspace, "read_file"), Map.of("path", "link.txt")).outcome())
                    .isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
                assertThat(invoke(tool(workspace, "read_file"), Map.of("path", "binary.dat")).outcome())
                    .isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
                String artifact = workspace.paths().relative(workspace.artifactDirectory().resolve("hidden.log"));
                Files.writeString(workspace.artifactDirectory().resolve("hidden.log"), "secret");
                assertThat(invoke(tool(workspace, "read_file"), Map.of("path", artifact)).outcome())
                    .isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            }
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void searchReturnsExactLocationsAndNeverTraversesGitMetadata() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(root.resolve("src/App.java"), "class App {\n  String marker = \"needle\";\n}\n");
        Files.writeString(root.resolve(".git/secret"), "needle\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "search_files"), Map.of("query", "needle", "glob", "**/*.java"));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode output = output(result);
            assertThat(output.get("engine").stringValue()).isEqualTo("java");
            assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
            assertThat(output.get("filesConsidered").intValue()).isEqualTo(1);
            assertThat(output.get("filesSearched").intValue()).isEqualTo(1);
            assertThat(output.get("matches")).hasSize(1);
            assertThat(output.get("matches").get(0).get("path").stringValue()).isEqualTo("src/App.java");
            assertThat(output.get("matches").get(0).get("line").intValue()).isEqualTo(2);

            JsonNode exactFile =
                    output(invoke(tool(workspace, "search_files"), Map.of("query", "needle", "path", "src/App.java")));
            assertThat(exactFile.get("roots")).extracting(JsonNode::stringValue).containsExactly("src/App.java");
            assertThat(exactFile.get("filesConsidered").intValue()).isEqualTo(1);
            assertThat(exactFile.get("matches")).hasSize(1);

            JsonNode filtered =
                    output(
                            invoke(tool(workspace, "search_files"),
                                    Map.of("query", "needle", "path", "src", "glob", "*.kt")));
            assertThat(filtered.get("filteredFiles").intValue()).isEqualTo(1);
            assertThat(filtered.get("ignoredPaths").intValue()).isZero();

            JsonNode emptyRoot = output(invoke(tool(workspace, "search_files"), Map.of("query", "needle", "path", "")));
            assertThat(emptyRoot.get("roots")).extracting(JsonNode::stringValue).containsExactly(".");
        }
    }

    @Test
    void explicitSourceRootSearchAndBasenameGlobReachNestedFiles() throws Exception {
        Files.writeString(root.resolve(".gitignore"),
                """
                .classpath
                .project
                .settings
                eclipsebin
                target
                */target
                pom.xml.*
                .idea
                *.iml
                *.ipr
                *.iws
                classes
                .gradle
                local.properties
                build
                .DS_Store
                examples/android-proguard-example/gen
                """);
        Path source = root.resolve("gson/src/main/java/com/google/gson/stream/JsonReader.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class JsonReader { // needle\n}\n");

        try (CodeWorkspace workspace = workspace()) {
            JsonNode searched =
                    output(invoke(tool(workspace, "search_files"), Map.of("path", "gson/src", "query", "needle")));
            JsonNode listed = output(
                    invoke(tool(workspace, "list_files"),
                            Map.of("path", "gson/src/main/java", "recursive", true, "kind", "FILES", "glob", "*.java")));

            assertThat(searched.get("filesConsidered").intValue()).isEqualTo(1);
            assertThat(searched.get("filteredFiles").intValue()).isZero();
            assertThat(searched.get("matches"))
                .extracting(match -> match.get("path").stringValue())
                .containsExactly("gson/src/main/java/com/google/gson/stream/JsonReader.java");
            assertThat(listed.get("entries"))
                .extracting(entry -> entry.get("path").stringValue())
                .containsExactly("gson/src/main/java/com/google/gson/stream/JsonReader.java");
        }
    }

    @Test
    void searchMakesItsResultLimitExplicit() throws Exception {
        Files.writeString(root.resolve("many.txt"), "needle one\nneedle two\nneedle three\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "search_files"), Map.of("query", "needle", "maxResults", 2));

            JsonNode output = output(result);
            assertThat(output.get("matches")).hasSize(2);
            assertThat(output.get("truncated").booleanValue()).isTrue();
            assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
            assertThat(output.get("matchesOmitted").intValue()).isEqualTo(1);
            assertThat(output.get("truncationReasons")).extracting(JsonNode::stringValue).containsExactly("MATCH_LIMIT");
        }
    }

    @Test
    void searchDistinguishesNoMatchFromPartialCorpusCoverage() throws Exception {
        Files.writeString(root.resolve("valid.txt"), "ordinary text\n");
        Files.write(root.resolve("binary.dat"), new byte[] {1, 0, 2});
        Files.write(root.resolve("invalid.txt"), new byte[] {(byte) 0xc3, 0x28});
        Files.write(root.resolve("oversized.txt"), new byte[4 * 1_024 * 1_024 + 1]);
        Files.createDirectories(root.resolve("target"));
        Files.writeString(root.resolve("target/generated.txt"), "needle\n");
        try (CodeWorkspace workspace = workspace()) {
            JsonNode output = output(invoke(tool(workspace, "search_files"), Map.of("query", "needle")));

            assertThat(output.get("matches")).isEmpty();
            assertThat(output.get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(output.get("filesConsidered").intValue()).isEqualTo(4);
            assertThat(output.get("filesSearched").intValue()).isEqualTo(1);
            assertThat(output.get("skippedFiles").intValue()).isEqualTo(3);
            assertThat(output.get("binaryFiles").intValue()).isEqualTo(1);
            assertThat(output.get("invalidUtf8Files").intValue()).isEqualTo(1);
            assertThat(output.get("oversizedFiles").intValue()).isEqualTo(1);
            assertThat(output.get("ignoredPaths").intValue()).isGreaterThanOrEqualTo(1);
            assertThat(output.get("truncationReasons"))
                .extracting(JsonNode::stringValue)
                .containsExactlyInAnyOrder("BINARY_FILE", "INVALID_UTF8_FILE", "OVERSIZED_FILE");
        }
    }

    @Test
    void searchReportsCandidateAndOutputCapsWithoutLeakingThreads() throws Exception {
        Path candidates = Files.createDirectory(root.resolve("candidates"));
        Path firstHalf = Files.createDirectory(candidates.resolve("first"));
        Path secondHalf = Files.createDirectory(candidates.resolve("second"));
        for (int index = 0; index < 5_000; index++) {
            Files.writeString(firstHalf.resolve("z%04d.txt".formatted(index)), "ordinary\n");
            Files.writeString(secondHalf.resolve("z%04d.txt".formatted(index)), "ordinary\n");
        }
        Files.writeString(candidates.resolve("a-selected.txt"), "needle\n");
        String escaped = "needle" + "\u0001".repeat(500);
        Files.writeString(root.resolve("many-long-lines.txt"), (escaped + "\n").repeat(500));
        try (CodeWorkspace workspace = workspace()) {
            JsonNode candidateCap =
                    output(invoke(tool(workspace, "search_files"), Map.of("query", "needle", "path", "candidates")));
            JsonNode outputCap = output(
                    invoke(tool(workspace, "search_files"),
                            Map.of("query", "needle", "glob", "many-long-lines.txt", "maxResults", 500)));

            assertThat(candidateCap.get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(candidateCap.get("filesConsidered").intValue()).isEqualTo(10_001);
            assertThat(candidateCap.get("filesSearched").intValue()).isEqualTo(10_000);
            assertThat(candidateCap.get("truncationReasons")).extracting(JsonNode::stringValue).contains(
                    "CANDIDATE_LIMIT");
            assertThat(candidateCap.get("matches"))
                .extracting(match -> match.get("path").stringValue())
                .containsExactly("candidates/a-selected.txt");
            assertThat(candidateCap.get("limits").get("depth").intValue()).isEqualTo(64);
            assertThat(candidateCap.get("limits").get("directoryEntries").intValue()).isEqualTo(10_000);
            assertThat(outputCap.get("matchesReturned").intValue()).isLessThan(500);
            assertThat(outputCap.get("matchesOmitted").intValue()).isGreaterThan(0);
            assertThat(outputCap.get("truncationReasons")).extracting(JsonNode::stringValue).contains("OUTPUT_LIMIT");
            assertThat(Thread.getAllStackTraces().keySet())
                .noneSatisfy(thread -> assertThat(thread.getName()).startsWith("longo-code-search"));
        }
    }

    @Test
    void searchReturnsAnExplicitPartialReportWhenItsDeadlineHasPassed() throws Exception {
        Files.writeString(root.resolve("sample.txt"), "needle\n");
        try (CodeWorkspace workspace = workspace()) {
            Tool search = tool(workspace, "search_files");
            ToolResult result = search
                .handler()
                .execute(invocation(search, Map.of("query", "needle")),
                        new ToolExecutionContext(Instant.EPOCH, () -> false))
                .toCompletableFuture()
                .join();

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode output = output(result);
            assertThat(output.get("timeout").booleanValue()).isTrue();
            assertThat(output.get("coverage").stringValue()).isEqualTo("PARTIAL");
            assertThat(output.get("matches")).isEmpty();
            assertThat(output.get("truncationReasons")).extracting(JsonNode::stringValue).containsExactly("TIMEOUT");
        }
    }

    @Test
    void searchReportsUnreadableFilesWhenTheFilesystemCanEnforceIt() throws Exception {
        Path unreadable = root.resolve("unreadable.txt");
        Files.writeString(unreadable, "needle\n");
        Set<PosixFilePermission> original;
        try {
            original = Files.getPosixFilePermissions(unreadable);
            Files.setPosixFilePermissions(unreadable, Set.of());
        } catch (UnsupportedOperationException failure) {
            Assumptions.abort("POSIX permissions are unavailable");
            return;
        }
        try {
            Assumptions.assumeFalse(Files.isReadable(unreadable));
            try (CodeWorkspace workspace = workspace()) {
                JsonNode output = output(invoke(tool(workspace, "search_files"), Map.of("query", "needle")));

                assertThat(output.get("coverage").stringValue()).isEqualTo("PARTIAL");
                assertThat(output.get("unreadableFiles").intValue()).isEqualTo(1);
                assertThat(output.get("truncationReasons")).extracting(JsonNode::stringValue).contains(
                        "UNREADABLE_FILE");
            }
        } finally {
            Files.setPosixFilePermissions(unreadable, original);
        }
    }

    @Test
    void regexSearchUsesLinearTimeRe2InsteadOfJavaBacktracking() throws Exception {
        Files.writeString(root.resolve("adversarial.txt"), "a".repeat(100_000) + "!");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "search_files"), Map.of("query", "(a+)+$", "regex", true));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode output = output(result);
            assertThat(output.get("engine").stringValue()).isEqualTo("re2j");
            assertThat(output.get("matches")).isEmpty();
        }
    }

    @Test
    void regexSearchRejectsUnsupportedBacktrackingConstructs() throws Exception {
        Files.writeString(root.resolve("sample.txt"), "aa\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "search_files"), Map.of("query", "(a)\\1", "regex", true));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.errorCode()).isEqualTo("code.search-rejected");
            assertThat(result.requireTextOnly()).contains("RE2");
        }
    }

    @Test
    void patchPreflightsEveryFileBeforeWritingAnything() throws Exception {
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "before first\n");
        Files.writeString(second, "before second\n");
        String firstHash = CodeDigests.sha256(Files.readAllBytes(first));
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(update("first.txt", firstHash, "before first", "after first"),
                                    update("second.txt", "0".repeat(64), "before second", "after second"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(Files.readString(first)).isEqualTo("before first\n");
            assertThat(Files.readString(second)).isEqualTo("before second\n");
        }
    }

    @Test
    void patchUpdatesAndCreatesOnlyAfterAllPreconditionsPass() throws Exception {
        Path existing = root.resolve("existing.txt");
        Files.writeString(existing, "one\ntwo\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(existing));
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(update("existing.txt", hash, "two", "changed"),
                                    Map.of("path", "created.txt", "expectedSha256", "absent", "content", "new file\n"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(existing)).isEqualTo("one\nchanged\n");
            assertThat(Files.readString(root.resolve("created.txt"))).isEqualTo("new file\n");
            JsonNode output = output(result);
            assertThat(output.get("changedPaths"))
                .extracting(JsonNode::stringValue)
                .containsExactly("existing.txt", "created.txt");
            assertThat(output.get("failureModel").stringValue()).isEqualTo("rollback-or-unknown");
            assertThat(output.get("crashAtomic").booleanValue()).isFalse();
            assertThat(workspace.evidenceJson()).contains("existing.txt", "created.txt");
        }
    }

    @Test
    void targetedPatchCanUseExactUniqueTextWithoutEchoingAFileDigest() throws Exception {
        Path existing = root.resolve("existing.txt");
        Files.writeString(existing, "one\ntwo\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("path", "existing.txt", "replacements",
                                    List.of(Map.of("oldText", "one\ntwo", "newText", "one\nchanged"))))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(existing)).isEqualTo("one\nchanged\n");
            JsonNode change = output(result).get("changes").get(0);
            assertThat(change.get("oldSha256").stringValue()).hasSize(64);
            assertThat(change.get("newSha256").stringValue()).hasSize(64);
        }
    }

    @Test
    void editFileUsesOneFlatExactReplacementAndTheSharedJournalPath() throws Exception {
        Path existing = root.resolve("existing.txt");
        Files.writeString(existing, "one\ntwo\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "edit_file"),
                    Map.of("path", "existing.txt", "oldText", "one\ntwo", "newText", "one\nchanged"));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(existing)).isEqualTo("one\nchanged\n");
            assertThat(output(result).get("changedPaths")).extracting(JsonNode::stringValue).containsExactly(
                    "existing.txt");
            assertThat(workspace.evidenceJson()).contains("existing.txt");
        }
    }

    @Test
    void targetedEditorsPreserveTheExistingCrLfConventionForNewLines() throws Exception {
        Path edited = root.resolve("edited.txt");
        Path patched = root.resolve("patched.txt");
        Files.writeString(edited, "one\r\ntwo\r\nthree\r\n");
        Files.writeString(patched, "one\r\ntwo\r\nthree\r\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult edit = invoke(tool(workspace, "edit_file"),
                    Map.of("path", "edited.txt", "oldText", "two\r\n", "newText", "changed\nadded\n"));
            ToolResult patch = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("path", "patched.txt", "replacements",
                                    List.of(Map.of("oldText", "two\r\n", "newText", "changed\nadded\n"))))));

            assertThat(edit.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(patch.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(edited)).isEqualTo("one\r\nchanged\r\nadded\r\nthree\r\n");
            assertThat(Files.readString(patched)).isEqualTo("one\r\nchanged\r\nadded\r\nthree\r\n");
        }
    }

    @Test
    void identicalEditPreservesMixedLineEndings() throws Exception {
        String content = "header\nname\r\nvalue\r\n";
        Path file = root.resolve("mixed.txt");
        Files.writeString(file, content);
        try (CodeWorkspace workspace = workspace()) {
            String anchor = "name\r\nvalue";
            ToolResult result = invoke(tool(workspace, "edit_file"),
                    Map.of("path", "mixed.txt", "oldText", anchor, "newText", anchor));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.requireTextOnly()).contains("Patch makes no change");
            assertThat(Files.readString(file)).isEqualTo(content);
        }
    }

    @Test
    void targetedEditKeepsEmbeddedNewlinesBetweenTwoChangedFields() throws Exception {
        Path file = root.resolve("shipments.csv");
        String header = "id,note,status\r\n";
        String row = "7,\"Dock A\nGate B\",open";
        String updated = "8,\"Dock A\nGate B\",closed";
        Files.writeString(file, header + row + "\r\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "edit_file"),
                    Map.of("path", "shipments.csv", "oldText", row, "newText", updated));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(file)).isEqualTo(header + updated + "\r\n");
        }
    }

    @Test
    void identicalAnchorStartingInsideCrLfCannotManufactureAChange() throws Exception {
        Path file = root.resolve("uniform.txt");
        String content = "name\r\nvalue\r\n";
        Files.writeString(file, content);
        try (CodeWorkspace workspace = workspace()) {
            String anchor = "\nvalue";
            ToolResult result = invoke(tool(workspace, "edit_file"),
                    Map.of("path", "uniform.txt", "oldText", anchor, "newText", anchor));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(Files.readString(file)).isEqualTo(content);
        }
    }

    @Test
    void patchWithARealEditPreservesLineEndingsOfAnIdenticalReplacement() throws Exception {
        Path file = root.resolve("mixed.txt");
        Files.writeString(file, "header\r\ncount=1\nvalue\n");
        try (CodeWorkspace workspace = workspace()) {
            String anchor = "count=1\nvalue";
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files", List.of(Map.of("path", "mixed.txt", "replacements", List.of(
                            Map.of("oldText", "header", "newText", "updated"),
                            Map.of("oldText", anchor, "newText", anchor))))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(file)).isEqualTo("updated\r\ncount=1\nvalue\n");
        }
    }

    @Test
    void editFileRejectsAnAmbiguousReplacementWithoutChangingTheFile() throws Exception {
        Path existing = root.resolve("ambiguous.txt");
        Files.writeString(existing, "same\nsame\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "edit_file"),
                    Map.of("path", "ambiguous.txt", "oldText", "same", "newText", "changed"));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(Files.readString(existing)).isEqualTo("same\nsame\n");
        }
    }

    @Test
    void patchPublishesRestartSafeStateBeforeReturningSuccess() throws Exception {
        Path source = root.resolve("Checkpoint.java");
        Files.writeString(source, "final class Checkpoint { int value = 1; }\n");
        String original = CodeDigests.sha256(Files.readAllBytes(source));
        AtomicReference<Optional<CodeDeliveryRecoveryState>> published =
                new AtomicReference<>();
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .deliveryRecoveryCheckpoint(published::set)
            .build()) {
            assertThat(workspace.latestDeliveryCheckpointSnapshot()).isEmpty();
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files", List.of(update("Checkpoint.java", original, "value = 1", "value = 2"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(published.get()).isPresent();
            assertThat(published.get().orElseThrow().originalFiles()).containsEntry("Checkpoint.java", original);
            assertThat(published.get().orElseThrow().expectedFiles())
                .containsEntry("Checkpoint.java", CodeDigests.sha256(Files.readAllBytes(source)));
            assertThat(workspace.latestDeliveryCheckpointSnapshot())
                .get()
                .satisfies(snapshot -> assertThat(snapshot.changedFiles())
                    .containsEntry("Checkpoint.java", CodeDigests.sha256(Files.readAllBytes(source))));
        }
    }

    @Test
    void checkpointFailureStopsAfterCommittedPatchAsUnknown() throws Exception {
        Path source = root.resolve("CheckpointFailure.java");
        Files.writeString(source, "final class CheckpointFailure { int value = 1; }\n");
        String original = CodeDigests.sha256(Files.readAllBytes(source));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .deliveryRecoveryCheckpoint(ignored -> {
                throw new IllegalStateException("fixture checkpoint unavailable");
            })
            .build()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files", List.of(update("CheckpointFailure.java", original, "value = 1", "value = 2"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(result.errorCode()).isEqualTo("code.delivery-checkpoint-failed");
            assertThat(Files.readString(source)).contains("value = 2");
            assertThat(workspace.latestDeliveryCheckpointSnapshot()).isEmpty();
        }
    }

    @Test
    void failedCommandStillCheckpointsItsObservedWorkspaceMutation() throws Exception {
        Path source = root.resolve("command-state.txt");
        Files.writeString(source, "before\n");
        AtomicReference<Optional<CodeDeliveryRecoveryState>> published =
                new AtomicReference<>();
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .deliveryRecoveryCheckpoint(published::set)
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("write-and-fail", source.toString(), "after\n")));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.errorCode()).isEqualTo("code.command-exit-7");
            assertThat(published.get()).isPresent();
            assertThat(published.get().orElseThrow().expectedFiles())
                .containsEntry("command-state.txt", CodeDigests.sha256(Files.readAllBytes(source)));
        }
    }

    @Test
    void patchCompletesCreateDeleteMoveAndMissingParentsInOneTransaction() throws Exception {
        Path updated = root.resolve("Updated.java");
        Path deleted = root.resolve("Deleted.java");
        Path moved = root.resolve("Moved.java");
        Files.writeString(updated, "class Updated { int value = 1; }\n");
        Files.writeString(deleted, "class Deleted {}\n");
        Files.writeString(moved, "class Moved {}\n");
        Set<PosixFilePermission> movedPermissions = Set.of();
        if (Files.getFileAttributeView(root, PosixFileAttributeView.class) != null) {
            movedPermissions = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.GROUP_READ);
            Files.setPosixFilePermissions(moved, movedPermissions);
        }

        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(update("Updated.java", CodeDigests.sha256(Files.readAllBytes(updated)), "value = 1",
                                            "value = 2"),
                                    Map.of("operation", "create", "path", "src/generated/Created.java", "expectedSha256",
                                            "absent", "content", "class Created {}\n"),
                                    Map.of("operation", "delete", "path", "Deleted.java", "expectedSha256",
                                            CodeDigests.sha256(Files.readAllBytes(deleted))),
                                    Map.of("operation", "move", "path", "Moved.java", "destination",
                                            "src/generated/Moved.java", "expectedSha256",
                                            CodeDigests.sha256(Files.readAllBytes(moved))))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(updated)).contains("value = 2");
            assertThat(deleted).doesNotExist();
            assertThat(moved).doesNotExist();
            assertThat(root.resolve("src/generated/Created.java")).hasContent("class Created {}\n");
            Path destination = root.resolve("src/generated/Moved.java");
            assertThat(destination).hasContent("class Moved {}\n");
            if (!movedPermissions.isEmpty()) {
                assertThat(Files.getPosixFilePermissions(destination)).isEqualTo(movedPermissions);
            }
            JsonNode output = output(result);
            assertThat(output.get("changedPaths"))
                .extracting(JsonNode::stringValue)
                .containsExactly("Updated.java", "src/generated/Created.java", "Deleted.java", "Moved.java",
                        "src/generated/Moved.java");
            assertThat(output.get("changes").get(3).get("operation").stringValue()).isEqualTo("move");
            assertThat(output.get("changes").get(3).get("destination").stringValue()).isEqualTo(
                    "src/generated/Moved.java");
            try (var paths = Files.walk(root)) {
                assertThat(paths
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.contains("directory.marker")))
                    .isEmpty();
            }
        }
    }

    @Test
    void patchDeletesBoundedBinaryFileWithExactHash() throws Exception {
        Path binary = root.resolve("Generated.class");
        byte[] content = new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe, 0, 1};
        Files.write(binary, content);

        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("operation", "delete", "path", "Generated.class", "expectedSha256",
                                    CodeDigests.sha256(content)))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(binary).doesNotExist();
            JsonNode change = output(result).get("changes").get(0);
            assertThat(change.get("operation").stringValue()).isEqualTo("delete");
            assertThat(change.get("oldSha256").stringValue()).isEqualTo(CodeDigests.sha256(content));
            assertThat(change.get("newSha256").stringValue()).isEqualTo("absent");
            assertThat(workspace.productSnapshot().changedFiles()).containsEntry("Generated.class", "absent");
        }
    }

    @Test
    void binaryOpeningContentKeepsItsReasonCodeAfterAnActualPatch() throws Exception {
        byte[] original = new byte[] {1, 0, 2};
        Files.write(root.resolve("binary.dat"), original);

        try (CodeWorkspace workspace = workspace()) {
            Map<String, String> baseline = workspace.openingFileStates(List.of("binary.dat"));
            assertThat(baseline).containsEntry("binary.dat", CodeDigests.sha256(original));
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files", List.of(Map.of("operation", "delete", "path", "binary.dat",
                            "expectedSha256", CodeDigests.sha256(original)))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(root.resolve("binary.dat")).doesNotExist();
            CodeRunOutcome.ChangeSet changes =
                    new CodeRunOutcome.ChangeSet(workspace.productSnapshot().changedFiles(), false);
            assertThat(workspace.workspaceDiff(changes, baseline, "binary-baseline-run"))
                .singleElement()
                .satisfies(diff -> {
                    assertThat(diff.path()).isEqualTo("binary.dat");
                    assertThat(diff.patchAvailable()).isFalse();
                    assertThat(diff.unavailableReasonCode())
                        .isEqualTo(CodeWorkspaceDiffEntry.OPENING_CONTENT_UNAVAILABLE);
                    assertThat(diff.unavailableReason()).isNotBlank();
                });
        }
    }

    @Test
    void patchRejectsFileDirectoryCollisionsBeforeCreatingAnything() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("path", "generated", "expectedSha256", "absent", "content", "file\n"),
                                    Map.of("path", "generated/Child.java", "expectedSha256", "absent", "content",
                                            "class Child {}\n"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.errorCode()).isEqualTo("code.patch-rejected");
            assertThat(root.resolve("generated")).doesNotExist();
        }
    }

    @Test
    void patchRejectsOperationShapeAndHashMismatchesWithoutMutation() throws Exception {
        Path file = root.resolve("file.txt");
        Files.writeString(file, "before\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult createWithHash = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("operation", "create", "path", "new.txt", "expectedSha256",
                                    CodeDigests.sha256("not absent"), "content", "new\n"))));
            ToolResult deleteWithContent = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("operation", "delete", "path", "file.txt", "expectedSha256",
                                    CodeDigests.sha256(Files.readAllBytes(file)), "content", "bad"))));

            assertThat(createWithHash.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(deleteWithContent.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(file).hasContent("before\n");
            assertThat(root.resolve("new.txt")).doesNotExist();
        }
    }

    @Test
    void patchRejectsAmbiguousReplacementWithoutWriting() throws Exception {
        Path file = root.resolve("duplicate.txt");
        Files.writeString(file, "same\nsame\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(file));
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files", List.of(update("duplicate.txt", hash, "same", "changed"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(Files.readString(file)).isEqualTo("same\nsame\n");
        }
    }

    @Test
    void patchRejectsTwoPathsThatNormalizeToTheSameTarget() throws Exception {
        Path file = root.resolve("same.txt");
        Files.writeString(file, "before\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(file));
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(update("same.txt", hash, "before", "first"),
                                    update("child/../same.txt", hash, "before", "second"))));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(Files.readString(file)).isEqualTo("before\n");
        }
    }

    @Test
    void cancellationBetweenFileCommitsRollsBackTheCommittedPrefix() throws Exception {
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");
        try (CodeWorkspace workspace = workspace()) {
            Tool patch = tool(workspace, "apply_patch");
            ToolInvocation invocation = invocation(patch,
                    Map.of("files",
                            List.of(update("first.txt", CodeDigests.sha256(Files.readAllBytes(first)), "first before",
                                            "first after"),
                                    update("second.txt", CodeDigests.sha256(Files.readAllBytes(second)), "second before",
                                            "second after"))));

            CompletionStage<ToolResult> result = patch
                .handler()
                .execute(invocation,
                        new ToolExecutionContext(Instant.now().plusSeconds(30), () -> fileContains(first, "first after")));

            assertThatThrownBy(() -> result.toCompletableFuture().join())
                .hasRootCauseInstanceOf(AgentCancellationException.class);
            assertThat(Files.readString(first)).isEqualTo("first before\n");
            assertThat(Files.readString(second)).isEqualTo("second before\n");
        }
    }

    @Test
    void patchRecheckPreservesForeignImageAndLeavesWholeOperationUnknown() throws Exception {
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");
        AtomicBoolean injected = new AtomicBoolean();
        try (CodeWorkspace workspace = workspace()) {
            Tool patch = tool(workspace, "apply_patch");
            ToolInvocation invocation = invocation(patch,
                    Map.of("files",
                            List.of(update("first.txt", CodeDigests.sha256(Files.readAllBytes(first)), "first before",
                                            "first after"),
                                    update("second.txt", CodeDigests.sha256(Files.readAllBytes(second)), "second before",
                                            "second after"))));

            ToolResult result = patch
                .handler()
                .execute(invocation,
                        new ToolExecutionContext(Instant.now().plusSeconds(30), () -> changeSecondAfterFirstCommit(first,
                                second, injected)))
                .toCompletableFuture()
                .join();

            assertThat(injected.get()).isTrue();
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.errorCode()).isEqualTo("code.patch-outcome-unknown");
            assertThat(Files.readString(first)).isEqualTo("first after\n");
            assertThat(Files.readString(second)).isEqualTo("external change\n");
            assertThat(workspace.hasUnknownRecovery()).isTrue();
        }
        try (CodeWorkspace reopened = workspace()) {
            assertThat(reopened.hasUnknownRecovery()).isTrue();
            assertThat(Files.readString(first)).isEqualTo("first after\n");
            assertThat(Files.readString(second)).isEqualTo("external change\n");

            ToolResult blocked = invoke(tool(reopened, "apply_patch"),
                    Map.of("files", List.of(update("second.txt", CodeDigests.sha256(Files.readAllBytes(second)),
                            "external change", "must not run"))));

            assertThat(blocked.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(Files.readString(first)).isEqualTo("first after\n");
            assertThat(Files.readString(second)).isEqualTo("external change\n");
        }
    }

    @Test
    void concurrentExternalWriteDuringRollbackProducesUnknown() throws Exception {
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");
        AtomicBoolean injected = new AtomicBoolean();
        try (CodeWorkspace workspace = workspace()) {
            Tool patch = tool(workspace, "apply_patch");
            ToolInvocation invocation = invocation(patch,
                    Map.of("files",
                            List.of(update("first.txt", CodeDigests.sha256(Files.readAllBytes(first)), "first before",
                                            "first after"),
                                    update("second.txt", CodeDigests.sha256(Files.readAllBytes(second)), "second before",
                                            "second after"))));

            ToolResult result = patch
                .handler()
                .execute(invocation,
                        new ToolExecutionContext(Instant.now().plusSeconds(30), () -> overwriteAfterCommit(first,
                                injected)))
                .toCompletableFuture()
                .join();

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.errorCode()).isEqualTo("code.patch-cancelled-outcome-unknown");
            assertThat(Files.readString(first)).isEqualTo("external change\n");
            assertThat(Files.readString(second)).isEqualTo("second before\n");
            ToolResult blocked = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));
            assertThat(blocked.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(blocked.errorCode()).isEqualTo("code.command-recovery-unresolved");
        }
    }

    @Test
    void commandUsesArgvAndARestrictedEnvironment() throws Exception {
        Path artifacts = root.resolve("artifacts with spaces");
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            ToolResult result =
                    invoke(tool(workspace, "run_command"),
                            Map.of("argv", javaCommand("environment"), "timeoutSeconds", 10));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode output = output(result);
            assertThat(output.get("exitCode").intValue()).isZero();
            assertThat(output.get("stdout").get("content").stringValue().lines())
                .containsExactly("PWD=null", "HOME=<execution-home>", "MAVEN_OPTS=null",
                        "GRADLE_USER_HOME=<execution-home>/.gradle",
                        "JAVA_TOOL_OPTIONS=-Djava.util.prefs.userRoot=\"<execution-home>/.java/.userPrefs\""
                        + " -Djava.util.prefs.systemRoot=\"<execution-home>/.java/.systemPrefs\""
                        + " -Djava.io.tmpdir=\"<execution-tmp>\"");
            assertThat(output.get("stderr").get("content").stringValue())
                .contains("Picked up JAVA_TOOL_OPTIONS")
                .doesNotContain(workspace.root().toString(), workspace.artifactDirectory().toString());
            String artifact = output.get("stdout").get("artifact").stringValue();
            assertThat(artifact).startsWith("artifact://").doesNotContain(workspace.artifactDirectory().toString());
            assertThat(Files.isRegularFile(workspace
                .artifactDirectory()
                .resolve(artifact.substring("artifact://".length()) + ".data")))
                .isTrue();
            assertThat(workspace.evidenceJson()).contains("commandDigest");
        }
    }

    @ParameterizedTest
    @MethodSource("javaExecutionDirectoryNames")
    void javaCommandsUsePrivateTemporaryAndPreferenceDirectories(String artifactName) throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(artifactName))
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("private-java-directories",
                                    workspace.executionTemporaryDirectory().toString(),
                                    workspace.executionHome().toString()),
                            "timeoutSeconds", 10));

            assertThat(result.outcome()).as("command result (%s): %s", result.errorCode(),
                    result.structuredJson().orElseGet(result::requireTextOnly))
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode output = output(result);
            assertThat(output.get("exitCode").intValue()).isZero();
            assertThat(output.get("stdout").get("content").stringValue())
                .isEqualTo("PRIVATE_JAVA_DIRECTORIES_OK\n");
        }
    }

    private static Stream<String> javaExecutionDirectoryNames() {
        if (java.io.File.separatorChar == '\\') {
            return Stream.of("artifacts with spaces");
        }
        return Stream.of("artifacts with spaces",
                "artifacts 'single' \"double\" \\ tail -Dfixture.injected=true");
    }

    @Test
    void nonZeroCommandReturnsCorrectiveFeedbackWithSeparatedEvidence() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result =
                    invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("fail"), "timeoutSeconds", 10));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.errorCode()).isEqualTo("code.command-exit-7");
            assertThat(result.requireTextOnly()).contains("stdout-only", "stderr-only", "\"exitCode\":7");
            assertThat(workspace.evidenceJson())
                .contains("\"exitCode\":7", "\"artifact\"")
                .doesNotContain("stdout-only", "stderr-only");
        }
    }

    @Test
    void workspaceEvidenceIsBoundedAndReportsTruncation() throws Exception {
        WorkspaceEvidence evidence = WorkspaceEvidence.capture(WorkspacePaths.open(root));
        for (int index = 0; index < 260; index++) {
            evidence.command(Map.of("index", index));
        }

        JsonNode snapshot = JSON.readTree(evidence.snapshotJson(WorkspacePaths.open(root)));
        assertThat(snapshot.get("commands")).hasSize(256);
        assertThat(snapshot.get("commandsTruncated").booleanValue()).isTrue();
    }

    @Test
    void shellIsDisabledUnlessTheHostOptsIn() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            Tool command = tool(workspace, "run_command");
            ToolInputContract.JsonSchema contract = (ToolInputContract.JsonSchema) command.spec().inputContract();
            JsonNode cwd = JSON.readTree(contract.schema()).at("/properties/cwd");

            assertThat(contract.schema()).contains("\"required\":[\"argv\"]").doesNotContain("\"shell\"");
            assertThat(cwd.get("description").stringValue())
                .contains("workspace-relative", "use . for the workspace root", "/testbed");
            String cwdPattern = cwd.get("pattern").stringValue();
            assertThat(List.of("", ".", "module", "module/submodule", "./module"))
                .allMatch(candidate -> candidate.matches(cwdPattern));
            assertThat(List.of("/testbed", "\\\\server\\share", "C:/testbed", "C:\\testbed"))
                .noneMatch(candidate -> candidate.matches(cwdPattern));
            assertThat(command.spec().description())
                .contains("Only argv is available in this workspace")
                .doesNotContain("shell input is enabled");
            ToolResult absoluteCwd = invoke(command, Map.of("argv", javaCommand("environment"), "cwd", "/testbed"));
            ToolResult result = invoke(command, Map.of("shell", "echo must-not-run"));

            assertThat(absoluteCwd.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(absoluteCwd.errorCode()).isEqualTo("code.command-rejected");
            assertThat(absoluteCwd.requireTextOnly()).contains("Workspace paths must be relative");
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.errorCode()).isEqualTo("code.command-rejected");
        }
    }

    @Test
    void commandAcceptsBoundedStdinWithoutCreatingWorkspaceFiles() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            Tool command = tool(workspace, "run_command");
            ToolResult first = invoke(command, Map.of("argv", javaCommand("echo-stdin"), "stdin", "临时验证\n"));
            ToolResult second = invoke(command, Map.of("argv", javaCommand("echo-stdin"), "stdin", "different\n"));

            assertThat(first.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(output(first).get("stdout").get("content").stringValue()).isEqualTo("临时验证\n");
            assertThat(output(first).get("commandDigest").stringValue())
                .isNotEqualTo(output(second).get("commandDigest").stringValue());
            assertThat(workspace.productSnapshot().changedFiles()).isEmpty();
        }
    }

    @Test
    void projectBuildCommandsUseTheHostRuntimeBudgetAndPublishTheResolution() throws Exception {
        Assumptions.assumeTrue(Files.getFileAttributeView(root, PosixFileAttributeView.class) != null);
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        Path maven = root.resolve("mvn");
        Files.writeString(maven, "#!/bin/sh\nprintf build-finished\n");
        Files.setPosixFilePermissions(maven,
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .maximumCommandDuration(Duration.ofMinutes(7))
            .build()) {
            ToolResult result =
                    invoke(tool(workspace, "run_command"),
                            Map.of("argv", List.of(maven.toString()), "timeoutSeconds", 1));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode execution = output(result).get("execution");
            assertThat(execution.get("requestedTimeout").stringValue()).isEqualTo("PT1S");
            assertThat(execution.get("effectiveTimeout").stringValue()).isEqualTo("PT7M");
            assertThat(execution.get("timeoutSource").stringValue()).isEqualTo("HOST_BUILD_TOOL_MAXIMUM");
            assertThat(workspace.evidenceJson())
                .contains("\"requestedTimeout\":\"PT1S\"", "\"effectiveTimeout\":\"PT7M\"",
                        "\"timeoutSource\":\"HOST_BUILD_TOOL_MAXIMUM\"");
        }
    }

    @Test
    void commandToolReservesSettlementTimeBeyondTheProcessRuntimeBudget() throws Exception {
        Duration processBudget = Duration.ofSeconds(1);
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .maximumCommandDuration(processBudget)
            .build()) {
            Tool command = tool(workspace, "run_command");

            assertThat(command.timeout()).isEqualTo(processBudget.plusSeconds(10));
        }
    }

    @Test
    void explicitlyEnabledShellStillCannotPublishGitState() throws Exception {
        try (CodeWorkspace workspace =
                CodeWorkspace.builder(root).artifactDirectory(root.resolve(".artifacts")).enableShell().build()) {
            Tool command = tool(workspace, "run_command");

            ToolInputContract.JsonSchema contract = (ToolInputContract.JsonSchema) command.spec().inputContract();
            assertThat(contract.schema()).contains("\"shell\"", "\"oneOf\"");
            assertThat(command.spec().description()).contains("shell input is enabled for this workspace");
            assertThat(invoke(command, Map.of("shell", "printf allowed")).outcome()).isEqualTo(
                    ToolResult.Outcome.SUCCEEDED);
            ToolResult rejected = invoke(command, Map.of("shell", "git commit -am forbidden"));
            assertThat(rejected.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(rejected.errorCode()).isEqualTo("code.command-rejected");
        }
    }

    @Test
    void argvCannotSmuggleAShellWhenShellModeIsDisabled() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result =
                    invoke(tool(workspace, "run_command"), Map.of("argv", List.of("/bin/sh", "-lc", "printf bypass")));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        }
    }

    @Test
    void commandTimeoutIsUnknownAndStopsTheChild() throws Exception {
        Path marker = root.resolve("late-marker");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("sleep-and-write", marker.toString()), "timeoutSeconds", 1));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.errorCode()).isEqualTo("code.command-timeout-outcome-unknown");
            Thread.sleep(1_300);
            assertThat(marker).doesNotExist();
        }
    }

    @Test
    void commandRuntimeBudgetStartsWhenTheProcessIsDispatched() throws Exception {
        AtomicBoolean delayPreparation = new AtomicBoolean();
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultInjector.FaultPoint.WORKSPACE_CAPTURE
                        && delayPreparation.compareAndSet(true, false)) {
                    try {
                        Thread.sleep(1_200);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Preparation delay was interrupted", interrupted);
                    }
                }
            })
            .build()) {
            delayPreparation.set(true);
            List<ToolProgress> progress = new CopyOnWriteArrayList<>();
            Tool command = tool(workspace, "run_command");

            ToolResult result = command
                .handler()
                .execute(invocation(command, Map.of("argv", javaCommand("sleep-briefly"), "timeoutSeconds", 1)),
                        new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false, progress::add))
                .toCompletableFuture()
                .join();

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(output(result).get("stdout").get("content").stringValue()).isEqualTo("finished\n");
            assertThat(output(result).get("durationMillis").longValue()).isGreaterThanOrEqualTo(1_200L);
            assertThat(progress).isNotEmpty();
            assertThat(Long.parseLong(progress.get(0).attributes().get("elapsedMillis"))).isLessThan(1_000L);
        }
    }

    @Test
    void expiredRuntimeDeadlinePreventsCommandDispatch() throws Exception {
        Path marker = root.resolve("must-not-exist");
        try (CodeWorkspace workspace = workspace()) {
            Tool command = tool(workspace, "run_command");
            ToolInvocation invocation =
                    invocation(command,
                            Map.of("argv", javaCommand("sleep-and-write", marker.toString()), "timeoutSeconds", 10));

            ToolResult result = command
                .handler()
                .execute(invocation, new ToolExecutionContext(Instant.now().minusSeconds(1), () -> false))
                .toCompletableFuture()
                .join();

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(result.errorCode()).isEqualTo("code.command-deadline-expired");
            assertThat(marker).doesNotExist();
        }
    }

    @Test
    void commandOutputIsBoundedWhileTheArtifactRetainsTheEvidence() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result =
                    invoke(tool(workspace, "run_command"),
                            Map.of("argv", javaCommand("large-output"), "timeoutSeconds", 10));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode stdout = output(result).get("stdout");
            assertThat(stdout.get("bytes").longValue()).isEqualTo(400_000L);
            assertThat(stdout.get("truncated").booleanValue()).isTrue();
            assertThat(stdout.get("artifactTruncated").booleanValue()).isFalse();
            String artifact = stdout.get("artifact").stringValue();
            assertThat(Files.size(workspace
                .artifactDirectory()
                .resolve(artifact.substring("artifact://".length()) + ".data")))
                .isEqualTo(400_000L);
        }
    }

    @Test
    void cooperativeCancellationTerminatesACommandAfterDispatch() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        try (CodeWorkspace workspace = workspace()) {
            Path dispatched = root.resolve("command-dispatched.marker");
            Tool command = tool(workspace, "run_command");
            ToolInvocation invocation = invocation(command,
                    Map.of("argv", javaCommand("signal-and-sleep", dispatched.toString()), "timeoutSeconds", 10));
            ExecutorService caller = Executors.newSingleThreadExecutor();
            try {
                Future<CompletionStage<ToolResult>> stage = caller.submit(() -> command
                    .handler()
                    .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(20), cancelled::get)));
                long dispatchDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!Files.exists(dispatched) && System.nanoTime() < dispatchDeadline) {
                    Thread.sleep(10);
                }
                assertThat(dispatched).exists();
                cancelled.set(true);
                // JaCoCo instrumentation makes the post-cancellation workspace
                // evidence pass materially slower on macOS. Keep the semantic
                // assertion strict while giving the instrumented gate enough
                // time to prove the cancelled occurrence settled.
                CompletionStage<ToolResult> result = stage.get(15, TimeUnit.SECONDS);
                assertThatThrownBy(() -> result.toCompletableFuture().join())
                    .hasRootCauseInstanceOf(AgentCancellationException.class);
                assertThat(workspace.evidenceJson())
                    .contains("\"cancelled\":true", "CANCELLED_AFTER_DISPATCH", "UNKNOWN_AFTER_DISPATCH",
                            "\"complete\":false");
            } finally {
                caller.shutdownNow();
            }
        }
    }

    @Test
    void closeRejectsNewCallsButRetainsTheBaseline() throws Exception {
        CodeWorkspace workspace = workspace();
        Tool read = tool(workspace, "read_file");
        String baseline = workspace.baselineJson();
        workspace.close();

        assertThatThrownBy(workspace::evidenceJson)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Code workspace is closed");
        assertThatThrownBy(() -> invoke(read, Map.of("path", "missing.txt")))
            .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(workspace.baselineJson()).isEqualTo(baseline);
    }

    private CodeWorkspace workspace() throws IOException {
        return CodeWorkspace.builder(root).artifactDirectory(root.resolve(".artifacts")).build();
    }

    private void assertLineEnding(CodeWorkspace workspace, String path, String content, String kind, boolean mixed,
            boolean terminal, int totalLines) throws Exception {
        Files.writeString(root.resolve(path), content);
        JsonNode output = output(invoke(tool(workspace, "read_file"), Map.of("path", path)));

        assertThat(output.get("content").stringValue()).isEqualTo(content);
        assertThat(output.get("lineEnding").stringValue()).isEqualTo(kind);
        assertThat(output.get("mixedLineEndings").booleanValue()).isEqualTo(mixed);
        assertThat(output.get("endsWithLineEnding").booleanValue()).isEqualTo(terminal);
        assertThat(output.get("totalLines").intValue()).isEqualTo(totalLines);
    }

    private void assertExactWindowPatch(CodeWorkspace workspace, String path, String original, String replacement)
            throws Exception {
        Path file = root.resolve(path);
        Files.writeString(file, original);
        JsonNode read = output(invoke(tool(workspace, "read_file"), Map.of("path", path, "maxLines", 2)));
        String exact = read.get("content").stringValue();

        ToolResult patched = invoke(tool(workspace, "apply_patch"),
                Map.of("files", List.of(update(path, read.get("sha256").stringValue(), exact, replacement))));

        assertThat(patched.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(Files.readString(file)).isEqualTo(replacement + original.substring(exact.length()));
    }

    private static Tool tool(CodeWorkspace workspace, String name) {
        return workspace
            .tools()
            .stream()
            .filter(candidate -> candidate.spec().name().equals(name))
            .findFirst()
            .orElseThrow();
    }

    private static ToolResult invoke(Tool tool, Map<String, ?> arguments) {
        ToolInvocation invocation = invocation(tool, arguments);
        return tool
            .handler()
            .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
            .toCompletableFuture()
            .join();
    }

    private static ToolResult invokeFreeForm(Tool tool, String input) {
        ToolInvocation invocation = new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"),
                tool.spec().name(), ToolInput.freeForm(input), Map.of());
        return tool
            .handler()
            .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
            .toCompletableFuture()
            .join();
    }

    private static ToolInvocation invocation(Tool tool, Map<String, ?> arguments) {
        return new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), tool.spec().name(),
                ToolInput.json(CodeJson.write(arguments)), Map.of());
    }

    private static JsonNode output(ToolResult result) throws Exception {
        return JSON.readTree(result.structuredJson().orElseThrow());
    }

    private static Map<String, Object> update(String path, String expectedHash, String oldText, String newText) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", path);
        result.put("expectedSha256", expectedHash);
        result.put("replacements", List.of(Map.of("oldText", oldText, "newText", newText)));
        return result;
    }

    private static List<String> javaCommand(String... arguments) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(CommandFixture.class.getName());
        command.addAll(List.of(arguments));
        return command;
    }

    private static boolean fileContains(Path file, String value) {
        try {
            return Files.readString(file).contains(value);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean overwriteAfterCommit(Path file, AtomicBoolean injected) {
        if (!injected.get() && fileContains(file, "first after") && injected.compareAndSet(false, true)) {
            try {
                Files.writeString(file, "external change\n");
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }
        return injected.get();
    }

    private static boolean changeSecondAfterFirstCommit(Path first, Path second, AtomicBoolean injected) {
        if (!injected.get() && fileContains(first, "first after") && injected.compareAndSet(false, true)) {
            try {
                Files.writeString(second, "external change\n");
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }
        return false;
    }

    /**
     * Cross-platform child process used by command lifecycle tests.
     */
    public static final class CommandFixture {
        private CommandFixture() {
        }

        /**
         * @param arguments fixture mode and optional marker path
         */
        public static void main(String[] arguments) throws Exception {
            if (arguments[0].equals("private-java-directories")) {
                verifyPrivateJavaDirectories(arguments[1], arguments[2]);
                return;
            }
            if (arguments[0].equals("environment")) {
                System.out.println("PWD=" + System.getenv("PWD"));
                System.out.println("HOME=" + System.getenv("HOME"));
                System.out.println("MAVEN_OPTS=" + System.getenv("MAVEN_OPTS"));
                System.out.println("GRADLE_USER_HOME=" + System.getenv("GRADLE_USER_HOME"));
                System.out.println("JAVA_TOOL_OPTIONS=" + System.getenv("JAVA_TOOL_OPTIONS"));
                return;
            }
            if (arguments[0].equals("incomplete-utf8-at-eof")) {
                System.out.write(new byte[] {'a', (byte) 0xe7, (byte) 0x95});
                System.err.write(new byte[] {'b', (byte) 0xf0, (byte) 0x9f});
                return;
            }
            if (arguments[0].equals("echo-stdin")) {
                System.out.write(System.in.readAllBytes());
                return;
            }
            if (arguments[0].equals("settlement-output")) {
                System.err.print("fixture-stderr");
                System.err.flush();
                System.out.print("fixture-stdout");
                return;
            }
            if (arguments[0].equals("sleep-and-write")) {
                Thread.sleep(2_000);
                Files.writeString(Path.of(arguments[1]), "late", StandardCharsets.UTF_8);
                return;
            }
            if (arguments[0].equals("sleep-briefly")) {
                Thread.sleep(250);
                System.out.println("finished");
                return;
            }
            if (arguments[0].equals("signal-and-sleep")) {
                Files.writeString(Path.of(arguments[1]), "dispatched", StandardCharsets.UTF_8);
                Thread.sleep(10_000);
                return;
            }
            if (arguments[0].equals("large-output")) {
                System.out.print("x".repeat(400_000));
                return;
            }
            if (arguments[0].equals("large-sensitive-output")) {
                System.out.print("HEAD");
                System.out.print("a".repeat(200_000));
                System.out.print(arguments[1]);
                System.out.print("b".repeat(200_000));
                System.out.print("TAIL");
                return;
            }
            // Emit UTF-8 bytes independently of the child JVM locale.
            if (arguments[0].equals("large-utf8-output")) {
                System.out.write(("开头" + "界".repeat(150_000) + "结尾").getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (arguments[0].equals("live-utf8-output")) {
                System.out.write(("😀".repeat(1_000) + "结尾").getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (arguments[0].equals("write-and-return")) {
                Files.writeString(Path.of(arguments[1]), arguments[2], StandardCharsets.UTF_8);
                return;
            }
            if (arguments[0].equals("write-and-fail")) {
                Files.writeString(Path.of(arguments[1]), arguments[2], StandardCharsets.UTF_8);
                System.exit(7);
            }
            if (arguments[0].equals("controlled-child")) {
                Path release = Path.of(arguments[2]);
                Path pid = Path.of(arguments[3]);
                // Normal termination deliberately cannot finish until the test releases it.
                // A command whose root already exited must still escalate this child to force.
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        signal(pid.resolveSibling(pid.getFileName() + ".stopping"), "stopping");
                        awaitSignal(release);
                    } catch (Exception failure) {
                        throw new IllegalStateException(failure);
                    }
                }));
                signal(pid, Long.toString(ProcessHandle.current().pid()));
                awaitSignal(release);
                Files.writeString(Path.of(arguments[1]), "late", StandardCharsets.UTF_8);
                return;
            }
            if (arguments[0].equals("spawn-controlled-child")) {
                signal(Path.of(arguments[5]), Long.toString(ProcessHandle.current().pid()));
                new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                        System.getProperty("java.class.path"), CommandFixture.class.getName(), "controlled-child",
                        arguments[1], arguments[3], arguments[4])
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
                awaitSignal(Path.of(arguments[4]));
                if (!arguments[2].equals("-")) {
                    awaitSignal(Path.of(arguments[2]));
                }
                return;
            }
            if (arguments[0].equals("spawn-child-and-return")) {
                new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                        System.getProperty("java.class.path"), CommandFixture.class.getName(), "sleep-and-write",
                        arguments[1])
                    .start();
                Thread.sleep(500);
                return;
            }
            if (arguments[0].equals("spawn-detached-and-return")) {
                new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                        System.getProperty("java.class.path"), CommandFixture.class.getName(), "sleep-and-write",
                        arguments[1])
                    .start();
                return;
            }
            if (arguments[0].equals("fail")) {
                System.out.print("stdout-only");
                System.err.print("stderr-only");
                System.exit(7);
            }
            if (arguments[0].equals("assert-file-content")) {
                String actual = Files.readString(Path.of(arguments[1]), StandardCharsets.UTF_8);
                if (!actual.equals(arguments[2])) {
                    System.err.print("expected=" + arguments[2] + ", actual=" + actual);
                    System.exit(7);
                }
                System.out.print("ok");
                return;
            }
            if (arguments[0].equals("sleep")) {
                if (arguments.length > 1) signal(Path.of(arguments[1]), Long.toString(ProcessHandle.current().pid()));
                Thread.sleep(10_000);
            }
        }

        private static void verifyPrivateJavaDirectories(String expectedTemporary, String expectedHome)
                throws IOException {
            requireProperty("java.io.tmpdir", expectedTemporary);
            Path home = Path.of(expectedHome);
            requireProperty("java.util.prefs.userRoot", home.resolve(".java/.userPrefs").toString());
            requireProperty("java.util.prefs.systemRoot", home.resolve(".java/.systemPrefs").toString());
            if (System.getProperty("fixture.injected") != null) {
                throw new AssertionError("An execution directory became an extra JVM option");
            }
            Path temporary = Path.of(expectedTemporary).toRealPath();
            if (!Path.of(System.getenv("TMPDIR")).toRealPath().equals(temporary)) {
                throw new AssertionError("TMPDIR differs from the private execution directory");
            }
            Path file = null;
            Path directory = null;
            try {
                // Omit an explicit directory: both APIs must use the JVM's actual default.
                file = Files.createTempFile("longo-private-java-", ".tmp");
                directory = Files.createTempDirectory("longo-private-java-");
                if (!file.getParent().toRealPath().equals(temporary)
                        || !directory.getParent().toRealPath().equals(temporary)) {
                    throw new AssertionError("Default Java temporary files escaped the private execution directory");
                }
                Files.writeString(file, "temporary-file", StandardCharsets.UTF_8);
                Path marker = directory.resolve("marker.txt");
                Files.writeString(marker, "temporary-directory", StandardCharsets.UTF_8);
                if (!Files.readString(file).equals("temporary-file")
                        || !Files.readString(marker).equals("temporary-directory")) {
                    throw new AssertionError("Private Java temporary files are not readable and writable");
                }
            } finally {
                if (directory != null) {
                    Files.deleteIfExists(directory.resolve("marker.txt"));
                    Files.deleteIfExists(directory);
                }
                if (file != null) {
                    Files.deleteIfExists(file);
                }
            }
            System.out.print("PRIVATE_JAVA_DIRECTORIES_OK\n");
        }

        private static void requireProperty(String name, String expected) {
            if (!expected.equals(System.getProperty(name))) {
                throw new AssertionError(name + " differs from the private execution path");
            }
        }

        private static void signal(Path path, String value) throws IOException {
            Path pending = path.resolveSibling(path.getFileName() + ".pending");
            Files.writeString(pending, value, StandardCharsets.UTF_8);
            Files.move(pending, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }

        private static void awaitSignal(Path path) throws Exception {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            while (!Files.isRegularFile(path)) {
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Fixture signal did not arrive: " + path.getFileName());
                }
                Thread.sleep(10);
            }
        }
    }
}
