package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.session.ReadCut;
import io.github.ohyusu.longo.durable.session.SessionViewCodec;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Private authenticated collection identity. No per-observation retained row or process cache. */
final class PostgresObservationTokens {
    private static final String PREFIX = "tc2_";
    private static final int BODY_BYTES = 123;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final byte[] key;
    private final byte[] context;
    private final byte kind;

    PostgresObservationTokens(Connection c, String domain, TrustedOwner owner, TurnRef turn, String family)
            throws SQLException {
        this(key(c, domain, owner, turn), domain, owner, turn, family);
    }

    PostgresObservationTokens(byte[] key, String domain, TrustedOwner owner, TurnRef turn, String family) {
        kind = switch (family) {
            case "OUTPUTS" -> 1;
            case "EFFECTS" -> 2;
            default -> throw new IllegalArgumentException("Unknown collection family");
        };
        context = SessionViewCodec.encode(List.of("cfa.pg-turn-collection/2", domain, turn.sessionRef().scope(),
                turn.sessionRef().sessionId(), turn.turnId(), owner.ownerBindingRef(), family));
        if (key.length != 32) throw fail(Reason.INTEGRITY_FAILURE);
        this.key = key.clone();
    }

    private static byte[] key(Connection c, String domain, TrustedOwner owner, TurnRef turn) throws SQLException {
        byte[] found;
        // The authority already owns this exact Session lock. The key is once-set observation metadata.
        try (var s = c.prepareStatement("SELECT observation_key FROM cfa_durable_session_head "
                + "WHERE scope_id=? AND session_id=? AND command_scope_ref=? AND owner_binding_ref=?")) {
            s.setString(1, domain); s.setString(2, turn.sessionRef().sessionId());
            s.setString(3, turn.sessionRef().scope()); s.setString(4, owner.ownerBindingRef().substring(7));
            try (var r = s.executeQuery()) {
                if (!r.next()) throw fail(Reason.NOT_FOUND);
                found = r.getBytes(1);
            }
        }
        if (found == null) {
            found = new byte[32]; RANDOM.nextBytes(found);
            try (var s = c.prepareStatement("UPDATE cfa_durable_session_head SET observation_key=? "
                    + "WHERE scope_id=? AND session_id=? AND observation_key IS NULL")) {
                s.setBytes(1, found); s.setString(2, domain); s.setString(3, turn.sessionRef().sessionId());
                if (s.executeUpdate() != 1) throw fail(Reason.INTEGRITY_FAILURE);
            }
        }
        if (found.length != 32) throw fail(Reason.INTEGRITY_FAILURE);
        return found;
    }

    String encode(State state, int offset) {
        if (offset < 0 || offset > state.count() || state.count() < 0 || state.projectedSequence() < 0
                || state.cut().revision() < 0 || state.digest().length != 32) throw fail(Reason.INTEGRITY_FAILURE);
        ByteBuffer body = ByteBuffer.allocate(BODY_BYTES);
        body.put((byte) 2).put(kind).put((byte) (state.run() == null ? 0 : 1));
        body.putLong(state.run() == null ? 0 : state.run().getMostSignificantBits());
        body.putLong(state.run() == null ? 0 : state.run().getLeastSignificantBits());
        body.putLong(state.cut().revision()).putLong(micros(state.cut().observedAt()));
        body.putLong(micros(state.expiresAt())).putLong(state.projectedSequence());
        body.putInt(state.count()).putInt(offset);
        body.put(viewDigest(state.cut().viewRef())).put(state.digest());
        byte[] payload = body.array();
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(
                ByteBuffer.allocate(payload.length + 32).put(payload).put(mac(payload)).array());
        if (token.length() > 256) throw fail(Reason.INTEGRITY_FAILURE);
        return token;
    }

    State decode(String token, ReadCut current, Instant now) {
        byte[] all;
        try {
            if (!token.startsWith(PREFIX) || token.length() > 256) throw new IllegalArgumentException();
            all = Base64.getUrlDecoder().decode(token.substring(PREFIX.length()));
            if (all.length != BODY_BYTES + 32 || !token.equals(PREFIX
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(all))) throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) { throw fail(Reason.INVALID_CURSOR); }
        byte[] payload = Arrays.copyOf(all, BODY_BYTES);
        if (!MessageDigest.isEqual(mac(payload), Arrays.copyOfRange(all, BODY_BYTES, all.length)))
            throw fail(Reason.INVALID_CURSOR);
        ByteBuffer body = ByteBuffer.wrap(payload);
        if (body.get() != 2 || body.get() != kind) throw fail(Reason.INVALID_CURSOR);
        byte bound = body.get(); long high = body.getLong(), low = body.getLong();
        if (bound != 0 && bound != 1 || bound == 0 && (high != 0 || low != 0)) throw fail(Reason.INVALID_CURSOR);
        long revision = body.getLong(); Instant observed = instant(body.getLong()), expiry = instant(body.getLong());
        long sequence = body.getLong(); int count = body.getInt(), offset = body.getInt();
        byte[] view = new byte[32], digest = new byte[32]; body.get(view).get(digest);
        if (revision < 0 || revision > current.revision() || sequence < 0 || count < 0 || offset < 0
                || offset > count || bound == 0 && sequence != 0 || !expiry.isAfter(observed))
            throw fail(Reason.INVALID_CURSOR);
        if (!MessageDigest.isEqual(view, viewDigest(current.viewRef()))) throw fail(Reason.VIEW_CHANGED);
        if (!expiry.isAfter(now)) throw fail(Reason.CURSOR_EXPIRED);
        return new State(new ReadCut(current.scope(), revision, "view_" + HexFormat.of().formatHex(view), observed),
                bound == 0 ? null : new UUID(high, low), sequence, expiry, count, digest, offset);
    }

    private byte[] mac(byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(ByteBuffer.allocate(4).putInt(context.length).array()); mac.update(context);
            return mac.doFinal(payload);
        } catch (GeneralSecurityException impossible) { throw new IllegalStateException("Observation authentication unavailable", impossible); }
    }
    private static byte[] viewDigest(String view) {
        if (!view.matches("view_[0-9a-f]{64}")) throw fail(Reason.INTEGRITY_FAILURE);
        return HexFormat.of().parseHex(view.substring(5));
    }
    private static long micros(Instant instant) {
        if (instant.getNano() % 1000 != 0) throw fail(Reason.INTEGRITY_FAILURE);
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000), instant.getNano() / 1000);
    }
    private static Instant instant(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000), Math.floorMod(micros, 1_000_000) * 1000);
    }
    record State(ReadCut cut, UUID run, long projectedSequence, Instant expiresAt, int count, byte[] digest, int offset) {
        State { digest = digest.clone(); }
        @Override public byte[] digest() { return digest.clone(); }
    }
    private static SessionAuthorityException fail(Reason reason) { return new SessionAuthorityException(reason); }
}
