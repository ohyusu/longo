package io.github.ohyusu.longo.api;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.content.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class ModelRequestProjectionTest {

    @Test
    void measuredProjectionPreservesFramingAndTheCallersDigest() throws Exception {
        String text = "x".repeat(2050) + (char) 0xd800;
        var message = AgentMessage.user(MessageId.of("u"), List.of(MessageContent.text(text),
                new MessageContent.Resource(ResourceDescriptor.embedded("image/png", new byte[] {0, 1, 2}))));
        var request = new ModelRequest(List.of(message), List.of(), Map.of("nested", List.of(true, 1.25)));
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update((byte) 7);

        assertThat(ModelRequestProjection.encodedSize(request)).isEqualTo(4287);
        assertThat(ModelRequestProjection.updateAndCount(digest, request)).isEqualTo(4287);

        digest.update((byte) 9);
        assertThat(HexFormat.of().formatHex(digest.digest()))
            .isEqualTo("b0a63084b811cd0b903296374a9495dfdf3bcc91eb6ce188f804c1c4593eb200");
    }

    @Test
    void sizeOnlyProjectionCountsEveryRepeatedEmbeddedOccurrence() throws Exception {
        var resource = ResourceDescriptor.embedded("application/octet-stream", new byte[64 * 1024]);
        var empty = ResourceDescriptor.embedded("application/octet-stream", new byte[0]);
        var message = AgentMessage.user(MessageId.of("u"), List.of(MessageContent.resource(resource)));
        var emptyMessage = AgentMessage.user(MessageId.of("u"), List.of(MessageContent.resource(empty)));
        var request = new ModelRequest(Collections.nCopies(4, message), List.of(), Map.of());
        var emptyRequest = new ModelRequest(Collections.nCopies(4, emptyMessage), List.of(), Map.of());
        long measured = ModelRequestProjection.encodedSize(request);
        assertThat(measured - ModelRequestProjection.encodedSize(emptyRequest)).isEqualTo(4L * resource.byteLength());
        var digest = MessageDigest.getInstance("SHA-256");
        assertThat(ModelRequestProjection.updateAndCount(digest, request)).isEqualTo(measured);
        assertThat(HexFormat.of().formatHex(digest.digest())).isNotEqualTo(digest(emptyRequest));
    }

    @Test
    void identicalPayloadRetainsEveryAuthoritativeToolResultFactInIdentity() throws Exception {
        var payload = ToolResultPayload.structured("same", "{ \"same\" : true }");
        List<ToolResultFact> facts = List.of(
                new ToolResultFact("tool", ToolResult.Outcome.SUCCEEDED,
                        ToolResult.ResultAdmission.NOT_APPLICABLE, ToolResult.Disposition.CONTINUE, "", ""),
                new ToolResultFact("other", ToolResult.Outcome.SUCCEEDED,
                        ToolResult.ResultAdmission.NOT_APPLICABLE, ToolResult.Disposition.CONTINUE, "", ""),
                new ToolResultFact("tool", ToolResult.Outcome.KNOWN_FAILURE,
                        ToolResult.ResultAdmission.NOT_APPLICABLE, ToolResult.Disposition.CONTINUE, "ERR", ""),
                new ToolResultFact("tool", ToolResult.Outcome.KNOWN_FAILURE,
                        ToolResult.ResultAdmission.NOT_APPLICABLE, ToolResult.Disposition.CONTINUE, "OTHER_ERR", ""),
                new ToolResultFact("tool", ToolResult.Outcome.KNOWN_FAILURE,
                        ToolResult.ResultAdmission.NOT_APPLICABLE, ToolResult.Disposition.STOP, "ERR", ""),
                new ToolResultFact("tool", ToolResult.Outcome.SUCCEEDED,
                        ToolResult.ResultAdmission.ACCEPTED, ToolResult.Disposition.CONTINUE, "", ""),
                new ToolResultFact("tool", ToolResult.Outcome.SUCCEEDED,
                        ToolResult.ResultAdmission.REJECTED, ToolResult.Disposition.STOP, "", "SCHEMA"),
                new ToolResultFact("tool", ToolResult.Outcome.SUCCEEDED,
                        ToolResult.ResultAdmission.REJECTED, ToolResult.Disposition.STOP, "", "OTHER_SCHEMA"),
                new ToolResultFact("tool", ToolResult.Outcome.UNKNOWN,
                        ToolResult.ResultAdmission.NOT_APPLICABLE, ToolResult.Disposition.STOP, "UNKNOWN", ""));
        assertDistinct(facts.stream().map(fact -> new ModelRequest(List.of(
                AgentMessage.tool(MessageId.of("t"), ToolCallId.of("c"), payload, fact, Map.of())),
                List.of(), Map.of())).toList());
    }

    @Test
    void nestedOptionsKeepTypesBoundariesOrderAndExactDecimalPrecision() throws Exception {
        var left = new LinkedHashMap<String, Object>();
        left.put("nested", Map.of("a", List.of(1, new BigDecimal("2.000")), "b", true));
        left.put("integer", new BigInteger("9007199254740993"));
        var right = new LinkedHashMap<String, Object>();
        right.put("integer", new BigDecimal("9007199254740993.00"));
        right.put("nested", Map.of("b", true, "a", List.of(new BigDecimal("1.0"), 2L)));
        assertThat(digest(request(left))).isEqualTo(digest(request(right)));
        var variants = List.of(Map.<String, Object>of("value", List.of("a", "b")),
                Map.<String, Object>of("value", List.of("b", "a")), Map.<String, Object>of("value", Map.of("a", "b")),
                Map.<String, Object>of("value", "ab"), Map.<String, Object>of("value", 1),
                Map.<String, Object>of("value", "1"), Map.<String, Object>of("value", true),
                Map.<String, Object>of("value", new BigInteger("9007199254740992")),
                Map.<String, Object>of("value", new BigInteger("9007199254740993")),
                Map.<String, Object>of("value", new BigDecimal("1E+1000000")),
                Map.<String, Object>of("value", new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE)),
                Map.<String, Object>of("value", new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE)));
        assertDistinct(variants.stream().map(ModelRequestProjectionTest::request).toList());
    }

    @Test
    void rawInputsKeepKindWhitespaceAndEveryUtf16CodeUnit() throws Exception {
        List<ToolCall> calls = List.of(ToolCall.json(ToolCallId.of("c"), "tool", "{}", Map.of()),
                ToolCall.json(ToolCallId.of("c"), "tool", "{ }", Map.of()),
                ToolCall.freeForm(ToolCallId.of("c"), "tool", "{}", Map.of()),
                ToolCall.freeForm(ToolCallId.of("c"), "tool", String.valueOf((char) 0xD800), Map.of()),
                ToolCall.freeForm(ToolCallId.of("c"), "tool", String.valueOf((char) 0xD801), Map.of()),
                ToolCall.freeForm(ToolCallId.of("c"), "tool", "?", Map.of()),
                ToolCall.json(ToolCallId.of("c"), "tool", "{}", Map.of("provider", "x")),
                ToolCall.json(ToolCallId.of("different"), "tool", "{}", Map.of()),
                ToolCall.json(ToolCallId.of("c"), "other", "{}", Map.of()));
        assertDistinct(calls
            .stream()
            .map(call -> new ModelRequest(List.of(AgentMessage.assistant(MessageId.of("a"), "", List.of(call))),
                    List.of(), Map.of()))
            .toList());
    }

    @Test
    void resourcesRetainKindBytesMediaTypeNameLocatorExpiryAndProviderAuthority() throws Exception {
        List<ResourceDescriptor> resources = List.of(ResourceDescriptor.embedded("image/png", new byte[] {1}),
                ResourceDescriptor.embedded("image/png", new byte[] {2}),
                ResourceDescriptor.embedded("image/jpeg", new byte[] {1}),
                ResourceDescriptor.embedded("image/png", new byte[] {1}, Optional.of("name")),
                new ResourceDescriptor.Reference(URI.create("https://example.test/a"), "image/png", Optional.empty(),
                        Optional.empty()),
                new ResourceDescriptor.Reference(URI.create("https://example.test/b"), "image/png", Optional.empty(),
                        Optional.empty()),
                new ResourceDescriptor.Reference(URI.create("https://example.test/a"), "image/png",
                        Optional.of(Instant.EPOCH), Optional.empty()),
                new ResourceDescriptor.ProviderOwned("provider", "a", "image/png", Optional.empty()),
                new ResourceDescriptor.ProviderOwned("provider2", "a", "image/png", Optional.empty()),
                new ResourceDescriptor.ProviderOwned("provider", "b", "image/png", Optional.empty()));
        assertDistinct(resources
            .stream()
            .map(resource -> new ModelRequest(List.of(AgentMessage.user(MessageId.of("u"),
                            List.of(new MessageContent.Resource(resource)))), List.of(), Map.of()))
            .toList());
    }

    @Test
    void orderedContentAndOptionalContinuationRemainDistinct() throws Exception {
        var a = AgentMessage.assistant(MessageId.of("a"), "visible", List.of());
        var b = AgentMessage.assistantWithContinuation(MessageId.of("a"), "visible", List.of(),
                new ProviderContinuation("provider", Optional.empty(), "protocol", ""));
        var c = AgentMessage.assistantWithContinuation(MessageId.of("a"), "visible", List.of(),
                new ProviderContinuation("provider", Optional.of("model"), "protocol", ""));
        var d = AgentMessage.assistant(MessageId.of("a"),
                List.of(MessageContent.text("vis"), MessageContent.text("ible")), List.of());
        var e = AgentMessage.assistant(MessageId.of("a"),
                List.of(MessageContent.text("ible"), MessageContent.text("vis")), List.of());
        assertDistinct(List
            .of(a, b, c, d, e)
            .stream()
            .map(message -> new ModelRequest(List.of(message), List.of(), Map.of()))
            .toList());
    }

    @Test
    void privateContinuationRouteParticipatesInExactRequestIdentity() throws Exception {
        var legacy = new ProviderContinuation("provider", Optional.of("model"), "protocol", "private");
        var routes = List.of(legacy,
                new ProviderContinuation("provider", Optional.of("model"), "protocol", "private", Optional.of("a".repeat(64))),
                new ProviderContinuation("provider", Optional.of("model"), "protocol", "private", Optional.of("b".repeat(64))));
        assertDistinct(routes.stream().map(value -> new ModelRequest(List.of(
                AgentMessage.assistantWithContinuation(MessageId.of("a"), "visible", List.of(), value)),
                List.of(), Map.of())).toList());
    }

    @Test
    void toolContractsAndFinalSchemasParticipateWithPresenceAndOrder() throws Exception {
        var json = new ModelTool("tool", "description", "{}");
        var text = new ModelTool("tool", "description", ToolInputContract.freeForm(), JsonSchemaDialect.DRAFT_2020_12,
                Optional.empty());
        var grammar = new ModelTool("tool", "description",
                ToolInputContract.grammar(ToolInputContract.GrammarSyntax.REGEX, ".*"), JsonSchemaDialect.DRAFT_2020_12,
                Optional.empty());
        var out =
                new ModelTool("tool", "description", json.inputContract(), json.outputSchemaDialect(), Optional.of("{}"));
        var other = new ModelTool("other", "description", "{}");
        var messages = request(Map.of()).messages();
        var variants = new ArrayList<ModelRequest>();
        for (var tools :
                List.of(List.<ModelTool>of(), List.of(json), List.of(text), List.of(grammar), List.of(out),
                        List.of(json, other), List.of(other, json))) {
            variants.add(new ModelRequest(messages, tools, Map.of()));
        }
        variants.add(new ModelRequest(messages, List.of(), Map.of(), Optional.of(JsonOutputSchema.of("result", "{}"))));
        variants.add(
                new ModelRequest(messages, List.of(), Map.of(),
                        Optional.of(new JsonOutputSchema("result", "description", "{}"))));
        assertDistinct(variants);
    }

    @Test
    void toolPayloadRetainsOrderedResourcesAndStructuredJson() throws Exception {
        var resource = new ToolResultPayload.Resource(ResourceDescriptor.embedded("image/png", new byte[] {1}));
        var text = new ToolResultPayload.Text("result");
        List<ToolResultPayload> values = List.of(ToolResultPayload.text("result"),
                ToolResultPayload.structured("result", "{}"), ToolResultPayload.structured("result", "{ }"),
                ToolResultPayload.of(List.of(text, resource), Optional.empty()),
                ToolResultPayload.of(List.of(resource, text), Optional.empty()));
        assertDistinct(values
            .stream()
            .map(payload -> new ModelRequest(List.of(AgentMessage.tool(MessageId.of("t"), ToolCallId.of("c"), payload,
                            ToolResultFact.from("tool", ToolResult.success("result")), Map.of())), List.of(), Map.of()))
            .toList());
    }

    private static ModelRequest request(Map<String, Object> options) {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("u"), "hello")), List.of(), options);
    }

    private static void assertDistinct(List<ModelRequest> requests) throws Exception {
        var values = new ArrayList<String>();
        for (var request : requests) {
            values.add(digest(request));
        }
        assertThat(values).doesNotHaveDuplicates();
    }

    private static String digest(ModelRequest request) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        ModelRequestProjection.update(digest, request);
        return HexFormat.of().formatHex(digest.digest());
    }
}
