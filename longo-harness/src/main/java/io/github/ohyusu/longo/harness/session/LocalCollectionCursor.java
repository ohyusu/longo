package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.ReadCut;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Authenticated descriptions of retained Local prefixes; no per-read token registry or authority. */
final class LocalCollectionCursor {
    static final byte OUTPUTS = 2, EFFECTS = 3;
    private static final String PREFIX = "lt1_";
    private static final int BODY_BYTES = 130, SIGNATURE_BYTES = 32, TOKEN_LENGTH = 220;
    private final byte[] secret;
    private final String scope, view;
    private final SecureRandom random = new SecureRandom();

    LocalCollectionCursor(byte[] secret, String scope, String view) {
        this.secret = secret.clone(); this.scope = scope; this.view = view;
    }

    Value capture(byte family, String run, ReadCut cut, long head, Instant expires, int count, byte[] digest) {
        if (!scope.equals(cut.scope()) || !view.equals(cut.viewRef())) throw new IllegalArgumentException("Local cut identity mismatch");
        byte[] nonce = new byte[16]; random.nextBytes(nonce);
        return new Value(family, run != null, cut.revision(), head, cut.observedAt(), expires, 0, count,
                run == null ? new byte[32] : sha(run.getBytes(StandardCharsets.UTF_8)), digest, nonce);
    }

    String encode(TurnRef target, Value value) {
        requireTarget(target);
        byte[] body = ByteBuffer.allocate(BODY_BYTES).put(value.family()).put((byte) (value.bound() ? 1 : 0))
                .putLong(value.revision()).putLong(value.head()).putLong(value.observedAt().getEpochSecond()).putInt(value.observedAt().getNano())
                .putLong(value.expiresAt().getEpochSecond()).putInt(value.expiresAt().getNano()).putInt(value.offset()).putInt(value.count())
                .put(value.runDigest()).put(value.collectionDigest()).put(value.nonce()).array();
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(
                ByteBuffer.allocate(BODY_BYTES + SIGNATURE_BYTES).put(body).put(sign(body, target)).array());
        if (token.length() != TOKEN_LENGTH) throw new IllegalStateException("Local collection token bound");
        return WireScalars.opaqueRef(token, "cursor");
    }

    Value read(TurnRef target, String token, byte family) {
        requireTarget(target);
        if (token == null || token.length() != TOKEN_LENGTH || !token.startsWith(PREFIX)) throw invalid();
        byte[] packet;
        try { packet = Base64.getUrlDecoder().decode(token.substring(PREFIX.length())); }
        catch (IllegalArgumentException malformed) { throw invalid(); }
        if (packet.length != BODY_BYTES + SIGNATURE_BYTES
                || !token.substring(PREFIX.length()).equals(Base64.getUrlEncoder().withoutPadding().encodeToString(packet))) throw invalid();
        byte[] body = Arrays.copyOf(packet, BODY_BYTES);
        if (!MessageDigest.isEqual(sign(body, target), Arrays.copyOfRange(packet, BODY_BYTES, packet.length))) throw invalid();
        ByteBuffer fields = ByteBuffer.wrap(body);
        byte actualFamily = fields.get(), bound = fields.get();
        if (actualFamily != family || bound < 0 || bound > 1) throw invalid();
        long revision = fields.getLong(), head = fields.getLong();
        Instant observedAt = instant(fields.getLong(), fields.getInt()), expires = instant(fields.getLong(), fields.getInt());
        int offset = fields.getInt(), count = fields.getInt();
        byte[] run = new byte[32], digest = new byte[32], nonce = new byte[16];
        fields.get(run).get(digest).get(nonce);
        try { return new Value(actualFamily, bound == 1, revision, head, observedAt, expires, offset, count, run, digest, nonce); }
        catch (IllegalArgumentException malformed) { throw invalid(); }
    }

    ReadCut cut(Value value) { return ReadCut.of(scope, value.revision(), view, value.observedAt()); }
    boolean originalRun(Value value, String actualRun) {
        return value.bound() ? actualRun != null && MessageDigest.isEqual(value.runDigest(), sha(actualRun.getBytes(StandardCharsets.UTF_8)))
                : MessageDigest.isEqual(value.runDigest(), new byte[32]);
    }
    static boolean recognizes(String token) { return token != null && token.startsWith(PREFIX); }
    static byte[] sha(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (GeneralSecurityException unavailable) { throw new IllegalStateException("SHA-256 unavailable", unavailable); }
    }
    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (GeneralSecurityException unavailable) { throw new IllegalStateException("SHA-256 unavailable", unavailable); }
    }
    private byte[] sign(byte[] body, TurnRef target) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            for (String value : new String[]{"cfa.local.collection/1", scope, view, target.sessionRef().sessionId(), target.turnId()}) {
                mac.update(value.getBytes(StandardCharsets.UTF_8)); mac.update((byte) 0);
            }
            return mac.doFinal(body);
        } catch (GeneralSecurityException unavailable) { throw new IllegalStateException("Local cursor authentication unavailable", unavailable); }
    }
    private void requireTarget(TurnRef target) { if (!scope.equals(target.sessionRef().scope())) throw invalid(); }
    private static Instant instant(long seconds, int nanos) {
        if (nanos < 0 || nanos >= 1_000_000_000 || nanos % 1000 != 0) throw invalid();
        try { return Instant.ofEpochSecond(seconds, nanos); }
        catch (RuntimeException malformed) { throw invalid(); }
    }
    private static RuntimeException invalid() { return LocalSessionAccess.readFailure("INVALID_CURSOR"); }

    record Value(byte family, boolean bound, long revision, long head, Instant observedAt, Instant expiresAt,
            int offset, int count, byte[] runDigest, byte[] collectionDigest, byte[] nonce) {
        Value {
            if ((family != OUTPUTS && family != EFFECTS) || revision < 0 || head < 0 || offset < 0 || count < 0 || offset > count
                    || !expiresAt.isAfter(observedAt) || runDigest.length != 32 || collectionDigest.length != 32 || nonce.length != 16)
                throw new IllegalArgumentException("Invalid Local collection cursor");
            runDigest = runDigest.clone(); collectionDigest = collectionDigest.clone(); nonce = nonce.clone();
        }
        @Override public byte[] runDigest() { return runDigest.clone(); }
        @Override public byte[] collectionDigest() { return collectionDigest.clone(); }
        @Override public byte[] nonce() { return nonce.clone(); }
        Value at(int next) { return new Value(family, bound, revision, head, observedAt, expiresAt, next, count, runDigest, collectionDigest, nonce); }
    }
}
