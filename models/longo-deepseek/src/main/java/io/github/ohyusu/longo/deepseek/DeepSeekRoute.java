package io.github.ohyusu.longo.deepseek;

import java.net.URI;

/** Owns admission and normalization of the actual DeepSeek HTTP route. */
final class DeepSeekRoute {
    private DeepSeekRoute() {}

    static URI endpoint(URI baseUrl) {
        String scheme = baseUrl.getScheme();
        String host = baseUrl.getHost();
        boolean secureTransport =
                "https".equalsIgnoreCase(scheme) || ("http".equalsIgnoreCase(scheme) && loopback(host));
        if (!baseUrl.isAbsolute() || baseUrl.isOpaque() || host == null || !secureTransport
                || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null || baseUrl.getUserInfo() != null) {
            throw new IllegalArgumentException(
                    "DeepSeek base URL requires HTTPS; HTTP is allowed only for literal loopback tests");
        }
        String value = baseUrl.toString();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (!value.endsWith("/chat/completions")) {
            value += "/chat/completions";
        }
        return URI.create(value);
    }

    private static boolean loopback(String host) {
        return host != null
                && (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("[::1]")
                || host.equals("::1") || host.equals("[0:0:0:0:0:0:0:1]") || host.equals("0:0:0:0:0:0:0:1"));
    }
}
