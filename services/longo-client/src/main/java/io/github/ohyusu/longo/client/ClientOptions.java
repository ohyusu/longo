package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Trusted endpoint, expected stable identity and explicit local receive bounds. Credentials are freshly supplied for every request.
 */
public final class ClientOptions {
    public enum ActorKind {
        HUMAN,
        SERVICE
    }

    private final URI authority;
    private final Supplier<String> credentials;
    private final String issuerId, subjectId;
    private final ActorKind actorKind;
    private final Duration timeout;
    private final int maxPageBytes, maxContentBytes;

    private ClientOptions(URI authority, Supplier<String> credentials, String issuer, String subject, ActorKind kind,
            Duration timeout, int pageBytes, int contentBytes) {
        this.authority = SessionHttpTransport.checkedAuthority(authority);
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.issuerId = WireScalars.opaqueRef(issuer, "issuerId");
        this.subjectId = WireScalars.opaqueRef(subject, "subjectId");
        this.actorKind = Objects.requireNonNull(kind, "kind");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(5)) > 0 || pageBytes < 1
                || pageBytes > 4_194_304 || contentBytes < 1 || contentBytes > 16_777_216) {
            throw new IllegalArgumentException("Invalid client bounds");
        }
        this.maxPageBytes = pageBytes;
        this.maxContentBytes = contentBytes;
    }

    public static ClientOptions of(URI authority, Supplier<String> credentials, String issuer, String subject,
            ActorKind kind, Duration timeout, int maxPageBytes, int maxContentBytes) {
        return new ClientOptions(authority, credentials, issuer, subject, kind, timeout, maxPageBytes, maxContentBytes);
    }

    public URI authority() {
        return authority;
    }

    public Supplier<String> credentials() {
        return credentials;
    }

    public String issuerId() {
        return issuerId;
    }

    public String subjectId() {
        return subjectId;
    }

    public ActorKind actorKind() {
        return actorKind;
    }

    public Duration timeout() {
        return timeout;
    }

    public int maxPageBytes() {
        return maxPageBytes;
    }

    public int maxContentBytes() {
        return maxContentBytes;
    }

    @Override
    public String toString() {
        return "ClientOptions[redacted]";
    }
}
