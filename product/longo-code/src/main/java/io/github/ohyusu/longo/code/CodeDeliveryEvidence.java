package io.github.ohyusu.longo.code;

import java.util.ArrayList;
import java.util.List;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence.ProductSnapshot;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared, deterministic delivery-evidence calculations.
 */
public final class CodeDeliveryEvidence {
    private CodeDeliveryEvidence() {
    }

    static Map<String, String> mergedChanges(CodeWorkspace workspace, ProductSnapshot snapshot,
            CodeDeliveryRecoveryState recovery) {
        if (recovery == null) {
            return snapshot.changedFiles();
        }
        LinkedHashMap<String, String> originals = new LinkedHashMap<>(recovery.originalFiles());
        workspace.openingFileStates(snapshot.changedFiles().keySet()).forEach(originals::putIfAbsent);
        LinkedHashMap<String, String> merged = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : originals.entrySet()) {
            String current = snapshot.currentTree().fileDigests().get(entry.getKey());
            if (current == null && !snapshot.currentTree().complete()) {
                continue;
            }
            String currentState = current == null ? "absent" : current;
            if (!entry.getValue().equals(currentState)) {
                merged.put(entry.getKey(), currentState);
            }
        }
        return Map.copyOf(merged);
    }

    /** Whether the verifier covers every path in the proposed delivery. */
    public static boolean validationCoversChanges(String kind, Iterable<String> scopes, Set<String> changedPaths) {
        List<String> exactScopes = new ArrayList<>();
        scopes.forEach(exactScopes::add);
        if (changedPaths.isEmpty() || exactScopes.isEmpty()) {
            return false;
        }
        if ((kind.equals("MAVEN_COMPILE") || kind.equals("GRADLE_COMPILE"))
                && changedPaths.stream().anyMatch(CodeDeliveryEvidence::isJvmSource)) {
            return false;
        }
        if (kind.equals("JAVA_COMPILE")) {
            return exactScopes.containsAll(changedPaths);
        }
        if (kind.equals("GIT_DIFF_CHECK")) {
            return exactScopes.containsAll(changedPaths)
                    && changedPaths.stream().noneMatch(CodeDeliveryEvidence::requiresBuildValidation);
        }
        if (kind.equals("NODE_TEST") && changedPaths.stream().anyMatch(path ->
                !path.toLowerCase(Locale.ROOT).matches(".*\\.(?:[cm]?js|jsx|[cm]?ts|tsx|html|css|json)"))) {
            return false;
        }
        if (!kind.equals("MAVEN") && !kind.equals("MAVEN_COMPILE") && !kind.equals("GRADLE")
                && !kind.equals("GRADLE_COMPILE") && !kind.equals("PROJECT_VERIFY_SCRIPT") && !kind.equals("NODE_TEST")) {
            return false;
        }
        return changedPaths
            .stream()
            .allMatch(path -> exactScopes
                .stream()
                .anyMatch(scope -> directoryContains(scope, path)));
    }

    private static boolean directoryContains(String scope, String path) {
        return scope.equals(".") || path.equals(scope) || path.startsWith(scope + "/");
    }

    private static boolean requiresBuildValidation(String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        String fileName = normalized.substring(normalized.lastIndexOf('/') + 1);
        return normalized.endsWith(".java") || normalized.endsWith(".kt") || normalized.endsWith(".kts")
                || normalized.endsWith(".groovy") || normalized.endsWith(".scala") || fileName.equals("pom.xml")
                || fileName.equals("build.gradle") || fileName.equals("build.gradle.kts")
                || fileName.equals("settings.gradle") || fileName.equals("settings.gradle.kts");
    }

    static boolean isJvmSource(String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        return normalized.endsWith(".java") || normalized.endsWith(".kt") || normalized.endsWith(".kts")
                || normalized.endsWith(".groovy") || normalized.endsWith(".scala");
    }
}
