package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.CredentialRef;
import java.net.URI;
import java.util.Objects;

/**
 * Non-secret exact endpoint configuration; the launcher separately enforces production HTTPS.
 */
public record ManagedModelSpec(String endpointUri, String modelId, String endpointAuthorityId, String accountId,
        CredentialRef credential) {
    public ManagedModelSpec {
        Objects.requireNonNull(endpointUri);
        URI uri = URI.create(endpointUri);
        if (endpointUri.length() > 2048 || !uri.isAbsolute() || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || !endpointUri.equals(uri.toASCIIString())
                || !uri.normalize().equals(uri)
                || !(uri.getScheme().equals("https") || uri.getScheme().equals("http") && loopback(uri.getHost()))) {
            throw new IllegalArgumentException("Invalid model endpoint");
        }
        Objects.requireNonNull(modelId);
        if (modelId.isBlank() || modelId.length() > 256 || modelId.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid model identity");
        }
        endpointAuthorityId = WireScalars.opaqueRef(endpointAuthorityId, "endpointAuthorityId");
        accountId = WireScalars.opaqueRef(accountId, "modelAccountId");
        credential = Objects.requireNonNull(credential);
    }

    public boolean usesHttps() {
        return URI.create(endpointUri).getScheme().equals("https");
    }

    private static boolean loopback(String host) {
        return host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]") || host.equals("::1");
    }

    @Override
    public String toString() {
        return "ManagedModelSpec[redacted]";
    }
}
