package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Internal storage/lock alias only. Public APIs always retain the complete original SessionRef. */
final class ProductSessionIdentity {
    private ProductSessionIdentity() {}
    static SessionId alias(SessionRef ref) {
        Objects.requireNonNull(ref, "ref");
        return SessionId.of("product-s1-" + framed("cfa.product-session-alias/1", ref.scope(), ref.sessionId()));
    }
    static String storageKey(SessionRef ref) { return SessionStorageKey.of(alias(ref)); }
    static String framed(String domain, String... fields) {
        try {
            var buffer = new ByteArrayOutputStream(); var out = new DataOutputStream(buffer);
            out.write(domain.getBytes(StandardCharsets.US_ASCII)); out.writeByte(0);
            for (String field : fields) { byte[] bytes = field.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes); }
            out.flush(); return WorkspaceResourceDocuments.digest(buffer.toByteArray());
        } catch (IOException impossible) { throw new IllegalStateException(impossible); }
    }
}
