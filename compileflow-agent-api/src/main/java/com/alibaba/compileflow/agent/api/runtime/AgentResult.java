package com.alibaba.compileflow.agent.api.runtime;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.model.StructuredOutput;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable terminal result of an agent run. */
public record AgentResult(
        RunId runId,
        RunTermination termination,
        String text,
        Optional<StructuredOutput> structuredOutput,
        List<AgentMessage> messages,
        ModelUsage usage,
        Instant startedAt,
        Instant finishedAt,
        Map<String, String> metadata) {

    /**
     * Validates and freezes a terminal run result.
     *
     * @param runId run identity
     * @param termination classified terminal outcome
     * @param text committed final text, or empty when no answer committed
     * @param structuredOutput optional validated structured result
     * @param messages authoritative in-run transcript
     * @param usage cumulative provider usage
     * @param startedAt run start time
     * @param finishedAt run completion time
     * @param metadata terminal reason facts
     */
    public AgentResult {
        runId = Objects.requireNonNull(runId, "runId");
        termination = Objects.requireNonNull(termination, "termination");
        text = AgentApiValues.requireContent(text, "text", 4_194_304);
        structuredOutput = Objects.requireNonNull(
                structuredOutput, "structuredOutput");
        messages = AgentApiValues.immutableList(messages, "messages");
        usage = Objects.requireNonNull(usage, "usage");
        startedAt = Objects.requireNonNull(startedAt, "startedAt");
        finishedAt = Objects.requireNonNull(finishedAt, "finishedAt");
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
        if (finishedAt.isBefore(startedAt)) {
            throw new IllegalArgumentException(
                    "finishedAt cannot be before startedAt");
        }
    }

    /**
     * Creates a result without structured output.
     *
     * @param runId run identity
     * @param termination classified terminal outcome
     * @param text committed final text
     * @param messages authoritative in-run transcript
     * @param usage cumulative provider usage
     * @param startedAt run start time
     * @param finishedAt run completion time
     * @param metadata terminal reason facts
     */
    public AgentResult(
            RunId runId,
            RunTermination termination,
            String text,
            List<AgentMessage> messages,
            ModelUsage usage,
            Instant startedAt,
            Instant finishedAt,
            Map<String, String> metadata) {
        this(
                runId,
                termination,
                text,
                Optional.empty(),
                messages,
                usage,
                startedAt,
                finishedAt,
                metadata);
    }
}
