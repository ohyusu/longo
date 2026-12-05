package io.github.ohyusu.longo.websearch.tool;

import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import io.github.ohyusu.longo.websearch.evidence.InMemoryWebEvidenceStore;
import io.github.ohyusu.longo.websearch.evidence.WebEvidence;
import io.github.ohyusu.longo.websearch.evidence.WebEvidenceRef;
import io.github.ohyusu.longo.websearch.evidence.WebEvidenceStore;
import io.github.ohyusu.longo.websearch.WebSearchBackend;
import io.github.ohyusu.longo.websearch.WebSearchCapabilities;
import io.github.ohyusu.longo.websearch.WebSearchContext;
import io.github.ohyusu.longo.websearch.WebSearchException;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchFailureKind;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchResponse;
import io.github.ohyusu.longo.websearch.WebSearchSource;
import io.github.ohyusu.longo.websearch.WebSearchUsage;
import io.github.ohyusu.longo.websearch.WebSourceContentMode;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

class WebSearchToolProviderTest {
    private static final Instant NOW = Instant.parse("2026-08-30T08:00:00Z");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final RunId RUN = RunId.of("run-web-1");

    @Test
    void literalFindRetainsWhitespaceAndUtf8Positions() throws Exception {
        String content = "foobar | foo | end\t世界\n";
        WebSearchBackend backend = backend(new WebSearchCapabilities(10, false, false, WebSourceContentMode.COMPLETE), request -> CompletableFuture.completedFuture(
                new WebSearchResponse(List.of(
                                new WebSearchSource(URI.create("https://example.com/literal"), Optional.empty(),
                                        Optional.empty(), Optional.empty(), Optional.of(content))), NOW,
                        Optional.empty())));
        List<Tool> available = tools(WebSearchToolProvider.builder(backend).build());
        ToolResult search = execute(tool(available, WebSearchToolProvider.SEARCH_TOOL_NAME), RUN, "search-literal",
                "{\"query\":\"literal\"}");
        String ref =
                JSON
            .readTree(search.structuredJson().orElseThrow())
            .get("sources")
            .get(0)
            .get("sourceRef")
            .stringValue();
        for (String pattern : List.of(" foo ", "\t世界\n", " ", " missing ")) {
            ToolResult found = execute(tool(available, WebSearchToolProvider.FIND_TOOL_NAME), RUN, "find-literal",
                    JSON.writeValueAsString(Map.of("sourceRef", ref, "pattern", pattern)));
            int index = content.indexOf(pattern);
            if (index < 0) {
                assertThat(found.errorCode()).isEqualTo("web.find-invalid");
                continue;
            }
            JsonNode result = JSON.readTree(found.structuredJson().orElseThrow());
            int expected = content.substring(0, index).getBytes(StandardCharsets.UTF_8).length;
            assertThat(result.get("matchOffsetBytes").intValue()).isEqualTo(expected);
            byte[] patternBytes = pattern.getBytes(StandardCharsets.UTF_8);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(patternBytes.length).array());
            assertThat(result.get("patternSha256").stringValue())
                .isEqualTo(HexFormat.of().formatHex(digest.digest(patternBytes)));
        }
        assertThat(execute(tool(available, WebSearchToolProvider.FIND_TOOL_NAME), RUN, "find-empty",
                JSON.writeValueAsString(Map.of("sourceRef", ref, "pattern", "")))
            .errorCode())
            .isEqualTo("web.find-invalid");
    }

    @Test
    void searchesOpensAndFindsRunScopedCanonicalEvidence() throws Exception {
        AtomicReference<WebSearchRequest> observed = new AtomicReference<>();
        WebSearchBackend backend =
                backend(new WebSearchCapabilities(10, true, true, WebSourceContentMode.COMPLETE), request -> {
            observed.set(request);
            WebSearchSource source = new WebSearchSource(URI.create("https://docs.example.com/agent"),
                    Optional.of("Agent source"), Optional.of("Current agent evidence"),
                    Optional.of(NOW.minusSeconds(60)), Optional.of("alpha 世界 needle omega"));
            WebSearchUsage usage =
                    new WebSearchUsage(OptionalLong.of(1), OptionalLong.of(20), OptionalLong.of(5), OptionalLong.of(3));
            return CompletableFuture.completedFuture(
                    new WebSearchResponse(List.of(source), NOW, WebSearchExecutionMode.LIVE,
                            Optional.of("provider-request-1"), Optional.of(usage)));
        });
        WebSearchToolProvider provider = WebSearchToolProvider.builder(backend).build();
        List<Tool> tools = tools(provider);

        assertThat(tools)
            .extracting(candidate -> candidate.spec().name())
            .containsExactly(WebSearchToolProvider.SEARCH_TOOL_NAME, WebSearchToolProvider.OPEN_TOOL_NAME,
                    WebSearchToolProvider.FIND_TOOL_NAME);

        ToolResult search = execute(tool(tools, WebSearchToolProvider.SEARCH_TOOL_NAME), RUN, "call-search",
                """
                {"query":"latest agent evidence","maxResults":5,
                 "allowedDomains":["Docs.Example.com"],"publishedAfter":"2026-08-29T00:00:00Z"}
                """);
        JsonNode searchJson = JSON.readTree(search.structuredJson().orElseThrow());
        String sourceRef = searchJson.get("sources").get(0).get("sourceRef").stringValue();

        assertThat(search.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(observed.get().allowedDomains()).containsExactly("docs.example.com");
        assertThat(searchJson.get("untrusted").booleanValue()).isTrue();
        assertThat(searchJson.get("executionMode").stringValue()).isEqualTo("LIVE");
        assertThat(searchJson.get("usage").get("providerSearchRequests").longValue()).isEqualTo(1);
        assertThat(searchJson.get("sources").get(0).get("contentAvailable").booleanValue()).isTrue();

        ToolResult open = execute(tool(tools, WebSearchToolProvider.OPEN_TOOL_NAME), RUN, "call-open",
                "{\"sourceRef\":\"" + sourceRef + "\",\"maxBytes\":64}");
        JsonNode openJson = JSON.readTree(open.structuredJson().orElseThrow());
        assertThat(openJson.get("content").stringValue()).isEqualTo("alpha 世界 needle omega");
        assertThat(openJson.get("contentSha256").stringValue()).hasSize(64);

        ToolResult find = execute(tool(tools, WebSearchToolProvider.FIND_TOOL_NAME), RUN, "call-find",
                "{\"sourceRef\":\"" + sourceRef + "\",\"pattern\":\"needle\"}");
        JsonNode findJson = JSON.readTree(find.structuredJson().orElseThrow());
        assertThat(findJson.get("content").stringValue()).startsWith("needle omega");
        assertThat(findJson.get("matchOffsetBytes").intValue()).isPositive();

        ToolResult crossRun = execute(tool(tools, WebSearchToolProvider.OPEN_TOOL_NAME), RunId.of("run-web-2"),
                "call-cross-run", "{\"sourceRef\":\"" + sourceRef + "\"}");
        assertThat(crossRun.errorCode()).isEqualTo("web.open-not-found");

        String openSchema = ((ToolInputContract.JsonSchema) tool(tools, WebSearchToolProvider.OPEN_TOOL_NAME)
            .spec()
            .inputContract())
            .schema();
        assertThat(openSchema).doesNotContain("\"url\"");
    }

    @Test
    void rejectsBackendResultsThatViolateExactDomainAuthority() {
        WebSearchBackend backend =
                backend(new WebSearchCapabilities(10, true, false, WebSourceContentMode.NONE), request -> {
            WebSearchSource source = WebSearchSource.summary(URI.create("https://evil.example.net/result"), "Wrong",
                    "outside the admitted domain", Optional.empty());
            return CompletableFuture.completedFuture(new WebSearchResponse(List.of(source), NOW, Optional.empty()));
        });
        List<Tool> available = tools(WebSearchToolProvider.builder(backend).build());
        Tool search = tool(available, WebSearchToolProvider.SEARCH_TOOL_NAME);

        ToolResult result =
                execute(search, RUN, "call-domain",
                        """
                {"query":"evidence","allowedDomains":["example.com"]}
                """);

        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(result.errorCode()).isEqualTo("web.search-contract");
    }

    @Test
    void exposesReaccessForPartialContentWithoutClaimingEverySourceIsReadable() throws Exception {
        WebSearchBackend backend =
                backend(new WebSearchCapabilities(10, false, false, WebSourceContentMode.PARTIAL), request -> {
            WebSearchSource retained = new WebSearchSource(URI.create("https://example.com/retained"),
                    Optional.of("Retained"), Optional.of("has exact text"), Optional.empty(),
                    Optional.of("retained evidence"));
            WebSearchSource summary = WebSearchSource.summary(URI.create("https://example.com/summary"), "Summary",
                    "has no exact text", Optional.empty());
            return CompletableFuture.completedFuture(
                    new WebSearchResponse(List.of(retained, summary), NOW, Optional.empty()));
        });
        List<Tool> available = tools(WebSearchToolProvider.builder(backend).build());

        assertThat(available)
            .extracting(candidate -> candidate.spec().name())
            .containsExactly(WebSearchToolProvider.SEARCH_TOOL_NAME, WebSearchToolProvider.OPEN_TOOL_NAME,
                    WebSearchToolProvider.FIND_TOOL_NAME);

        ToolResult search = execute(tool(available, WebSearchToolProvider.SEARCH_TOOL_NAME), RUN, "call-partial",
                "{\"query\":\"partial evidence\"}");
        JsonNode sources = JSON.readTree(search.structuredJson().orElseThrow()).get("sources");
        assertThat(sources.get(0).get("contentAvailable").booleanValue()).isTrue();
        assertThat(sources.get(1).get("contentAvailable").booleanValue()).isFalse();

        Tool open = tool(available, WebSearchToolProvider.OPEN_TOOL_NAME);
        ToolResult readable = execute(open, RUN, "call-partial-open",
                "{\"sourceRef\":\"" + sources.get(0).get("sourceRef").stringValue() + "\"}");
        ToolResult unavailable = execute(open, RUN, "call-partial-unavailable",
                "{\"sourceRef\":\"" + sources.get(1).get("sourceRef").stringValue() + "\"}");
        assertThat(readable.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(unavailable.errorCode()).isEqualTo("web.open-unavailable");
    }

    @Test
    void preservesUnknownProviderChargingAndHidesUnsupportedFiltersFromSchema() {
        WebSearchBackend backend = backend(WebSearchCapabilities.basic(6), request -> CompletableFuture.failedFuture(
                new WebSearchException(WebSearchFailureKind.UNKNOWN, "web.provider-uncertain",
                        "Provider acceptance cannot be proven", null, Optional.of("provider-request-unknown"))));
        List<Tool> available = tools(WebSearchToolProvider.builder(backend).build());
        Tool search = tool(available, WebSearchToolProvider.SEARCH_TOOL_NAME);

        ToolResult result = execute(search, RUN, "call-unknown", "{\"query\":\"evidence\"}");
        String schema = ((ToolInputContract.JsonSchema) search.spec().inputContract()).schema();

        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(result.metadata()).containsEntry("providerRequestId", "provider-request-unknown");
        assertThat(schema).doesNotContain("allowedDomains", "publishedAfter");
        assertThat(available)
            .extracting(candidate -> candidate.spec().name())
            .containsExactly(WebSearchToolProvider.SEARCH_TOOL_NAME);
    }

    @Test
    void rejectsUnrepresentableUtf8PatternWithoutMatchingReplacementText() throws Exception {
        List<Tool> available = toolsWithContent("?");
        String ref = searchSource(available, "search-pattern-encoding").get("sourceRef").stringValue();
        Tool find = tool(available, WebSearchToolProvider.FIND_TOOL_NAME);
        assertThat(execute(find, RUN, "find-exact-question-mark",
                JSON.writeValueAsString(Map.of("sourceRef", ref, "pattern", "?"))).outcome())
            .isEqualTo(ToolResult.Outcome.SUCCEEDED);
        String input = JSON.writeValueAsString(
                Map.of("sourceRef", ref, "pattern", String.valueOf((char) 0xd800)));
        assertThat(new OfflineJsonSchemaValidator()
                .validateToolArguments(find.spec(), ToolInput.json(input)).valid()).isTrue();

        ToolResult result = execute(find, RUN, "find-unrepresentable-pattern", input);

        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(result.errorCode()).isEqualTo("web.find-invalid");
    }

    @Test
    void refusesToReplaceUnrepresentableRetainedContentWhenOpeningEvidence() throws Exception {
        List<Tool> available = toolsWithContent("before" + (char) 0xd800 + "after");
        JsonNode source = searchSource(available, "search-content-encoding");
        assertThat(source.get("contentAvailable").booleanValue()).isTrue();

        ToolResult result = execute(tool(available, WebSearchToolProvider.OPEN_TOOL_NAME),
                RUN, "open-unrepresentable-content",
                JSON.writeValueAsString(Map.of("sourceRef", source.get("sourceRef").stringValue())));

        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(result.errorCode()).isEqualTo("web.open-invalid");
    }

    @Test
    void canonicalEvidenceReferencesPreserveDistinctAdmittedText() throws Exception {
        JsonNode ordinary = searchSource(toolsWithContent("?"), "search-exact-identity");
        JsonNode distinct = searchSource(toolsWithContent(String.valueOf((char) 0xd800)), "search-exact-identity");

        assertThat(distinct.get("observationSha256").stringValue())
            .isNotEqualTo(ordinary.get("observationSha256").stringValue());
        assertThat(distinct.get("sourceRef").stringValue())
            .isNotEqualTo(ordinary.get("sourceRef").stringValue());
    }

    @Test
    void rejectsLookupOutsideRequestedRunOrReference() throws Exception {
        for (RunId otherRun : List.of(RUN, RunId.of("other-run"))) {
            WebEvidence other = unrelatedEvidence(otherRun);
            List<Tool> available = toolsWithStore(misroutingStore(other, "find"));
            String ref = searchSource(available, "lookup-scope").get("sourceRef").stringValue();
            assertEvidenceContractFailure(execute(tool(available, WebSearchToolProvider.OPEN_TOOL_NAME), RUN,
                    "open-wrong-scope", JSON.writeValueAsString(Map.of("sourceRef", ref))));
            assertEvidenceContractFailure(execute(tool(available, WebSearchToolProvider.FIND_TOOL_NAME), RUN,
                    "find-wrong-scope", JSON.writeValueAsString(Map.of("sourceRef", ref, "pattern", "unrelated"))));
        }
    }

    @Test
    void rejectsUnrelatedObservationReturnedByRetain() {
        List<Tool> available = toolsWithStore(misroutingStore(unrelatedEvidence(RUN), "retain"));
        assertEvidenceContractFailure(execute(tool(available, WebSearchToolProvider.SEARCH_TOOL_NAME), RUN,
                "retain-scope", "{\"query\":\"exact evidence\"}"));
    }

    @Test
    void rejectsUnrelatedObservationReturnedByPageRetention() throws Exception {
        List<Tool> available = toolsWithStore(misroutingStore(unrelatedEvidence(RUN), "retainPage"));
        String ref = searchSource(available, "page-scope").get("sourceRef").stringValue();
        assertEvidenceContractFailure(execute(tool(available, WebSearchToolProvider.OPEN_TOOL_NAME), RUN,
                "open-wrong-page", JSON.writeValueAsString(Map.of("sourceRef", ref))));
        assertEvidenceContractFailure(execute(tool(available, WebSearchToolProvider.FIND_TOOL_NAME), RUN,
                "find-wrong-page", JSON.writeValueAsString(Map.of("sourceRef", ref, "pattern", "unrelated"))));
    }

    private static void assertEvidenceContractFailure(ToolResult result) {
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(result.errorCode()).isEqualTo("web.evidence-contract");
        assertThat(result.structuredJson()).isEmpty();
    }

    private static WebEvidence unrelatedEvidence(RunId runId) {
        URI url = URI.create("https://example.com/unrelated");
        WebSearchSource source = new WebSearchSource(url, Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.of("unrelated content"));
        return WebEvidence.observed(runId, ToolCallId.of("unrelated-call"), 0,
                new WebAdapterIdentity("test-search", "revision-1"), WebSearchRequest.of("unrelated", 8),
                source, NOW, WebSearchExecutionMode.LIVE, Optional.empty(), Optional.empty())
            .withPage(new WebPage(url, url, "text/plain", "unrelated content", NOW, false));
    }

    private static List<Tool> toolsWithStore(WebEvidenceStore store) {
        WebSearchBackend backend = backend(new WebSearchCapabilities(10, false, false, WebSourceContentMode.COMPLETE),
                request -> CompletableFuture.completedFuture(new WebSearchResponse(List.of(
                        new WebSearchSource(URI.create("https://example.com/exact"), Optional.empty(),
                                Optional.empty(), Optional.empty(), Optional.of("exact content"))),
                        NOW, Optional.empty())));
        return tools(WebSearchToolProvider.builder(backend).evidenceStore(store).build());
    }

    private static WebEvidenceStore misroutingStore(WebEvidence unrelated, String operation) {
        return new WebEvidenceStore() {
            private final WebEvidenceStore delegate = new InMemoryWebEvidenceStore();

            @Override
            public WebAdapterIdentity identity() {
                return delegate.identity();
            }

            @Override
            public WebEvidence retain(WebEvidence evidence) {
                return "retain".equals(operation) ? unrelated : delegate.retain(evidence);
            }

            @Override
            public Optional<WebEvidence> find(RunId runId, WebEvidenceRef ref) {
                return "find".equals(operation) ? Optional.of(unrelated) : delegate.find(runId, ref);
            }

            @Override
            public WebEvidence retainPage(RunId runId, WebEvidenceRef ref, WebPage page) {
                return "retainPage".equals(operation) ? unrelated : delegate.retainPage(runId, ref, page);
            }
        };
    }

    private static List<Tool> toolsWithContent(String content) {
        return tools(WebSearchToolProvider.builder(backend(
                new WebSearchCapabilities(10, false, false, WebSourceContentMode.COMPLETE),
                request -> CompletableFuture.completedFuture(new WebSearchResponse(
                        List.of(new WebSearchSource(URI.create("https://example.com/exact"), Optional.empty(),
                                Optional.empty(), Optional.empty(), Optional.of(content))),
                        NOW, Optional.empty())))).build());
    }

    private static JsonNode searchSource(List<Tool> available, String callId) throws Exception {
        ToolResult result = execute(tool(available, WebSearchToolProvider.SEARCH_TOOL_NAME), RUN, callId,
                "{\"query\":\"exact evidence\"}");
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        return JSON.readTree(result.structuredJson().orElseThrow()).get("sources").get(0);
    }

    private static WebSearchBackend backend(WebSearchCapabilities capabilities, SearchAttempt attempt) {
        return new WebSearchBackend() {
            @Override
            public WebAdapterIdentity identity() {
                return new WebAdapterIdentity("test-search", "revision-1");
            }

            @Override
            public WebSearchCapabilities capabilities() {
                return capabilities;
            }

            @Override
            public CompletionStage<WebSearchResponse> search(WebSearchRequest request, WebSearchContext context) {
                return attempt.search(request);
            }
        };
    }

    private static List<Tool> tools(WebSearchToolProvider provider) {
        HarnessStepContext context =
                HarnessStepContext
            .builder(AgentId.of("web-agent"), RUN, TurnId.of("turn-1"), NOW.plusSeconds(60))
            .build();
        return provider.tools(context).toCompletableFuture().join();
    }

    private static Tool tool(List<Tool> tools, String name) {
        return tools
            .stream()
            .filter(candidate -> candidate.spec().name().equals(name))
            .findFirst()
            .orElseThrow();
    }

    private static ToolResult execute(Tool tool, RunId runId, String callId, String input) {
        ToolInvocation invocation = new ToolInvocation(runId, TurnId.of("turn-1"), ToolCallId.of(callId),
                tool.spec().name(), ToolInput.json(input), Map.of());
        ToolExecutionContext execution = new ToolExecutionContext(NOW.plusSeconds(60), () -> false);
        return tool.handler().execute(invocation, execution).toCompletableFuture().join();
    }

    @FunctionalInterface
    private interface SearchAttempt {
        CompletionStage<WebSearchResponse> search(WebSearchRequest request);
    }
}
