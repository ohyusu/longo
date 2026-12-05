package io.github.ohyusu.longo.harness.step;

import java.util.ArrayList;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CanonicalProviderRequestEvidenceTest {
    @Test
    void metadataCannotImpersonateAnAdditionalLegalMessage() throws Exception {
        var system = AgentMessage.system(MessageId.of("s"), "instructions");
        var a = new ModelRequest(List.of(system,
                        AgentMessage
                            .builder(MessageId.of("u"), MessageRole.USER)
                            .text("hello")
                            .metadata(Map.of("0", "USER", "1", "text", "z", ""))
                            .build()), List.of(), Map.of());
        var b = new ModelRequest(List.of(system, AgentMessage.user(MessageId.of("u"), "hello"),
                        AgentMessage.user(MessageId.of("0"), "z")), List.of(), Map.of());
        AgentTranscript.effectiveModelContext(a.messages());
        AgentTranscript.effectiveModelContext(b.messages());
        assertThat(digest(a)).isNotEqualTo(digest(b));
    }

    @Test
    void exactToolResultAdmissionFactsRemainDistinct() throws Exception {
        var id = ToolCallId.of("call");
        var prefix = List.of(AgentMessage.system(MessageId.of("s"), "instructions"),
                AgentMessage.user(MessageId.of("u"), "hello"),
                AgentMessage.assistant(MessageId.of("a"), "", List.of(new ToolCall(id, "lookup", "{}"))));
        var a = new ArrayList<>(prefix);
        var b = new ArrayList<>(prefix);
        a.add(AgentMessage.tool(MessageId.of("t"), id, "result",
                new ToolResultFact("lookup", ToolResult.Outcome.SUCCEEDED, ToolResult.ResultAdmission.REJECTED,
                        ToolResult.Disposition.STOP, "", "schema"), Map.of()));
        b.add(AgentMessage.tool(MessageId.of("t"), id, "result",
                new ToolResultFact("lookup", ToolResult.Outcome.SUCCEEDED, ToolResult.ResultAdmission.REJECTED,
                        ToolResult.Disposition.STOP, "", "budget"), Map.of()));
        AgentTranscript.effectiveModelContext(a);
        AgentTranscript.effectiveModelContext(b);
        assertThat(digest(new ModelRequest(a, List.of(), Map.of())))
            .isNotEqualTo(digest(new ModelRequest(b, List.of(), Map.of())));
    }

    private static String digest(ModelRequest request) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        CanonicalProviderRequestEvidence.update(digest, request);
        return HexFormat.of().formatHex(digest.digest());
    }
}
