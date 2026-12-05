package io.github.ohyusu.longo.websearch;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;

final class WebUris {
    private WebUris() {
    }

    static URI requireHttpUri(URI value, String name) {
        URI uri = Objects.requireNonNull(value, name).normalize();
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || !uri.isAbsolute() || uri.getHost() == null || uri.getHost().isBlank() || uri.getUserInfo() != null) {
            throw new IllegalArgumentException(name + " must be an absolute HTTP(S) URI without user information");
        }
        return uri;
    }

    static boolean isAllowedDomain(URI uri, String domain) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.equals(domain) || host.endsWith("." + domain);
    }
}
