package io.github.ohyusu.longo.websearch.deepseek;

import io.github.ohyusu.longo.websearch.WebSearchException;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchFailureKind;
import io.github.ohyusu.longo.websearch.WebSearchResponse;
import io.github.ohyusu.longo.websearch.WebSearchSource;
import io.github.ohyusu.longo.websearch.WebSearchUsage;
import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

final class DeepSeekSearchResponseMapper {
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private DeepSeekSearchResponseMapper() {
    }

    static WebSearchResponse map(byte[] body, int maxResults, Instant observedAt, Optional<String> requestId) {
        try {
            JsonNode root = JSON.readTree(body);
            if (root == null || !root.isObject()) {
                throw invalid("DeepSeek response must be a JSON object", null, requestId);
            }
            JsonNode content = root.get("content");
            if (content == null || !content.isArray()) {
                throw invalid("DeepSeek response omitted content blocks", null, requestId);
            }
            Map<URI, String> snippets = citationSnippets(content);
            Map<URI, WebSearchSource> sources = new LinkedHashMap<>();
            int searchUses = 0;
            for (JsonNode block : content) {
                if (!"web_search_tool_result".equals(text(block.get("type")).orElse(null))) {
                    continue;
                }
                searchUses++;
                JsonNode results = block.get("content");
                if (results != null && results.isObject()
                        && "web_search_tool_result_error".equals(text(results.get("type")).orElse(null))) {
                    String code = text(results.get("error_code")).orElse("");
                    if (!code.matches("[a-z_]{1,80}")) {
                        throw invalid("DeepSeek web-search error omitted a valid error code", null, requestId);
                    }
                    throw new WebSearchException(WebSearchFailureKind.KNOWN_FAILURE, "web.deepseek-" + code,
                            "DeepSeek web search failed: " + code, null, requestId);
                }
                if (results == null || !results.isArray()) {
                    throw invalid("DeepSeek web-search result must contain an array or a typed error", null, requestId);
                }
                for (JsonNode result : results) {
                    if (!"web_search_result".equals(text(result.get("type")).orElse(null))) {
                        throw invalid("DeepSeek web search returned an unknown result type", null, requestId);
                    }
                    URI uri = sourceUri(result, requestId);
                    if (sources.containsKey(uri)) {
                        continue;
                    }
                    Optional<String> title = text(result.get("title"));
                    Optional<String> snippet = Optional.ofNullable(snippets.get(uri));
                    Optional<Instant> publishedAt = instant(result.get("page_age"));
                    sources.put(uri, new WebSearchSource(uri, title, snippet, publishedAt, Optional.empty()));
                }
            }
            if (searchUses == 0) {
                throw invalid("DeepSeek returned no web_search_tool_result block", null, requestId);
            }
            List<WebSearchSource> bounded = new ArrayList<>(Math.min(maxResults, sources.size()));
            for (WebSearchSource source : sources.values()) {
                if (bounded.size() == maxResults) {
                    break;
                }
                bounded.add(source);
            }
            Optional<WebSearchUsage> usage = usage(root.get("usage"));
            return new WebSearchResponse(bounded, observedAt, WebSearchExecutionMode.LIVE, requestId, usage);
        } catch (WebSearchException exact) {
            throw exact;
        } catch (JacksonException | IllegalArgumentException invalid) {
            throw invalid("DeepSeek returned an invalid web-search response", invalid, requestId);
        }
    }

    static Optional<String> responseId(byte[] body) {
        try {
            JsonNode root = JSON.readTree(body);
            return root == null ? Optional.empty() : text(root.get("id")).filter(value -> value.length() <= 512);
        } catch (JacksonException invalid) {
            return Optional.empty();
        }
    }

    private static Map<URI, String> citationSnippets(JsonNode content) {
        Map<URI, String> snippets = new LinkedHashMap<>();
        for (JsonNode block : content) {
            if (!"text".equals(text(block.get("type")).orElse(null))) {
                continue;
            }
            JsonNode citations = block.get("citations");
            if (citations == null || !citations.isArray()) {
                continue;
            }
            for (JsonNode citation : citations) {
                Optional<String> url = text(citation.get("url"));
                Optional<String> excerpt = text(citation.get("cited_text"));
                if (url.isEmpty() || excerpt.isEmpty()) {
                    continue;
                }
                try {
                    snippets.putIfAbsent(URI.create(url.orElseThrow()).normalize(), excerpt.orElseThrow());
                } catch (IllegalArgumentException ignored) {
                    // A malformed citation cannot supply a snippet; the structured result URL remains authoritative.
                }
            }
        }
        return snippets;
    }

    private static URI sourceUri(JsonNode result, Optional<String> requestId) {
        Optional<String> url = text(result.get("url"));
        if (url.isEmpty()) {
            throw invalid("DeepSeek web_search_result omitted its URL", null, requestId);
        }
        try {
            return URI.create(url.orElseThrow()).normalize();
        } catch (IllegalArgumentException invalid) {
            throw invalid("DeepSeek web_search_result returned an invalid URL", invalid, requestId);
        }
    }

    private static Optional<WebSearchUsage> usage(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Optional.empty();
        }
        OptionalLong input = nonNegativeLong(node.get("input_tokens"));
        OptionalLong output = nonNegativeLong(node.get("output_tokens"));
        OptionalLong cacheRead = nonNegativeLong(node.get("cache_read_input_tokens"));
        return Optional.of(new WebSearchUsage(OptionalLong.empty(), input, output, cacheRead));
    }

    private static OptionalLong nonNegativeLong(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 0) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(node.longValue());
    }

    private static Optional<String> text(JsonNode node) {
        if (node == null || !node.isString() || node.stringValue().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(node.stringValue().trim());
    }

    private static Optional<Instant> instant(JsonNode node) {
        Optional<String> value = text(node);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.parse(value.orElseThrow()));
        } catch (DateTimeParseException unsupportedPrecision) {
            return Optional.empty();
        }
    }

    private static WebSearchException invalid(String message, Throwable cause, Optional<String> requestId) {
        return new WebSearchException(WebSearchFailureKind.UNKNOWN, "web.deepseek-response-invalid", message, cause,
                requestId);
    }
}
