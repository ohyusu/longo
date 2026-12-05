package io.github.ohyusu.longo.producthost.delivery;

import java.io.File;
import java.util.Arrays;
import java.util.Locale;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.producthost.workspace.ProductManagedWorktreeService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class ProductGitDeliveryRouterTest {
    @TempDir
    Path temporary;

    @Test
    void reconciliationRetainsSourceReceiptWithoutInventingTargetDelivery() throws Exception {
        forkScenario("observe");
    }

    @Test
    void unconfiguredManagedAuthorityRefusesBeforeSourceCommit() throws Exception {
        forkScenario("dirty");
    }

    @Test
    void aProvenReceiptDoesNotInventAHeadWhenTheFinalObservationFails() throws Exception {
        forkScenario("head-unavailable");
    }

    @Test
    void reopeningPreservesOriginalSourceReceiptWithoutClaimingCompletion() throws Exception {
        forkScenario("reopen");
    }

    private void forkScenario(String scenario) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Path bin = Files.createDirectories(temporary.resolve("bin"));
        Path realGit = Arrays
            .stream(System.getenv("PATH").split(File.pathSeparator))
            .map(directory -> Path.of(directory).resolve("git"))
            .filter(Files::isExecutable)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Git is required for the handoff integration test"));
        Files.writeString(bin.resolve("real-git"), realGit.toAbsolutePath() + "\n");
        Files.writeString(bin.resolve("repository"), temporary.resolve("repository").toString() + "\n");
        if (scenario.equals("dirty")) {
            Files.createFile(bin.resolve("dirty-after-merge"));
        }
        Path wrapper = bin.resolve("git");
        Files.writeString(wrapper,
                """
                #!/bin/sh
                fixture_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
                real_git=$(cat "$fixture_dir/real-git")
                is_merge=false
                is_head=false
                for argument in "$@"; do
                  if [ "$argument" = "--ff-only" ]; then is_merge=true; fi
                  if [ "$argument" = "HEAD^{commit}" ]; then is_head=true; fi
                done
                if [ "$is_head" = true ] && [ -f "$fixture_dir/head-read-budget" ]; then
                  printf 'head\\n' >> "$fixture_dir/head-reads"
                  remaining=$(cat "$fixture_dir/head-read-budget")
                  if [ "$remaining" -le 0 ]; then exit 1; fi
                  printf '%s\\n' "$((remaining - 1))" > "$fixture_dir/head-read-budget"
                fi
                if [ "$is_merge" = false ]; then exec "$real_git" "$@"; fi
                printf 'merge\\n' >> "$fixture_dir/mutations"
                "$real_git" "$@"
                result=$?
                if [ "$result" -eq 0 ] && [ -f "$fixture_dir/dirty-after-merge" ]; then
                  repository=$(cat "$fixture_dir/repository")
                  printf 'independent change after merge\\n' > "$repository/external-after-merge.txt"
                fi
                exit "$result"
                """);
        assertThat(wrapper.toFile().setExecutable(true, true)).isTrue();
        Path log = temporary.resolve("probe.log");
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ProductGitDeliveryRouterTest.class.getName(), scenario,
                temporary.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
        builder.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        Process process = builder.start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Handoff integration probe timed out: " + Files.readString(log));
        }
        assertThat(process.exitValue()).as(Files.readString(log)).isZero();
    }

    public static void main(String[] arguments) throws Exception {
        runScenario(arguments[0], Path.of(arguments[1]));
    }

    private static void runScenario(String scenario, Path root) throws Exception {
        Path repository = Files.createDirectory(root.resolve("repository"));
        git(repository, "init", "-b", "main");
        git(repository, "config", "user.name", "CompileFlow Test");
        git(repository, "config", "user.email", "compileflow@example.test");
        git(repository, "config", "commit.gpgSign", "false");
        Files.createDirectories(repository.resolve("src"));
        String before = "class OrderService { int retries = 2; }\n";
        String after = "class OrderService { int retries = 3; }\n";
        Files.writeString(repository.resolve("src/OrderService.java"), before);
        git(repository, "add", ".");
        git(repository, "commit", "-m", "baseline");
        String initialHead = git(repository, "rev-parse", "HEAD").strip();
        SessionId session = SessionId.of("session-router-handoff");
        RunId run = RunId.of("run-router-handoff");
        ProductManagedWorktreeService worktrees =
                new ProductManagedWorktreeService(repository, root.resolve("worktrees"));
        AppProtocol.ManagedWorktreeCreateResult created = worktrees.create(session);
        ProductExecutionEnvironment environment =
                ProductExecutionEnvironment.worktree(Path.of(created.workspacePath()), session);
        Files.writeString(environment.workspace().resolve("src/OrderService.java"), after);

        ProductRunEvidenceStore evidence = new ProductRunEvidenceStore(root.resolve("evidence"), repository);
        Map<String, Object> verification = Map.of("required", true, "relation", "CURRENT", "kind", "TEST",
                "commandDigest", "a".repeat(64), "workspaceDigest", "b".repeat(64), "currentWorkspaceDigest",
                "b".repeat(64), "scopeComplete", true, "evidenceComplete", true, "admitted", true);
        Map<String, Object> data = Map.ofEntries(Map.entry("status", "COMPLETED"),
                Map.entry("reasonCode", "code.completed"), Map.entry("runtimeTermination", "COMPLETED"),
                Map.entry("changeCount", 1), Map.entry("changeEvidenceTruncated", false),
                Map.entry("verification", verification), Map.entry("artifacts", List.of()),
                Map.entry("approvalReceipts", List.of()));
        evidence.write(
                new CodeSessionRunEvidence(session, 2, run, Instant.now(), CodeSessionRunEvidence.TerminalType.COMPLETED,
                        data,
                        List.of(
                                new CodeWorkspaceDiffEntry("src/OrderService.java", sha256(before), sha256(after), -1,
                                        -1, "", "", 0, false, CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,
                                        "No retained patch artifact in this fixture"))));
        ProductSessionStore sessions = new ProductSessionStore(root.resolve("sessions"), repository,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "deepseek-flash", "auto", 384_000, ProductModelProfile.OutputBudgetMode.FIXED));
        ProductGitDeliveryRouter router = new ProductGitDeliveryRouter(ignored -> environment, evidence,
                Optional.empty(), Optional.empty(), sessions, repository);
        ProductGitDeliveryService source =
                new ProductGitDeliveryService(environment.workspace(), evidence, Optional.empty(), AppProtocol.GitDeliveryTargetKind.MANAGED);
        AppProtocol.GitDeliveryPreviewParams previewParams =
                new AppProtocol.GitDeliveryPreviewParams(session.value(), run.value());
        AppProtocol.GitDeliveryPreviewResult preview = source.preview(previewParams);
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        AppProtocol.GitDeliveryCommitParams params = new AppProtocol.GitDeliveryCommitParams(UUID
                    .randomUUID()
                    .toString(), session.value(), run.value(), preview.headOid(), preview.treeOid(),
                preview.previewDigest(), "Apply verified change");

        if (scenario.equals("head-unavailable")) {
            AppProtocol.GitDeliveryCommitResult sourceCommit = source.commit(params);
            assertThat(sourceCommit.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
            // Receipt discovery can observe the commit; the subsequent current-HEAD read fails.
            Files.writeString(root.resolve("bin/head-read-budget"), "1\n");
            AppProtocol.GitDeliveryCommitResult observed = source.reconcile(params);
            assertThat(observed.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED);
            assertThat(observed.receipt()).isEqualTo(sourceCommit.receipt());
            assertThat(observed.currentHeadOid()).isEmpty();
            assertThat(Files.readAllLines(root.resolve("bin/head-reads"))).hasSize(2);
            assertThat(mutations(root)).isZero();
        } else if (scenario.equals("observe") || scenario.equals("reopen")) {
            AppProtocol.GitDeliveryCommitResult sourceCommit = source.commit(params);
            assertThat(sourceCommit.deliveryComplete()).isFalse();
            if(scenario.equals("reopen"))router=new ProductGitDeliveryRouter(ignored -> environment, evidence,
                    Optional.empty(),Optional.empty(),sessions,repository);
            AppProtocol.GitDeliveryCommitResult observed=router.reconcile(params);
            assertThat(observed.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED);
            assertThat(observed.receipt()).isEqualTo(sourceCommit.receipt());
            assertThat(observed.deliveryComplete()).isFalse();
            assertThat(observed.targetHandoff().status()).isEqualTo(AppProtocol.GitTargetHandoffStatus.UNKNOWN);
            AppProtocol.GitDeliveryCommitResult explicit=router.commit(params);
            assertThat(explicit.receipt()).isEqualTo(sourceCommit.receipt());
            assertThat(explicit.deliveryComplete()).isFalse();
            assertThat(router.previewPush(new AppProtocol.GitPushPreviewParams(session.value(),run.value())).reasonCode()).isEqualTo("git.delivery-incomplete");
            assertThat(router.committedRuns(java.util.Set.of(new ProductGitDeliveryService.DeliveryRun(session,run)))).isEmpty();
            assertThat(git(repository,"rev-parse","HEAD").strip()).isEqualTo(initialHead);
            assertThat(mutations(root)).isZero();
        } else {
            AppProtocol.GitDeliveryCommitResult result=router.commit(params);
            assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED);
            assertThat(result.reasonCode()).isEqualTo("git.managed-delivery-unavailable");
            assertThat(result.receipt()).isEmpty();
            assertThat(git(repository,"rev-parse","HEAD").strip()).isEqualTo(initialHead);
            assertThat(mutations(root)).isZero();
        }
        System.out.println("scenario=" + scenario + " passed; handoff_mutations=" + mutations(root));
    }

    private static int mutations(Path root) throws Exception {
        Path count = root.resolve("bin/mutations");
        return Files.exists(count) ? Files.readAllLines(count).size() : 0;
    }

    private static String git(Path repository, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        GitProcessBoundary.isolate(builder);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException("Git failed: " + output);
        }
        return output;
    }

    private static String sha256(String value) throws Exception {
        return HexFormat
            .of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
