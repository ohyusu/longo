package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Validates Host-issued task metadata for complete and incomplete Product evidence.
 */
public final class ProductTaskMetadata {
    private static final String TASK_BRIEF_REVISION_METADATA = "compileflow.task-brief-revision";

    private ProductTaskMetadata() {
    }

    static CodePromptResolution withTaskBrief(CodePromptResolution prompt, AppProtocol.TaskBriefReadResult brief,
            boolean recovery) {
        boolean automaticSeed =
                brief.revision() == 1 && brief.successCriteria().isEmpty() && brief.constraints().isEmpty();
        if (brief.revision() == 0 || automaticSeed && !recovery) {
            return prompt;
        }
        StringBuilder context = new StringBuilder("\n\n<compileflow_task_brief revision=\"")
            .append(brief.revision())
            .append("\">\nObjective:\n")
            .append(brief.objective());
        if (!brief.successCriteria().isEmpty()) {
            context.append("\nSuccess criteria:");
            brief
                .successCriteria()
                .forEach(item -> context.append("\n- ").append(item.text()));
        }
        if (!brief.constraints().isEmpty()) {
            context.append("\nConstraints:");
            brief
                .constraints()
                .forEach(item -> context.append("\n- ").append(item.text()));
        }
        context.append("\n</compileflow_task_brief>");
        Map<String, String> metadata = new LinkedHashMap<>(prompt.messageMetadata());
        if (metadata.putIfAbsent(TASK_BRIEF_REVISION_METADATA, Long.toString(brief.revision())) != null) {
            throw new IllegalStateException("Prompt metadata already contains the reserved Task Brief revision");
        }
        return new CodePromptResolution(prompt.text() + context, metadata);
    }

    public static long taskBriefRevision(Map<String, String> metadata) {
        String value = metadata.get(TASK_BRIEF_REVISION_METADATA);
        if (value == null) {
            return 0;
        }
        try {
            long revision = Long.parseLong(value);
            if (revision < 1 || revision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("Task Brief revision is outside its safe range");
            }
            return revision;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Task Brief revision metadata is invalid", invalid);
        }
    }
}
