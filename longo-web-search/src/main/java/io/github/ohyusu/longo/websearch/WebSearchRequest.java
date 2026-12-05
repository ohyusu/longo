package io.github.ohyusu.longo.websearch;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.net.IDN;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Provider-neutral web discovery request with exact, non-advisory constraints.
 *
 * @param query exact normalized search query
 * @param maxResults maximum number of distinct sources to return
 * @param allowedDomains normalized DNS domains; subdomains are also allowed
 * @param publishedAfter optional inclusive publication lower bound
 */
public record WebSearchRequest(String query, int maxResults, List<String> allowedDomains,
        Optional<Instant> publishedAfter) {
    private static final int MAX_DOMAINS = 32;

    /**
     * Validates and normalizes a bounded search request.
     *
     * @param query exact normalized search query
     * @param maxResults maximum number of distinct sources to return
     * @param allowedDomains normalized DNS domains; subdomains are also allowed
     * @param publishedAfter optional inclusive publication lower bound
     */
    public WebSearchRequest {
        query = ApiValues.requireText(query, "query", 4_096);
        if (maxResults < 1 || maxResults > 100) {
            throw new IllegalArgumentException("maxResults must be in the interval [1, 100]");
        }
        Objects.requireNonNull(allowedDomains, "allowedDomains");
        if (allowedDomains.size() > MAX_DOMAINS) {
            throw new IllegalArgumentException("allowedDomains must contain at most 32 entries");
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String domain : allowedDomains) {
            String exact = ApiValues.requireText(domain, "allowedDomain", 253);
            if (exact.endsWith(".")) {
                exact = exact.substring(0, exact.length() - 1);
            }
            String ascii;
            try {
                ascii = IDN.toASCII(exact, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("allowedDomain must be a valid DNS name: " + exact, invalid);
            }
            if (ascii.isBlank() || ascii.length() > 253 || ascii.contains("..") || !ascii.contains(".")) {
                throw new IllegalArgumentException("allowedDomain must be a valid DNS name: " + exact);
            }
            if (!normalized.add(ascii)) {
                throw new IllegalArgumentException("allowedDomains contains a duplicate normalized domain: " + ascii);
            }
        }
        allowedDomains = List.copyOf(normalized);
        publishedAfter = Objects.requireNonNull(publishedAfter, "publishedAfter");
    }

    /**
     * Creates an unrestricted-domain request without a publication bound.
     *
     * @param query search query
     * @param maxResults maximum results
     * @return validated request
     */
    public static WebSearchRequest of(String query, int maxResults) {
        return new WebSearchRequest(query, maxResults, List.of(), Optional.empty());
    }
}
