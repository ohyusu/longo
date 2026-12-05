package io.github.ohyusu.longo.harness.step;
import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.HexFormat;
/** One exact message identity projection shared by Session owner and materializer. @hidden */
public final class SourceMessageDigests {
    private SourceMessageDigests() {}
    /**
     * Computes the shared message identity using the canonical model-request projection
     * and the cfa.source-message/1 domain separator.
     *
     * @param message exact original message to identify
     * @return the sha256-prefixed digest of that domain-separated projection
     */
    public static String messageDigest(AgentMessage message) {
        try {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            digest.update("cfa.source-message/1\0".getBytes(StandardCharsets.UTF_8));
            ModelRequestProjection.update(digest,new ModelRequest(List.of(message),List.of(),Map.of(),Optional.empty()));
            return "sha256:"+HexFormat.of().formatHex(digest.digest());
        } catch(NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
}
