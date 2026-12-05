package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.code.CodeAgent;
import io.github.ohyusu.longo.code.CodeVerificationGuidance;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;

class CodeWorkspaceRuntimeTest {
    @TempDir
    Path root;

    @Test
    void sevenToolSchemasAndDiscoveryThenReadPassTheRealRuntime() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .build()) {
            ToolCall list =
                    new ToolCall(ToolCallId.of("list-1"), "list_files", """
                    {"glob":"pom.xml","kind":"FILES"}""");
            ToolCall read = new ToolCall(ToolCallId.of("read-1"), "read_file", "{\"path\":\"pom.xml\"}");
            assertThat(workspace.baselineJson())
                .contains("\"buildSystem\":\"maven\"")
                .contains("\"suggestedValidationArgv\":[\"mvn\",\"-q\",\"test\"]");
            ScriptedModel model = new ScriptedModel("scripted-code")
                .enqueue(
                        new ModelResponse(AgentMessage.assistant(MessageId.of("m1"), "", List.of(list)),
                                Optional.of("provider-m1"), ModelResponseStatus.COMPLETE, "tool_calls",
                                ModelUsage.zero(), Map.of()))
                .enqueue(toolTurn("m2", read))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("m3"), "Repository inspected",
                        List.of())));
            Agent agent = CodeAgent.create(model, workspace);
            assertThat(agent.version()).isEqualTo("0.1.1");
            assertThat(agent.instructions())
                .contains("Reply in the language used by the user's latest non-synthetic request",
                        "Host-generated recovery controls do not change",
                        "Preserve exact code, command, path, identifier, and diagnostic text",
                        "Use list_files to discover structure when", "search the relevant concept",
                        "identify the root cause and existing repository patterns", "Treat examples",
                        "as witnesses, not the whole input domain", "recursive/composite behavior",
                        "stop after the concrete semantic risks are covered",
                        "moves hardcoded policy, configuration, or runtime-refresh behavior",
                        "central configuration owner, refresh lifecycle", "constructor or dependency wiring",
                        "syntax-level usage", "not by itself evidence of the owning abstraction",
                        "stricter guard could reject legitimate uses", "uncertainty as a compatibility obligation",
                        "public construction and factory paths", "opt-out and diagnostic conventions",
                        "introducing or changing a method or constructor signature", "search every definition and",
                        "call site before the first mutation", "parameter position as part of the contract",
                        "place a new argument beside its", "semantic peers rather than appending",
                        "A passing suite that never", "compiles or invokes the new signature or option",
                        "narrowest bounded compilation or behavior probe",
                        "locate the earliest invalid state transition",
                        "require the proposed cause to explain every later symptom", "only repairs a",
                        "later symptom, retry path, or presentation layer",
                        "trace override priority and delegation order", "sibling regression means",
                        "not that the assertion is obsolete",
                        "emit independent edit_file calls together in one response", "Host executes writes in order",
                        "skips later writes after the first failure", "anchors depend on earlier",
                        "output in separate responses",
                        "Once the diff matches the task and that check covers the changed behavior",
                        "Product's finalization gate", "Compilation alone", "browser interaction gap",
                        "DOM and event wiring", "solely for extra confidence",
                        "Plan the validation path before the first mutation", "Keep private planning bounded",
                        "Tool loop promptly", "brief visible progress updates",
                        "one short sentence before the first Tool call", "update only at a meaningful phase boundary",
                        "Do not narrate routine reads", "do not repeat a generic", "working status",
                        "do not expose internal reason codes", "Tool call ids, or protocol identifiers",
                        "brief, factual final answer", "avoid walls of text", "do not restate the question",
                        "it once after the mutation instead of routinely preceding it", "with an equivalent targeted",
                        "Add an ad-hoc probe only for one named behavior",
                        "Keep every concrete semantic risk or required case", "obligation through delivery",
                        "never silently narrow a recursive or", "compare the diff and chosen check",
                        "run one bounded probe via", "run_command.stdin before the final recognized validation",
                        "Never run git add, git commit, git push", "Host has already performed this discovery",
                        "complete=true and discoveredFiles=0", "do not spend Tool calls searching for AGENTS.md",
                        "Host context marks an explicit recovery boundary", "matches its retained checkpoint",
                        "without rediscovering unchanged files", "UNKNOWN rather than failed")
                .doesNotContain("roughly 8-12 words", "roughly ten lines", "technical evidence");
            Agent legacy = CodeAgent.create(model, workspace, CodeVerificationGuidance.ACCEPTED_EVIDENCE);
            assertThat(legacy.instructions())
                .contains("Once it succeeds, stop", "without quoting that field to the user")
                .doesNotContain("the Product's finalization gate remains authoritative",
                        "MAVEN_COMPILE only establishes");
            AgentRunnerOptions options = AgentRunnerOptions.builder().build();

            try (AgentRunner runner = AgentRunners.create(options)) {
                AgentResult result = runner.run(agent, AgentRequest.text("Inspect pom.xml"));

                assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
                assertThat(result.text()).isEqualTo("Repository inspected");
                assertThat(model.requests()).hasSize(3);
                assertThat(model.requests().get(0).tools())
                    .extracting(tool -> tool.name())
                    .containsExactly("read_file", "read_files", "list_files", "search_files", "edit_file", "write_file",
                            "apply_patch", "run_command");
                assertThat(model.requests().get(0).tools())
                    .filteredOn(tool -> tool.name().equals("run_command"))
                    .singleElement()
                    .satisfies(tool -> assertThat(tool.description())
                        .contains("Product finalization separately decides", "MAVEN_COMPILE cannot cover"));
                assertThat(model.requests().get(0).tools())
                    .filteredOn(tool -> tool.name().equals("apply_patch"))
                    .singleElement()
                    .satisfies(tool -> assertThat(tool.description()).contains("delete a bounded regular file"));
                assertThat(model.requests().get(1).messages()).anySatisfy(message -> {
                    assertThat(message.inResponseTo()).contains(ToolCallId.of("list-1"));
                    assertThat(structuredJson(message)).isPresent();
                    String structuredJson = structuredJson(message).orElseThrow();
                    assertThat(structuredJson).contains("pom.xml");
                    assertThat(structuredJson).contains("\"coverage\":\"COMPLETE\"");
                });
                assertThat(model.requests().get(2).messages()).anySatisfy(message -> {
                    assertThat(message.inResponseTo()).contains(ToolCallId.of("read-1"));
                    assertThat(structuredJson(message)).isPresent();
                });
            }
        }
    }

    @Test
    void simpleWriteFileCreatesAndReplacesOneFileWithExactPreconditions() throws Exception {
        Path file = root.resolve("game.js");
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("write-file")
                .enqueue(
                        toolTurn("m1",
                                call("create", "write_file",
                                        Map.of("path", "game.js", "expectedSha256", "absent", "content",
                                                "const game = 1;\n"))))
                .enqueue(
                        toolTurn("m2",
                                call("replace", "write_file",
                                        Map.of("path", "game.js", "expectedSha256",
                                                CodeDigests.sha256("const game = 1;\n"), "content", "const game = 2;\n"))))
                .enqueue(finalTurn("m3", "File written"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(Files.readString(file)).isEqualTo("const game = 2;\n");
            assertObservation(model.requests().get(1), "create", "SUCCEEDED", "");
            assertObservation(model.requests().get(2), "replace", "SUCCEEDED", "");
        }
    }

    @Test
    void completeReadsAuthorizeReplacementThroughThePublicRunner() throws Exception {
        List<String> originals = List.of("first\r\n你好\r\n", "\uFEFFfirst\nsecond\n", "");
        for (int index = 0; index < originals.size(); index++) {
            String path = "complete-" + index + ".txt";
            String original = originals.get(index);
            Files.writeString(root.resolve(path), original);
            try (CodeWorkspace workspace = workspace()) {
                ScriptedModel model = new ScriptedModel("complete-read")
                    .enqueue(toolTurn("m1", call("read", "read_file", Map.of("path", path))))
                    .enqueue(toolTurn("m2", call("replace", "write_file",
                            Map.of("path", path, "expectedSha256", CodeDigests.sha256(original),
                                    "content", "replacement\n"))))
                    .enqueue(finalTurn("m3", "File replaced"));

                AgentResult result = run(workspace, model);

                assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
                assertObservation(model.requests().get(1), "read", "SUCCEEDED", "");
                assertObservation(model.requests().get(2), "replace", "SUCCEEDED", "");
                assertThat(Files.readString(root.resolve(path))).isEqualTo("replacement\n");
            }
        }
    }

    @Test
    void partialReadDoesNotAuthorizeFullFileReplacement() throws Exception {
        assertIncompleteEvidenceCannotReplaceFile("read_file",
                Map.of("path", "guarded.js", "maxLines", 1));
    }

    @Test
    void searchMatchDoesNotAuthorizeFullFileReplacement() throws Exception {
        assertIncompleteEvidenceCannotReplaceFile("search_files",
                Map.of("path", "guarded.js", "query", "exposed", "regex", false));
    }

    private void assertIncompleteEvidenceCannotReplaceFile(String evidenceTool,
            Map<String, ?> evidenceArguments) throws Exception {
        Path file = root.resolve("guarded.js");
        String original = "const exposed = 1;\nconst keep = 2;\n";
        Files.writeString(file, original);
        String hash = CodeDigests.sha256(original);
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("full-replacement-guard")
                .enqueue(toolTurn("m1", call("inspect", evidenceTool, evidenceArguments)))
                .enqueue(toolTurn("m2", call("replace", "write_file",
                        Map.of("path", "guarded.js", "expectedSha256", hash,
                                "content", "const exposed = 3;\n"))))
                .enqueue(finalTurn("m3", "Stopped after the replacement feedback"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertObservation(model.requests().get(1), "inspect", "SUCCEEDED", "");
            assertThat(structuredJson(toolObservation(model.requests().get(1), "inspect")).orElseThrow())
                .contains(hash)
                .doesNotContain("const keep = 2;");
            assertThat(Files.readString(file)).isEqualTo(original);
            assertObservation(model.requests().get(2), "replace", "KNOWN_FAILURE",
                    "code.full-replacement-evidence-required");
        }
    }

    @Test
    void verificationGuidanceArmBindsBothAgentAndCommandToolDisclosure() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        try (CodeWorkspace workspace =
                CodeWorkspace.builder(root).verificationGuidance(CodeVerificationGuidance.ACCEPTED_EVIDENCE).build()) {
            ScriptedModel model = new ScriptedModel("legacy-verification-guidance");
            Agent agent = CodeAgent.create(model, workspace, CodeVerificationGuidance.ACCEPTED_EVIDENCE);

            assertThat(agent.instructions())
                .contains("Once it succeeds, stop", "without quoting that field to the user")
                .doesNotContain("the Product's finalization gate remains authoritative");
            assertThat(workspace.tools())
                .filteredOn(tool -> tool.spec().name().equals("run_command"))
                .singleElement()
                .satisfies(tool -> assertThat(tool.spec().description())
                    .contains("system instructions require accepted=true")
                    .doesNotContain("Product finalization separately decides", "MAVEN_COMPILE cannot cover"));
        }
    }

    @Test
    void evidenceConvergenceArmTreatsFailedValidationAsEvidenceInsteadOfAReasonToManufactureProbes() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        try (CodeWorkspace workspace =
                CodeWorkspace
            .builder(root)
            .verificationGuidance(CodeVerificationGuidance.EVIDENCE_CONVERGENCE)
            .build()) {
            Agent agent = CodeAgent.create(new ScriptedModel("evidence-convergence"), workspace,
                    CodeVerificationGuidance.EVIDENCE_CONVERGENCE);

            assertThat(agent.instructions())
                .contains("When a relevant repository check fails", "a conflicting old expectation",
                        "stop adding equivalent probes", "Never keep",
                        "calling tools merely to change a private acceptance field", "make it unique",
                        "across the whole file", "enclosing method signature")
                .doesNotContain("submit_result", "finish tool");
            assertThat(workspace.tools())
                .filteredOn(tool -> tool.spec().name().equals("run_command"))
                .singleElement()
                .satisfies(tool -> assertThat(tool.spec().description())
                    .contains("Product finalization separately decides", "MAVEN_COMPILE cannot cover")
                    .doesNotContain("failed relevant repository check", "manufacturing passing ad-hoc probes",
                            "submit_result"));
            assertThat(workspace.tools())
                .filteredOn(tool -> tool.spec().name().equals("apply_patch"))
                .singleElement()
                .satisfies(tool -> assertThat(tool.spec().description())
                    .contains("occur once in the whole file", "enclosing method signature"));
        }
    }

    @Test
    void strictEvidenceConvergenceTreatsRelevantSiblingFailuresAsCompatibilityEvidence() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .verificationGuidance(CodeVerificationGuidance.EVIDENCE_CONVERGENCE_STRICT)
            .build()) {
            Agent agent = CodeAgent.create(new ScriptedModel("strict-evidence-convergence"), workspace,
                    CodeVerificationGuidance.EVIDENCE_CONVERGENCE_STRICT);

            assertThat(agent.instructions())
                .contains("relevant existing test failure remains compatibility evidence",
                        "Do not label the assertion stale", "override/delegation boundary",
                        "non-conflicting sibling tests pass together", "report the task as unresolved")
                .doesNotContain("Preserve the task-correct patch");
            assertThat(workspace.tools())
                .filteredOn(tool -> tool.spec().name().equals("run_command"))
                .singleElement()
                .satisfies(tool -> assertThat(tool.spec().description())
                    .contains("Product finalization separately decides", "MAVEN_COMPILE cannot cover")
                    .doesNotContain("relevant existing test failure", "dismiss it as stale",
                            "substitute an unrelated passing selector", "override/delegation boundary"));
        }
    }

    @Test
    void missingReadIsFeedbackAndTheModelCorrectsThePath() throws Exception {
        Files.writeString(root.resolve("actual.txt"), "answer\n");
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("correct-read")
                .enqueue(toolTurn("m1", call("missing", "read_file", Map.of("path", "missing.txt"))))
                .enqueue(toolTurn("m2", call("actual", "read_file", Map.of("path", "actual.txt"))))
                .enqueue(finalTurn("m3", "Read corrected"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(model.requests()).hasSize(3);
            assertObservation(model.requests().get(1), "missing", "KNOWN_FAILURE", "code.read-rejected");
            assertObservation(model.requests().get(2), "actual", "SUCCEEDED", "");
        }
    }

    @Test
    void staleShaIsFeedbackAndTheModelRereadsBeforePatching() throws Exception {
        Path file = root.resolve("stale.txt");
        Files.writeString(file, "current\n");
        String currentHash = CodeDigests.sha256(Files.readAllBytes(file));
        String staleHash = CodeDigests.sha256("stale\n");
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("correct-sha")
                .enqueue(
                        toolTurn("m1",
                                call("stale-patch", "apply_patch", patch("stale.txt", staleHash, "current", "fixed"))))
                .enqueue(toolTurn("m2", call("reread", "read_file", Map.of("path", "stale.txt"))))
                .enqueue(
                        toolTurn("m3",
                                call("fresh-patch", "apply_patch", patch("stale.txt", currentHash, "current", "fixed"))))
                .enqueue(finalTurn("m4", "Patch verified"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(Files.readString(file)).isEqualTo("fixed\n");
            assertThat(model.requests()).hasSize(4);
            assertObservation(model.requests().get(1), "stale-patch", "KNOWN_FAILURE", "code.patch-rejected");
            assertObservation(model.requests().get(2), "reread", "SUCCEEDED", "");
            assertThat(structuredJson(toolObservation(model.requests().get(2), "reread")).orElseThrow()).contains(
                    currentHash);
        }
    }

    @Test
    void targetedPatchAndEmptyCommandCwdAvoidRedundantTransportFailures() throws Exception {
        Path file = root.resolve("status.txt");
        Files.writeString(file, "broken\n");
        List<String> command = javaCommand("assert-file-content", file.toString(), "fixed\n");
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("lean-edit-command")
                .enqueue(
                        toolTurn("m1",
                                call("fix", "apply_patch",
                                        Map.of("files",
                                                List.of(Map.of("path", "status.txt", "replacements",
                                                        List.of(Map.of("oldText", "broken", "newText", "fixed"))))))))
                .enqueue(toolTurn("m2", call("verify", "run_command", Map.of("argv", command, "cwd", ""))))
                .enqueue(finalTurn("m3", "Patch verified"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(Files.readString(file)).isEqualTo("fixed\n");
            assertObservation(model.requests().get(1), "fix", "SUCCEEDED", "");
            assertObservation(model.requests().get(2), "verify", "SUCCEEDED", "");
        }
    }

    @Test
    void modelCanDeleteGeneratedBinaryThroughTheExistingPatchTool() throws Exception {
        Path binary = root.resolve("Generated.class");
        byte[] content = new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe, 0, 1};
        Files.write(binary, content);
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("binary-cleanup")
                .enqueue(
                        toolTurn("m1",
                                call("delete-binary", "apply_patch",
                                        Map.of("files",
                                                List.of(Map.of("operation", "delete", "path", "Generated.class",
                                                        "expectedSha256", CodeDigests.sha256(content)))))))
                .enqueue(finalTurn("m2", "Generated probe removed"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(binary).doesNotExist();
            assertObservation(model.requests().get(1), "delete-binary", "SUCCEEDED", "");
        }
    }

    @Test
    void ambiguousPatchIsFeedbackAndMoreContextMakesItExact() throws Exception {
        Path file = root.resolve("ambiguous.txt");
        Files.writeString(file, "key=old\nkey=old\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(file));
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("correct-context")
                .enqueue(
                        toolTurn("m1",
                                call("ambiguous", "apply_patch", patch("ambiguous.txt", hash, "key=old", "key=new"))))
                .enqueue(toolTurn("m2", call("inspect", "read_file", Map.of("path", "ambiguous.txt"))))
                .enqueue(
                        toolTurn("m3",
                                call("exact", "apply_patch",
                                        patch("ambiguous.txt", hash, "key=old\nkey=old", "key=new\nkey=old"))))
                .enqueue(finalTurn("m4", "Context corrected"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(Files.readString(file)).isEqualTo("key=new\nkey=old\n");
            assertObservation(model.requests().get(1), "ambiguous", "KNOWN_FAILURE", "code.patch-rejected");
            assertObservation(model.requests().get(3), "exact", "SUCCEEDED", "");
        }
    }

    @Test
    void failingCommandIsFeedbackThenPatchAndRerunComplete() throws Exception {
        Path file = root.resolve("status.txt");
        Files.writeString(file, "broken\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(file));
        List<String> command = javaCommand("assert-file-content", file.toString(), "fixed\n");
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("correct-command")
                .enqueue(toolTurn("m1", call("test-fails", "run_command", Map.of("argv", command))))
                .enqueue(toolTurn("m2", call("fix", "apply_patch", patch("status.txt", hash, "broken", "fixed"))))
                .enqueue(toolTurn("m3", call("test-passes", "run_command", Map.of("argv", command))))
                .enqueue(finalTurn("m4", "Tests pass"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("Tests pass");
            assertThat(Files.readString(file)).isEqualTo("fixed\n");
            assertObservation(model.requests().get(1), "test-fails", "KNOWN_FAILURE", "code.command-exit-7");
            assertObservation(model.requests().get(3), "test-passes", "SUCCEEDED", "");
        }
    }

    @Test
    void postDispatchUnknownStopsWithoutRetryOrAnotherModelTurn() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.STDOUT_READ) {
                    throw new IOException("injected reader failure");
                }
            })
            .build()) {
            ScriptedModel model = new ScriptedModel("unknown-command")
                .enqueue(toolTurn("m1", call("unknown", "run_command", Map.of("argv", javaCommand("environment")))));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.TOOL_OUTCOME_UNKNOWN);
            assertThat(model.requests()).hasSize(1);
            assertThat(workspace.evidenceJson()).contains("UNKNOWN_AFTER_DISPATCH", "CAPTURE_FAILED");
        }
    }

    @Test
    void largeCommandArtifactDoesNotEnterTheNextModelContext() throws Exception {
        String protectedMiddle = "PROTECTED-MIDDLE-OUTPUT-7f83";
        try (CodeWorkspace workspace = workspace()) {
            ScriptedModel model = new ScriptedModel("bounded-command")
                .enqueue(
                        toolTurn("m1",
                                call("large", "run_command",
                                        Map.of("argv", javaCommand("large-sensitive-output", protectedMiddle)))))
                .enqueue(finalTurn("m2", "Output retained safely"));

            AgentResult result = run(workspace, model);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            AgentMessage observation = toolObservation(model.requests().get(1), "large");
            assertThat(structuredJson(observation).orElseThrow())
                .contains("artifact://", "bytes omitted", "HEAD", "TAIL")
                .doesNotContain(protectedMiddle)
                .doesNotContain(workspace.artifactDirectory().toString());
            assertThat(observation.toolResultPayload().orElseThrow().requireTextOnly())
                .doesNotContain(protectedMiddle)
                .doesNotContain(workspace.artifactDirectory().toString());
        }
    }

    private CodeWorkspace workspace() throws Exception {
        return CodeWorkspace.builder(root).artifactDirectory(root.resolve(".artifacts")).build();
    }

    private static AgentResult run(CodeWorkspace workspace, ScriptedModel model) {
        Agent agent = CodeAgent.create(model, workspace);
        AgentRunnerOptions options = AgentRunnerOptions.builder().build();
        try (AgentRunner runner = AgentRunners.create(options)) {
            return runner.run(agent, AgentRequest.text("Correct the repository"));
        }
    }

    private static ToolCall call(String id, String tool, Map<String, ?> arguments) {
        return new ToolCall(ToolCallId.of(id), tool, CodeJson.write(arguments));
    }

    private static ModelResponse toolTurn(String id, ToolCall call) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), "", List.of(call)));
    }

    private static ModelResponse finalTurn(String id, String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), text, List.of()));
    }

    private static Map<String, Object> patch(String path, String hash, String oldText, String newText) {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("path", path);
        file.put("expectedSha256", hash);
        file.put("replacements", List.of(Map.of("oldText", oldText, "newText", newText)));
        return Map.of("files", List.of(file));
    }

    private static void assertObservation(ModelRequest request, String callId, String outcome, String errorCode) {
        AgentMessage observation = toolObservation(request, callId);
        assertThat(observation.toolResult().orElseThrow().outcome().name()).isEqualTo(outcome);
        assertThat(observation.toolResult().orElseThrow().disposition().name()).isEqualTo("CONTINUE");
        assertThat(observation.toolResult().orElseThrow().errorCode()).isEqualTo(errorCode);
    }

    private static AgentMessage toolObservation(ModelRequest request, String callId) {
        return request
            .messages()
            .stream()
            .filter(message -> message.role() == MessageRole.TOOL)
            .filter(message -> message.inResponseTo().equals(Optional.of(ToolCallId.of(callId))))
            .findFirst()
            .orElseThrow();
    }

    private static Optional<String> structuredJson(AgentMessage message) {
        return message
            .toolResultPayload()
            .flatMap(ToolResultPayload::structuredJson);
    }

    private static List<String> javaCommand(String... arguments) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(CodeWorkspaceTest.CommandFixture.class.getName());
        command.addAll(List.of(arguments));
        return List.copyOf(command);
    }
}
