package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;

/**
 * Strict first-party syntax helpers; never an authorization or publication decision.
 */
final class SkillMaterialValues {

    static final int MAX_MATERIAL = 262_144;

    static String digest(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String text(String v, String label, int max) {
        Objects.requireNonNull(v, label);
        if (v.isBlank() || v.length() > max || v.codePoints().anyMatch(c -> Character.isISOControl(c) || c >= 0xd800 && c <= 0xdfff))
            throw new IllegalArgumentException(label);
        return v;
    }

    static String ref(String v) {
        return WireScalars.digest(v, "contentRef");
    }

    static Instant time(Instant v) {
        WireScalars.microInstant(Objects.requireNonNull(v));
        return v;
    }

    static Map<String, Object> actor(CommandIntentInput.IntentActor v) {
        return Map.of("issuerId", v.issuerId(), "subjectId", v.subjectId(), "kind", v.kind().name());
    }

    static CommandIntentInput.IntentActor actor(RawJsonValue v) {
        var f = obj(v, "issuerId", "subjectId", "kind");
        return new CommandIntentInput.IntentActor(str(f.get("issuerId")), str(f.get("subjectId")), CommandIntentInput.ActorKind.valueOf(str(f.get("kind"))));
    }

    static Map<String, RawJsonValue> obj(RawJsonValue v, String... fields) {
        if (!(v instanceof RawJsonValue.ObjectValue o) || !o.members().keySet().equals(Set.of(fields)))
            throw new IllegalArgumentException("Skill material fields");
        return o.members();
    }

    static List<RawJsonValue> arr(RawJsonValue v) {
        if (!(v instanceof RawJsonValue.ArrayValue a))
            throw new IllegalArgumentException("Skill material array");
        return a.elements();
    }

    static String str(RawJsonValue v) {
        if (!(v instanceof RawJsonValue.StringValue s))
            throw new IllegalArgumentException("Skill material text");
        return s.value();
    }

    static long count(RawJsonValue v) {
        return WireScalars.parseWideUInt(str(v), "count");
    }

    static Map<String, RawJsonValue> root(byte[] bytes, String schema, String... fields) {
        if (bytes == null || bytes.length > MAX_MATERIAL)
            throw new IllegalArgumentException("Skill material byte limit");
        var f = obj(StrictJsonReader.read(bytes, MAX_MATERIAL).root(), fields);
        if (!schema.equals(str(f.get("schema"))))
            throw new IllegalArgumentException("Skill material schema");
        return f;
    }

    static void exact(byte[] input, CanonicalMaterial value) {
        if (!Arrays.equals(input, value.bytes()))
            throw new IllegalArgumentException("Skill material is not canonical");
    }

    static CanonicalMaterial encode(Map<String, ?> fields) {
        return InternalMaterialCodec.encode(fields, MAX_MATERIAL);
    }

    private SkillMaterialValues() {
    }
}
